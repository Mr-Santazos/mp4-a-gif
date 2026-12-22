package io.github.mrsantazos.mp4agif

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.webkit.CookieManager
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder

/** Descarga imágenes con la misma sesión y el mismo aspecto que el navegador de la app. */
class PhotoFetch(private val agent: String) {
    /** Descarga la mejor versión que funcione. Devuelve su tipo, o null si no hay ninguna. */
    fun best(photo: Photo, file: File): String? = photo.urls.firstNotNullOfOrNull { fetch(it, photo.referer, file) }

    fun thumb(photo: Photo, file: File): String? =
        photo.thumb?.let { fetch(it, photo.referer, file) } ?: best(photo, file)

    /** Ancho y alto de la mejor versión, leyendo solo el principio. Null si no se puede descargar o no se entiende. */
    fun size(photo: Photo): Pair<Int, Int>? = photo.urls.firstNotNullOfOrNull { url ->
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { open(url, photo.referer) { BitmapFactory.decodeStream(it.buffered(), null, options) } }
        if (options.outWidth > 0) options.outWidth to options.outHeight else null
    }

    private fun fetch(url: String, referer: String?, file: File): String? = try {
        open(url, referer) { input ->
            file.outputStream().use { output ->
                copy(input, output) {
                    if (it > MAX_BYTES) throw IOException("demasiado grande")
                    if (Thread.currentThread().isInterrupted) throw IOException("cancelado")
                }
            }
        }
        // muchas webs contestan con una página de error en vez de con la foto
        val type = file.inputStream().use { typeOfImage(it.readNBytesCompat(HEAD)) }
        if (type == null) file.delete()
        type
    } catch (_: Exception) {
        file.delete()
        null
    }

    private fun <T> open(url: String, referer: String?, read: (InputStream) -> T): T {
        if (url.startsWith("data:")) return read(dataOf(url).inputStream())
        // Android no deja usar conexiones sin cifrar
        var at = url.replaceFirst(Regex("^http:"), "https:")
        repeat(MAX_REDIRECTS) {
            val connection = URL(at).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 15000
                connection.readTimeout = 30000
                // a mano: si no, las cookies de una web irían también a donde redirija
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("User-Agent", agent)
                connection.setRequestProperty("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
                referer?.let(::originOf)?.let { connection.setRequestProperty("Referer", it) }
                CookieManager.getInstance().getCookie(at)?.let { connection.setRequestProperty("Cookie", it) }
                val code = connection.responseCode
                if (code in 300..399) {
                    val next = connection.getHeaderField("Location") ?: throw IOException("sin destino")
                    at = URI(at).resolve(next).toString()
                    if (!at.startsWith("https://")) at = at.replaceFirst(Regex("^http:"), "https:")
                    if (!at.startsWith("https://")) throw IOException("destino $at")
                    return@repeat
                }
                if (code != 200) throw IOException("HTTP $code")
                return connection.inputStream.use(read)
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("demasiadas redirecciones")
    }

    companion object {
        private const val MAX_BYTES = 200L shl 20
        private const val MAX_REDIRECTS = 6
        private const val HEAD = 512
        private const val THUMB = 320

        private fun originOf(page: String) = Regex("^https?://[^/?#]+").find(page)?.value?.plus("/")

        private fun InputStream.readNBytesCompat(size: Int): ByteArray {
            val buffer = ByteArray(size)
            var done = 0
            while (done < size) {
                val n = read(buffer, done, size - done)
                if (n < 0) break
                done += n
            }
            return buffer.copyOf(done)
        }

        private fun dataOf(url: String): ByteArray {
            val body = url.substringAfter(',')
            return if (url.substringBefore(',').endsWith(";base64")) Base64.decode(body, Base64.DEFAULT)
            else URLDecoder.decode(body.replace("+", "%2B"), "UTF-8").toByteArray()
        }

        /** Reconoce una imagen por su contenido: ni la dirección ni la web dicen siempre la verdad. */
        fun typeOfImage(head: ByteArray): String? {
            fun has(at: Int, text: String) =
                head.size >= at + text.length && text.indices.all { head[at + it] == text[it].code.toByte() }
            return when {
                has(0, "\u00ff\u00d8\u00ff") -> "image/jpeg"
                has(1, "PNG\r\n") -> "image/png"
                has(0, "GIF8") -> "image/gif"
                has(0, "RIFF") && has(8, "WEBP") -> "image/webp"
                has(4, "ftypavif") || has(4, "ftypavis") -> "image/avif"
                has(4, "ftyphei") || has(4, "ftypmif1") -> "image/heic"
                has(0, "BM") -> "image/bmp"
                Regex("^\\s*(<\\?xml[\\s\\S]*|<!--[\\s\\S]*|<!DOCTYPE svg[\\s\\S]*)?<svg[\\s>]").containsMatchIn(head.decodeToString()) -> "image/svg+xml"
                else -> null
            }
        }

        /** El nombre con el que se guarda, a partir de su dirección. */
        fun nameOf(url: String, type: String): String {
            val last = if (url.startsWith("data:")) "" else
                url.substringAfter("//").substringBefore('?').substringBefore('#').trimEnd('/').substringAfter('/', "").substringAfterLast('/')
            val name = runCatching { URLDecoder.decode(last.replace("+", "%2B"), "UTF-8") }.getOrDefault(last)
                .replace(Regex("\\.(jpe?g|png|webp|gif|avif|heic|bmp|svg)$", RegexOption.IGNORE_CASE), "")
                .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+"), " ").trim(' ', '.').take(80)
            val extension = when (type) {
                "image/jpeg" -> "jpg"
                "image/svg+xml" -> "svg"
                else -> type.substringAfter('/')
            }
            return "${name.ifEmpty { "foto" }}.$extension"
        }

        /** Reduce una foto en su sitio, para que cientos de ellas quepan en la pantalla. Devuelve su tipo. */
        fun shrink(file: File, type: String): String {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            // las que Android no sabe abrir (SVG, por ejemplo) las enseña el WebView tal cual
            if (minOf(bounds.outWidth, bounds.outHeight) <= THUMB) return type
            val options = BitmapFactory.Options()
            options.inSampleSize = 1
            while (minOf(bounds.outWidth, bounds.outHeight) / (options.inSampleSize * 2) >= THUMB) options.inSampleSize *= 2
            val small = BitmapFactory.decodeFile(file.path, options) ?: return type
            val format = if (small.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            file.outputStream().use { small.compress(format, 80, it) }
            small.recycle()
            return if (format == Bitmap.CompressFormat.PNG) "image/png" else "image/jpeg"
        }
    }
}
