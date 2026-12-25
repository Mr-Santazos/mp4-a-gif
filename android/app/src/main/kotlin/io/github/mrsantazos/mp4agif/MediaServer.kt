package io.github.mrsantazos.mp4agif

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.concurrent.thread

/**
 * Sirve archivos a la tele por la red de casa: un Chromecast no recibe el vídeo, sino una dirección de la que leerlo.
 * Solo contesta a quien sepa la dirección, que lleva una clave distinta cada vez.
 */
class MediaServer : Closeable {
    /** Algo que se puede leer desde cualquier punto. */
    interface Content {
        val length: Long
        fun open(from: Long): InputStream
    }

    class FileContent(private val file: File) : Content {
        override val length get() = file.length()
        override fun open(from: Long): InputStream = file.inputStream().apply { channel.position(from) }
    }

    private class Entry(val content: Content, val type: String)

    private val entries = ConcurrentHashMap<String, Entry>()
    private val socket = ServerSocket(0)
    private val workers = Executors.newCachedThreadPool()
    private val clients: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val key = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }

    val port get() = socket.localPort

    init {
        thread(name = "media-server", isDaemon = true) {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (_: IOException) { continue }
                clients += client
                try {
                    workers.execute { serve(client) }
                } catch (_: RejectedExecutionException) {
                    client.close()
                }
            }
        }
    }

    /** Pone algo a disposición de la tele y devuelve su dirección, sin el servidor. Delante se le puede poner un número. */
    fun share(name: String, content: Content, type: String): String {
        entries[name] = Entry(content, type)
        return "/$key/$name"
    }

    fun unshare(name: String) {
        entries.remove(name)
    }

    override fun close() {
        socket.close()
        workers.shutdownNow()
        clients.forEach { runCatching { it.close() } }
    }

    private fun serve(client: Socket) {
        try {
            client.use {
                it.soTimeout = 15_000
                val lines = head(BufferedInputStream(it.getInputStream()))
                val (method, path) = lines.first().split(' ').also { parts -> if (parts.size < 3) throw IOException("petición") }
                val range = lines.drop(1).firstOrNull { line -> line.startsWith("range:", ignoreCase = true) }?.substringAfter(':')?.trim()
                answer(it.getOutputStream(), method, path.substringBefore('?').replaceFirst(Regex("^/\\d+(?=/)"), ""), range)
            }
        } catch (_: Exception) {
            // la tele corta a menudo, por ejemplo al saltar a otro punto del vídeo
        } finally {
            clients -= client
        }
    }

    private fun head(input: InputStream): List<String> {
        val text = StringBuilder()
        while (!text.endsWith("\r\n\r\n")) {
            val byte = input.read()
            if (byte < 0 || text.length > 16_384) throw IOException("cabecera")
            text.append(byte.toChar())
        }
        return text.trimEnd().split("\r\n")
    }

    private fun answer(out: OutputStream, method: String, path: String, range: String?) {
        val entry = path.takeIf { it.startsWith("/$key/") }?.let { entries[it.removePrefix("/$key/")] }
        fun head(status: String, vararg headers: String) {
            // el reproductor de la tele es una web, y sin esto no la deja leer de aquí
            val all = listOf(
                "HTTP/1.1 $status", *headers, "Access-Control-Allow-Origin: *", "Access-Control-Allow-Headers: *",
                "Access-Control-Allow-Methods: GET, HEAD, OPTIONS", "Access-Control-Expose-Headers: *", "Connection: close"
            )
            out.write((all.joinToString("\r\n") + "\r\n\r\n").toByteArray())
        }
        if (entry == null) return head("404 Not Found", "Content-Length: 0")
        if (method == "OPTIONS") return head("204 No Content")
        if (method != "GET" && method != "HEAD") return head("405 Method Not Allowed", "Content-Length: 0")
        val total = entry.content.length
        val part = range?.let { rangeOf(it, total) }
        if (part != null && part.isEmpty()) return head("416 Range Not Satisfiable", "Content-Range: bytes */$total", "Content-Length: 0")
        val from = part?.first ?: 0
        val size = part?.let { it.last - it.first + 1 } ?: total
        val headers = arrayOf("Content-Type: ${entry.type}", "Content-Length: $size", "Accept-Ranges: bytes", "Cache-Control: no-store",
            // para las teles con DLNA
            "contentFeatures.dlna.org: ${DlnaConnection.features(entry.type)}",
            "transferMode.dlna.org: ${if (entry.type.startsWith("image/")) "Interactive" else "Streaming"}")
        if (method == "HEAD") return if (part == null) head("200 OK", *headers) else head("206 Partial Content", *headers, "Content-Range: bytes $from-${part.last}/$total")
        entry.content.open(from).use { input ->
            if (part == null) head("200 OK", *headers) else head("206 Partial Content", *headers, "Content-Range: bytes $from-${part.last}/$total")
            val buffer = ByteArray(1 shl 16)
            var left = size
            while (left > 0) {
                val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (n < 0) break
                out.write(buffer, 0, n)
                left -= n
            }
            out.flush()
        }
    }

    companion object {
        /** El tramo que pide una cabecera Range. Null si no se entiende (se manda todo) y vacío si está fuera del archivo. */
        fun rangeOf(header: String, total: Long): LongRange? {
            val (first, last) = Regex("^bytes=(\\d*)-(\\d*)$").find(header)?.destructured ?: return null
            val from = first.toLongOrNull()
            val to = last.toLongOrNull()
            return when {
                from != null -> if (from >= total || to != null && to < from) LongRange.EMPTY else from..minOf(to ?: Long.MAX_VALUE, total - 1)
                to != null -> if (to == 0L || total == 0L) LongRange.EMPTY else maxOf(0, total - to) until total
                else -> null
            }
        }
    }
}
