package io.github.mrsantazos.mp4agif

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.WebResourceResponse
import java.io.File
import java.io.InputStream
import java.io.OutputStream

fun typeOf(file: File) = when (file.extension) {
    "webm" -> "video/webm"
    "mov" -> "video/quicktime"
    "gif" -> "image/gif"
    "png" -> "image/png"
    else -> "video/mp4"
}

/** El nombre de un archivo de otra app, sin la extensión. */
fun nameOf(resolver: ContentResolver, uri: Uri): String = runCatching {
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null }
}.getOrNull()?.substringBeforeLast('.')?.ifBlank { null } ?: "Sin nombre"

/** Un archivo de la app, para que lo lea la página. */
fun serve(file: File): WebResourceResponse {
    val headers = mapOf("Content-Length" to file.length().toString(), "Cache-Control" to "no-store")
    return WebResourceResponse(typeOf(file), null, 200, "OK", headers, file.inputStream())
}

fun copy(input: InputStream, output: OutputStream, onProgress: (Long) -> Unit) {
    val buffer = ByteArray(1 shl 20)
    var done = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) return
        output.write(buffer, 0, n)
        done += n
        onProgress(done)
    }
}
