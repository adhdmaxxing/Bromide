package com.bromide.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.util.Locale

/**
 * Develops photos that a camera maker's app (Creators' App, Camera Connect,
 * SnapBridge, XApp, LUMIX Sync…) saves on the phone.
 *
 * It looks in the folders you showed it with Android's folder picker (Bromide only
 * ever sees those folders, never the rest of your photos) for new pictures, and keeps
 * the ones whose EXIF make matches one of your "through the app" cameras, so photos
 * from the phone's own camera, screenshots and downloads are left alone. The originals
 * stay where the app saved them.
 */
class PhotoWatcher(
    private val context: Context,
    private val settings: Settings,
    private val inbox: File,
    private val onPhoto: (File, Camera) -> Unit,
) {
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    /** Size seen at the previous look, for files that may still be written. */
    private val lastSize = HashMap<String, Long>()

    fun start() {
        val t = HandlerThread("bromide-watch").apply { start() }
        val h = Handler(t.looper)
        thread = t
        handler = h
        h.post(object : Runnable {
            override fun run() {
                poll()
                h.postDelayed(this, POLL_MS)
            }
        })
    }

    fun stop() {
        thread?.quitSafely()
        thread = null
        handler = null
    }

    private val pollNow = Runnable { poll() }

    private fun schedule(delayMs: Long) {
        val h = handler ?: return
        h.removeCallbacks(pollNow)
        h.postDelayed(pollNow, delayMs)
    }

    private fun poll() {
        val cams = settings.cameras.filter { it.link == Link.App }
        if (cams.isEmpty()) return
        val folders = folders(context, settings)
        ServiceState.update { if (it.needsFolder == folders.isEmpty()) it else it.copy(needsFolder = folders.isEmpty()) }
        if (folders.isEmpty()) return

        val nowMs = System.currentTimeMillis()
        // Catch up on photos the app saved while Bromide was off, but not on a whole old library.
        val cutoff = nowMs - CATCH_UP_MS
        val handled = settings.watchDone.toMutableMap()
        var changed = false

        for (tree in folders) {
            try {
                scan(tree) { docId, name, path, size, modifiedMs ->
                    if (docId in handled || modifiedMs < cutoff) return@scan
                    fun done() {
                        handled[docId] = modifiedMs
                        lastSize.remove(docId)
                        changed = true
                    }

                    if (!Developer.isImage(name) && !com.bromide.engine.RawDecoder.isRaw(name)) {
                        done(); return@scan
                    }
                    // Still being written? Wait until its size holds still.
                    if (size <= 0) return@scan
                    if (nowMs - modifiedMs < SETTLE_MS && lastSize[docId] != size) {
                        lastSize[docId] = size
                        schedule(SETTLE_MS)
                        return@scan
                    }

                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
                    val camera = cameraFor(uri, cams, modifiedMs / 1000)
                    if (camera == null) {
                        done(); return@scan
                    }
                    val file = try {
                        copyToInbox(uri, name)
                    } catch (e: Exception) {
                        ServiceState.log("couldn't read $name from $path: ${e.message}")
                        done(); return@scan
                    }
                    ServiceState.log("$name from ${path.trimEnd('/')} (${camera.name})")
                    done()
                    onPhoto(file, camera)
                }
            } catch (e: SecurityException) {
                ServiceState.log("lost access to ${label(tree)}")
            } catch (e: Exception) {
                ServiceState.log("photo watch: $e")
            }
        }

        // Forget what has left the catch-up window: it's never looked at again.
        val before = handled.size
        handled.values.removeAll { it < cutoff - LOOKBACK_MS }
        if (changed || handled.size != before) settings.watchDone = handled
    }

    /** Every file in [tree] and its subfolders (a few levels down, skipping the phone's own camera and screenshots). */
    private fun scan(tree: Uri, onFile: (docId: String, name: String, path: String, size: Long, modifiedMs: Long) -> Unit) {
        val cols = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
                           Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        val stack = ArrayDeque<Triple<String, String, Int>>()
        stack.add(Triple(DocumentsContract.getTreeDocumentId(tree), label(tree) + "/", 0))
        while (stack.isNotEmpty()) {
            val (dirId, dirPath, depth) = stack.removeLast()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, dirId)
            context.contentResolver.query(children, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    if (c.getString(2) == Document.MIME_TYPE_DIR) {
                        val sub = "$dirPath$name/"
                        if (depth < MAX_DEPTH && !isExcluded(sub)) stack.add(Triple(id, sub, depth + 1))
                    } else {
                        onFile(id, name, dirPath, if (c.isNull(3)) 0 else c.getLong(3), c.getLong(4))
                    }
                }
            }
        }
    }

    /** The "through the app" camera that took this photo, or null if it's not from one. */
    private fun cameraFor(uri: Uri, cams: List<Camera>, added: Long): Camera? {
        val exif = try {
            context.contentResolver.openInputStream(uri)?.use { ExifInterface(it) }
        } catch (_: Exception) {
            null
        } ?: return null
        val make = exif.getAttribute(ExifInterface.TAG_MAKE)?.trim()
        val model = exif.getAttribute(ExifInterface.TAG_MODEL)?.trim()
        if (make.isNullOrEmpty()) return null  // screenshots, downloads, edits
        if (exif.getAttribute(ExifInterface.TAG_SOFTWARE)?.startsWith("Bromide") == true) return null
        if (model != null && model.equals(Build.MODEL, ignoreCase = true)) return null  // this phone's camera
        // A camera only picks up photos from after it was added.
        return Camera.match(cams.filter { added >= it.addedAt - 5 }, make, model)
    }

    private fun copyToInbox(uri: Uri, name: String): File {
        val dir = File(inbox, "app").apply { mkdirs() }
        val dst = File(dir, name)
        // Read through the folder grant: the file as the app saved it, GPS position included.
        context.contentResolver.openInputStream(uri)?.use { input ->
            dst.outputStream().use { input.copyTo(it, 1 shl 16) }
        } ?: throw IllegalStateException("no data")
        return dst
    }

    companion object {
        private const val POLL_MS = 3000L
        private const val SETTLE_MS = 2000L
        /** Kept a little past the catch-up window: some apps finish files out of order. */
        private const val LOOKBACK_MS = 60 * 60 * 1000L
        private const val CATCH_UP_MS = 12 * 60 * 60 * 1000L
        /** Subfolder levels looked into below a picked folder (DCIM -> DCIM/App -> DCIM/App/Date). */
        private const val MAX_DEPTH = 2

        /** Where the folder picker opens: most camera apps save under DCIM. */
        val pickerStart: Uri get() = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:DCIM")

        /** Folders that never hold photos from a camera app. */
        fun isExcluded(relativePath: String): Boolean {
            val p = relativePath.lowercase(Locale.ROOT)
            return p.startsWith("pictures/bromide") || p.startsWith("dcim/camera/") ||
                p.contains("screenshot") || p.contains("screen record")
        }

        /** The camera-app folders Bromide may still read (a grant can be taken back in Android's settings). */
        fun folders(context: Context, settings: Settings): List<Uri> {
            val granted = context.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }.toSet()
            return settings.watchFolders.map(Uri::parse).filter { it in granted }
        }

        fun hasFolder(context: Context, settings: Settings) = folders(context, settings).isNotEmpty()

        /** Keeps read access to a folder picked in Android's folder picker, across restarts. */
        fun addFolder(context: Context, settings: Settings, tree: Uri): Boolean = try {
            context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (tree.toString() !in settings.watchFolders) settings.watchFolders = settings.watchFolders + tree.toString()
            true
        } catch (e: SecurityException) {
            false
        }

        fun removeFolder(context: Context, settings: Settings, tree: Uri) {
            runCatching { context.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            settings.watchFolders = settings.watchFolders - tree.toString()
        }

        /** "DCIM/Creators' App" for a picked folder. */
        fun label(tree: Uri): String =
            runCatching { DocumentsContract.getTreeDocumentId(tree).substringAfter(':').trim('/') }.getOrNull()
                ?.ifEmpty { null } ?: tree.lastPathSegment ?: tree.toString()
    }
}
