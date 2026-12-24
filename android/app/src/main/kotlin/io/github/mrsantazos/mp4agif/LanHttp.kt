package io.github.mrsantazos.mp4agif

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

/**
 * Peticiones a los aparatos de la red de casa, que no cifran. Con un socket, porque lo normal en Android obligaría
 * a permitir conexiones sin cifrar en toda la app.
 */
object LanHttp {
    class Answer(val code: Int, val body: String, val localAddress: String)

    private const val MAX = 1 shl 20

    fun request(method: String, url: String, headers: Map<String, String> = emptyMap(), body: String = "", timeout: Int = 5000): Answer {
        val at = URI(url)
        if (at.scheme != "http" || at.host == null) throw IOException("dirección $url")
        val port = if (at.port > 0) at.port else 80
        Socket().use { socket ->
            socket.connect(InetSocketAddress(at.host, port), minOf(timeout, 5000))
            socket.soTimeout = timeout
            val bytes = body.toByteArray()
            val path = at.rawPath.orEmpty().ifEmpty { "/" } + (at.rawQuery?.let { "?$it" } ?: "")
            val head = listOf("$method $path HTTP/1.1", "Host: ${at.host}:$port", "Connection: close", "Content-Length: ${bytes.size}") +
                headers.map { (name, value) -> "$name: $value" }
            socket.getOutputStream().apply { write((head.joinToString("\r\n") + "\r\n\r\n").toByteArray() + bytes) }.flush()
            val input = socket.getInputStream().buffered()
            while (true) {
                val code = line(input).split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("respuesta")
                val answers = generateSequence { line(input).ifEmpty { null } }
                    .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
                if (code == 100) continue // «sigue»: la respuesta de verdad viene detrás
                return Answer(code, body(input, answers).decodeToString(), socket.localAddress.hostAddress.orEmpty())
            }
        }
    }

    private fun body(input: InputStream, headers: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        fun take(size: Int) {
            if (size < 0 || out.size() + size > MAX) throw IOException("demasiado grande")
            val part = ByteArray(size)
            var done = 0
            while (done < size) {
                val n = input.read(part, done, size - done)
                if (n < 0) throw IOException("cortado")
                done += n
            }
            out.write(part)
        }
        if (headers["transfer-encoding"].equals("chunked", ignoreCase = true)) {
            while (true) {
                val size = line(input).substringBefore(';').trim().toIntOrNull(16) ?: throw IOException("trozo")
                if (size == 0) break
                take(size)
                line(input)
            }
        } else if (headers["content-length"] != null) {
            take(headers.getValue("content-length").toIntOrNull() ?: throw IOException("tamaño"))
        } else {
            val part = ByteArray(8192)
            while (true) {
                val n = input.read(part)
                if (n < 0) break
                if (out.size() + n > MAX) throw IOException("demasiado grande")
                out.write(part, 0, n)
            }
        }
        return out.toByteArray()
    }

    private fun line(input: InputStream): String {
        val text = ByteArrayOutputStream()
        while (true) {
            val byte = input.read()
            if (byte < 0) throw IOException("cortado")
            if (byte == '\n'.code) return text.toString("UTF-8").trimEnd('\r')
            if (text.size() > 16_384) throw IOException("cabecera")
            text.write(byte)
        }
    }
}
