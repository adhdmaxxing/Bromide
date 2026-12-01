package com.bromide.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import android.util.LruCache
import com.bromide.engine.FilmEngine
import com.bromide.engine.Stock
import java.io.File
import java.security.MessageDigest
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

/** Renders small "what this film looks like" previews, cached in memory. */
object Previews {
    private class Source(val w: Int, val h: Int, val px: IntArray)

    /** Previews show grain and halation at the scale of a photo this many px across. */
    private const val PREVIEW_FILM_EDGE = 2048f

    private val sources = HashMap<String, Source>()
    /** Phone photos picked to develop: kept apart, and only a few, since there can be many. */
    private val photoSources = object : LruCache<String, Source>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Source) = value.px.size * 4
    }
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun lastPhotoFile(context: Context) = File(context.filesDir, "preview_last.jpg")

    /**
     * Builds the film grain (made once, shared by every preview) and warms the engine up, so the
     * first film cards don't wait for it. Also trims the saved previews. Blocking.
     */
    fun warmUp(context: Context) {
        try {
            val stock = Stock.defaultStock()
            val n = 64
            val params = Look().toParams().apply { seed = 7; threads = 1; filmScale = PREVIEW_FILM_EDGE / n }
            FilmEngine.develop(IntArray(n * n), n, n, stock, LutStore.get(context, stock), params, null)
            val files = diskDir(context).listFiles()?.sortedByDescending { it.lastModified() } ?: return
            files.drop(DISK_KEEP).forEach { it.delete() }
        } catch (e: Exception) {
            Log.w(TAG, "warm-up", e)
        }
    }

    private fun diskDir(context: Context) = File(context.cacheDir, "previews").apply { mkdirs() }

    /** Where a film card's preview is saved, so it shows at once next time. Null for big previews. */
    private fun diskFile(context: Context, key: String, which: PreviewSource, longEdge: Int): File? {
        if (longEdge > DISK_MAX_EDGE) return null
        // The app version (engine and LUTs may change) and, for your last photo, which photo it is.
        val id = "${BuildConfig.VERSION_CODE}|$key|" + if (which == PreviewSource.LastPhoto) lastPhotoFile(context).lastModified() else ""
        val hash = MessageDigest.getInstance("SHA-1").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(diskDir(context), "$hash.jpg")
    }

    private fun save(file: File, bitmap: Bitmap) {
        try {
            val tmp = File(file.path + ".tmp")
            tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            tmp.renameTo(file)
        } catch (e: Exception) {
            Log.w(TAG, "can't save preview", e)
        }
    }

    fun hasLastPhoto(context: Context) = lastPhotoFile(context).exists()

    /** Save a downscaled copy of the newest camera photo, to preview films on your own picture. */
    fun saveLastPhoto(context: Context, bitmap: Bitmap) {
        val l = max(bitmap.width, bitmap.height)
        val s = 900f / l
        val small = if (s < 1f) Bitmap.createScaledBitmap(bitmap, (bitmap.width * s).roundToInt(),
                                                          (bitmap.height * s).roundToInt(), true) else bitmap
        val tmp = File(context.filesDir, "preview_last.tmp")
        tmp.outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        tmp.renameTo(lastPhotoFile(context))
        if (small !== bitmap) small.recycle()
        synchronized(sources) { sources.keys.removeAll { it.startsWith("LastPhoto") } }
    }

    private fun source(context: Context, which: PreviewSource, longEdge: Int): Source? {
        val key = "${which.name}@$longEdge"
        synchronized(sources) { sources[key]?.let { return it } }
        val bmp = try {
            val raw = if (which.asset != null) {
                context.assets.open(which.asset).use { BitmapFactory.decodeStream(it) }
            } else {
                val f = lastPhotoFile(context)
                if (!f.exists()) return null
                BitmapFactory.decodeFile(f.path)
            } ?: return null
            val s = longEdge / max(raw.width, raw.height).toFloat()
            if (s < 1f) Bitmap.createScaledBitmap(raw, (raw.width * s).roundToInt(), (raw.height * s).roundToInt(), true)
                .also { if (it !== raw) raw.recycle() } else raw
        } catch (e: Exception) {
            Log.w(TAG, "can't read preview $which", e)
            return null
        }
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        val src = Source(bmp.width, bmp.height, px)
        bmp.recycle()
        synchronized(sources) { sources[key] = src }
        return src
    }

    /** The preview image as it is, without film, to compare. Blocking. */
    fun original(context: Context, which: PreviewSource, longEdge: Int): Bitmap? {
        val actual = if (which == PreviewSource.LastPhoto && !hasLastPhoto(context)) PreviewSource.Portrait else which
        val key = "original|${actual.name}|$longEdge"
        cache.get(key)?.let { return it }
        val src = source(context, actual, longEdge) ?: return null
        return Bitmap.createBitmap(src.px, src.w, src.h, Bitmap.Config.ARGB_8888).also { cache.put(key, it) }
    }

    /** Blocking; call off the main thread. Falls back to the portrait sample. */
    fun render(context: Context, stock: Stock, look: Look, which: PreviewSource, longEdge: Int, version: Int = 0): Bitmap? {
        val actual = if (which == PreviewSource.LastPhoto && !hasLastPhoto(context)) PreviewSource.Portrait else which
        val key = "${stock.id}|${look.encode()}|${actual.name}|$longEdge|$version"
        cache.get(key)?.let { return it }
        val disk = diskFile(context, key, actual, longEdge)
        if (disk != null && disk.exists()) {
            BitmapFactory.decodeFile(disk.path)?.let { cache.put(key, it); return it }
        }
        val src = source(context, actual, longEdge) ?: return null
        return develop(context, key, src, stock, look)?.also { bmp -> disk?.let { save(it, bmp) } }
    }

    /** A film's look on a photo from the phone's library. Blocking. */
    fun renderPhoto(context: Context, uri: Uri, stock: Stock, look: Look, longEdge: Int): Bitmap? {
        val key = "${stock.id}|${look.encode()}|$uri|$longEdge"
        cache.get(key)?.let { return it }
        val src = photoSource(context, uri, longEdge) ?: return null
        return develop(context, key, src, stock, look)
    }

    /** A photo from the phone's library as it is, to compare. Blocking. */
    fun originalPhoto(context: Context, uri: Uri, longEdge: Int): Bitmap? {
        val key = "original|$uri|$longEdge"
        cache.get(key)?.let { return it }
        val src = photoSource(context, uri, longEdge) ?: return null
        return Bitmap.createBitmap(src.px, src.w, src.h, Bitmap.Config.ARGB_8888).also { cache.put(key, it) }
    }

    /** One phone photo decoded at a time: every film card asks for the same photo at once. */
    private val photoLock = Any()

    private fun photoSource(context: Context, uri: Uri, longEdge: Int): Source? {
        val key = "$uri@$longEdge"
        photoSources.get(key)?.let { return it }
        synchronized(photoLock) {
            photoSources.get(key)?.let { return it }
            val bmp = try {
                val bytes = openWhole(context, uri)?.use { it.readBytes() } ?: return null
                // ImageDecoder applies the EXIF rotation, and reads HEIF and DNG too
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    // A file cut short still shows (its missing end filled in) rather than nothing.
                    decoder.setOnPartialImageListener { true }
                    val w = info.size.width
                    val h = info.size.height
                    val s = longEdge / max(w, h).toFloat()
                    if (s < 1f) decoder.setTargetSize(max(1, (w * s).roundToInt()), max(1, (h * s).roundToInt()))
                }
            } catch (e: Exception) {
                Log.w(TAG, "can't read $uri", e)
                return null
            }
            val px = IntArray(bmp.width * bmp.height)
            bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            val src = Source(bmp.width, bmp.height, px)
            bmp.recycle()
            photoSources.put(key, src)
            return src
        }
    }

    private fun develop(context: Context, key: String, src: Source, stock: Stock, look: Look): Bitmap? {
        val px = src.px.copyOf()
        val params = look.toParams().apply {
            seed = 7
            threads = 1
            // Show grain and halation as big as on a full-size photo, so even a small
            // preview shows the film's texture (shrunk honestly, they'd vanish).
            filmScale = PREVIEW_FILM_EDGE / max(src.w, src.h).toFloat()
        }
        return try {
            val t0 = System.nanoTime()
            val lut = LutStore.get(context, stock)
            val t1 = System.nanoTime()
            FilmEngine.develop(px, src.w, src.h, stock, lut, params, null)
            val t2 = System.nanoTime()
            if (BuildConfig.DEBUG) Log.d(TAG, "${stock.id} ${src.w}x${src.h}: lut ${(t1 - t0) / 1_000_000} ms, develop ${(t2 - t1) / 1_000_000} ms")
            Bitmap.createBitmap(px, src.w, src.h, Bitmap.Config.ARGB_8888).also { cache.put(key, it) }
        } catch (e: Exception) {
            Log.w(TAG, "can't render ${stock.id} (${src.w}x${src.h})", e)
            null
        }
    }

    private const val TAG = "BromidePreview"
    /** Film cards (360 px) are saved to disk; the big previews, redone at every slider move, aren't. */
    private const val DISK_MAX_EDGE = 480
    private const val DISK_KEEP = 400
}
