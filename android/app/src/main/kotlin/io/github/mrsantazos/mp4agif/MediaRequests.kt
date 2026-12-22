package io.github.mrsantazos.mp4agif

import java.net.URI

/** Reconoce, entre todo lo que descarga una página, los vídeos que se pueden traer. */
class MediaRequests {
    data class Media(val url: String, val referer: String?)

    // se escribe desde los hilos de red del WebView y se lee desde la interfaz
    private val found = LinkedHashMap<String, Media>()

    @Synchronized fun clear() = found.clear()

    /** Los más recientes primero: lo último que ha empezado a sonar suele ser lo que se ha pulsado. */
    @Synchronized fun list(): List<Media> = found.values.reversed().take(MAX)

    /** Devuelve true si es un vídeo que no se había visto. */
    @Synchronized fun add(url: String, headers: Map<String, String>): Boolean {
        if (!isVideo(url, headers)) return false
        return found.put(url.substringBefore('#'), Media(url, header(headers, "Referer"))) == null
    }

    companion object {
        private const val MAX = 12
        private val videos = setOf("mp4", "m4v", "webm", "mov", "m3u8", "mpd")
        // trozos sueltos de un vídeo: lo que sirve es la lista (m3u8 o mpd) que los reúne
        private val piece = Regex("(^|[-_./])(init|seg|segment|frag|fragment|chunk)[-_.]?\\d*([-_.]|$)", RegexOption.IGNORE_CASE)
        private val byteRange = Regex("[?&](bytestart|byteend|range)=", RegexOption.IGNORE_CASE)

        fun isVideo(url: String, headers: Map<String, String>): Boolean {
            if (!url.startsWith("http://") && !url.startsWith("https://")) return false
            val path = runCatching { URI(url).path }.getOrNull() ?: url.substringBefore('?').substringBefore('#')
            val name = path.substringAfterLast('/')
            val extension = name.substringAfterLast('.', "").lowercase()
            if (piece.containsMatchIn(name) || byteRange.containsMatchIn(url)) return false
            // los reproductores piden los archivos por rangos, aunque la dirección no diga qué son
            return extension in videos || extension.isEmpty() && header(headers, "Range") == "bytes=0-"
        }

        private fun header(headers: Map<String, String>, name: String) =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }
}
