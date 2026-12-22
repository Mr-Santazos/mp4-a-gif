package io.github.mrsantazos.mp4agif

import java.net.URI

/** Una foto encontrada en una web. urls: de la mejor versión a la peor, por si alguna no se puede descargar. */
class Photo(val id: Int, val site: String, val referer: String?) {
    @Volatile var urls = emptyList<String>()
    @Volatile var thumb: String? = null
    @Volatile var width = 0
    @Volatile var height = 0
    @Volatile var saved = false
}

/** Las fotos recopiladas, sin repetir, en el orden en que aparecen. Se usa desde varios hilos. */
class PhotoList {
    private class Request(val url: String, val site: String, val referer: String?)

    private val photos = LinkedHashMap<String, Photo>()
    private val requests = LinkedHashMap<String, Request>()
    // todas las direcciones que son otra versión de una foto que ya está
    private val versions = HashSet<String>()
    private var nextId = 1

    /** Cambia cada vez que cambia la lista. */
    @Volatile var revision = 0
        private set

    @Synchronized fun clear() {
        photos.clear()
        requests.clear()
        versions.clear()
        revision++
    }

    @Synchronized fun list(): List<Photo> = photos.values.toList()

    @Synchronized fun find(id: Int): Photo? = photos.values.firstOrNull { it.id == id }

    /** Una imagen de la página. urls: de la mejor a la peor; other: más versiones de la misma. */
    @Synchronized fun add(urls: List<String>, other: List<String>, thumb: String?, width: Int, height: Int, page: String) {
        val better = urls.firstOrNull()?.let(::original)
        val all = (listOfNotNull(better) + urls).distinct()
        val best = all.firstOrNull() ?: return
        val photo = photos[best] ?: if (photos.size >= MAX) return else Photo(nextId++, siteOf(page), page).also { photos[best] = it }
        photo.urls = (photo.urls + all).distinct()
        if (thumb != null) photo.thumb = thumb
        // de una miniatura no se sabe cuánto mide el original: se mide después
        if (width > photo.width && better == null) {
            photo.width = width
            photo.height = height
        }
        versions += all
        versions += other
        requests.keys.removeAll(versions)
        revision++
    }

    /** Algo que ha descargado la página. Solo cuenta si es una imagen que no está ya: las de los marcos y los fondos. */
    @Synchronized fun addRequest(url: String, headers: Map<String, String>, page: String) {
        if (!isImage(url, headers) || url in versions || requests.size >= MAX) return
        requests.getOrPut(url) { Request(url, siteOf(page), header(headers, "Referer") ?: page) }
    }

    /** Pasa a la lista las imágenes descargadas que no se han visto en la página. Hay que medirlas. */
    @Synchronized fun takeRequests(): List<Photo> {
        val taken = requests.values.mapNotNull { request ->
            val urls = listOfNotNull(original(request.url), request.url)
            if (urls.first() in photos || photos.size >= MAX) return@mapNotNull null
            Photo(nextId++, request.site, request.referer).also {
                it.urls = urls
                it.thumb = request.url
                photos[urls.first()] = it
                versions += urls
            }
        }
        requests.clear()
        if (taken.isNotEmpty()) revision++
        return taken
    }

    /** El tamaño real de una foto que la página no lo decía. */
    @Synchronized fun measured(photo: Photo, width: Int, height: Int) {
        if (photo.width > 0) return
        photo.width = width
        photo.height = height
        revision++
    }

    @Synchronized fun remove(photo: Photo) {
        if (photos.values.remove(photo)) revision++
    }

    @Synchronized fun saved(photo: Photo) {
        photo.saved = true
        revision++
    }

    /** Cuántas hay sin contar los iconos. Las que no se sabe cuánto miden cuentan. */
    @Synchronized fun count() = photos.values.count { it.width == 0 || maxOf(it.width, it.height) >= SMALL }

    companion object {
        private const val MAX = 3000

        /** Por debajo de este tamaño, en píxeles, son iconos y adornos. */
        const val SMALL = 200

        private val extensions = setOf("jpg", "jpeg", "png", "webp", "gif", "avif", "bmp")

        fun isImage(url: String, headers: Map<String, String>): Boolean {
            if (!url.startsWith("https://") && !url.startsWith("http://")) return false
            // el navegador pide así las imágenes, aunque su dirección no diga qué son
            if (header(headers, "Accept")?.startsWith("image/") == true) return true
            return url.substringBefore('?').substringBefore('#').substringAfterLast('/').substringAfterLast('.', "").lowercase() in extensions
        }

        private fun header(headers: Map<String, String>, name: String) =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        /** El nombre de la web, que es también el de su carpeta. */
        fun siteOf(page: String): String {
            val host = runCatching { URI(page.substringBefore('?').substringBefore('#')).host }.getOrNull()
                ?: Regex("^https?://([^/:?#]+)").find(page)?.groupValues?.get(1)
            return host?.lowercase()?.removePrefix("www.")?.removePrefix("m.")?.removePrefix("mobile.")
                ?.replace(Regex("[^\\p{L}\\p{N}.-]"), "_")?.trim('.')?.takeIf { it.isNotEmpty() } ?: "web"
        }

        /** El nombre de carpeta que ha escrito la persona, sin lo que Android no admite. Vacío si no queda nada. */
        fun folderName(text: String): String =
            text.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+"), " ").replace(Regex("\\s+"), " ").trim(' ', '.').take(60).trim(' ', '.')

        /** La versión grande de una miniatura, en las webs donde se sabe cuál es. Si no existe, se usa la siguiente. */
        fun original(url: String): String? {
            val host = Regex("^https?://([^/:?#]+)").find(url)?.groupValues?.get(1)?.lowercase() ?: return null
            val better = when {
                host == "pbs.twimg.com" && "/media/" in url -> url.replace(Regex("([?&]name=)\\w+"), "$1orig")
                host == "i.pinimg.com" -> url.replace(Regex("(pinimg\\.com)/\\d+x\\d*(_RS)?/"), "$1/originals/")
                host.endsWith(".googleusercontent.com") || host.endsWith(".ggpht.com") ->
                    url.replace(Regex("=[swh]\\d+[-\\w]*$"), "=s0")
                // WordPress guarda las miniaturas como nombre-300x200.jpg junto al original
                "/wp-content/uploads/" in url || "/files/" in url && ".wordpress.com" in host ->
                    url.replace(Regex("-\\d+x\\d+(\\.\\w+)([?#].*)?$"), "$1")
                else -> url
            }
            return better.takeIf { it != url }
        }
    }
}
