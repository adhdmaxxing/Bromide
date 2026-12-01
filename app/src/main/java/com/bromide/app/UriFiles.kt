package com.bromide.app

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.InputStream

/**
 * The whole file behind [uri], to its real end.
 *
 * Not ContentResolver.openInputStream (nor ImageDecoder on the uri): those stop at the
 * length the provider declares, and the photo library can declare a stale one. A photo
 * edited in place (a crop in vivo's gallery, say) then comes back cut short, and the
 * picture is missing its bottom or doesn't decode at all.
 */
fun openWhole(context: Context, uri: Uri): InputStream? =
    context.contentResolver.openFileDescriptor(uri, "r")?.let { ParcelFileDescriptor.AutoCloseInputStream(it) }
