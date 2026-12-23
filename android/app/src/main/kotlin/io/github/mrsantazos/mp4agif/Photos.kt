package io.github.mrsantazos.mp4agif

import android.content.Context
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger

/** Las fotos recopiladas y su descarga. Lo comparten las dos pantallas, y sigue aunque se cierren. */
object Photos {
    private class Download(val total: Int, val folder: String) {
        val done = AtomicInteger()
        val failed = AtomicInteger()
        @Volatile var cancelled = false
        @Volatile var running = true
    }

    val list = PhotoList()
    private lateinit var context: Context
    private lateinit var folder: File
    private lateinit var gallery: Gallery
    private val fetch by lazy { PhotoFetch(WebSettings.getDefaultUserAgent(context)) }
    private val workers = Executors.newFixedThreadPool(4)
    private val measurers = Executors.newFixedThreadPool(4)
    private val measuring = AtomicInteger()
    // cada foto grande ocupa memoria mientras se reduce
    private val thumbs = Semaphore(3)
    @Volatile private var download: Download? = null

    @Synchronized fun init(context: Context) {
        if (::context.isInitialized) return
        this.context = context.applicationContext
        folder = File(context.cacheDir, "photos")
        folder.deleteRecursively()
        folder.mkdirs()
        gallery = Gallery(context.contentResolver)
    }

    fun clear() {
        list.clear()
        // lo que se está descargando usa otros nombres, así que no se toca
        folder.listFiles { file -> file.name.startsWith("thumb-") }?.forEach(File::delete)
    }

    /** Al terminar de mirar una web: averigua el tamaño de las fotos que no lo decían, para apartar los iconos. */
    fun measure() {
        val loose = list.takeRequests().toSet()
        for (photo in list.list().filter { it.width == 0 }) {
            measuring.incrementAndGet()
            measurers.execute {
                try {
                    val size = fetch.size(photo)
                    if (size != null) list.measured(photo, size.first, size.second)
                    // de estas solo se sabe que la página las ha pedido: si no se pueden abrir, no son fotos
                    else if (photo in loose) list.remove(photo)
                } finally {
                    measuring.decrementAndGet()
                }
            }
        }
    }

    fun thumb(id: String): WebResourceResponse? {
        val photo = id.toIntOrNull()?.let(list::find) ?: return null
        val file = File(folder, "thumb-$id")
        val typeFile = File(folder, "thumb-$id.type")
        thumbs.acquire()
        try {
            if (!typeFile.exists()) {
                val type = fetch.thumb(photo, file) ?: return null
                typeFile.writeText(PhotoFetch.shrink(file, type))
            }
            return WebResourceResponse(typeFile.readText(), null, file.inputStream())
        } catch (_: java.io.IOException) {
            return null
        } finally {
            thumbs.release()
        }
    }

    /** Lo que enseña la página. small: menor que [PhotoList.SMALL], probablemente un icono. */
    fun describe(): String = JSONArray(list.list().map {
        JSONObject().put("id", it.id).put("w", it.width).put("h", it.height).put("site", it.site).put("saved", it.saved)
            .put("small", it.width > 0 && maxOf(it.width, it.height) < PhotoList.SMALL)
    }).toString()

    fun state(search: JSONObject): String {
        val state = JSONObject().put("search", search).put("revision", list.revision).put("count", list.count())
            .put("measuring", measuring.get())
        download?.let {
            state.put("download", JSONObject().put("running", it.running).put("total", it.total)
                .put("done", it.done.get()).put("failed", it.failed.get()).put("cancelled", it.cancelled).put("folder", it.folder))
        }
        return state.toString()
    }

    /** Guarda las fotos en la galería: en la carpeta que se diga o, si no se dice ninguna, en una por web. */
    @Synchronized fun download(ids: List<Int>, folder: String = "") {
        if (download?.running == true) return
        val chosen = ids.toSet().let { wanted -> list.list().filter { it.id in wanted } }
        if (chosen.isEmpty()) return
        val job = Download(chosen.size, PhotoList.folderName(folder))
        download = job
        val key = "photos"
        BackgroundWork.begin(context, key, context.getString(R.string.downloading_photos))
        for (photo in chosen) workers.execute {
            val file = File(this.folder, UUID.randomUUID().toString())
            try {
                if (!job.cancelled) {
                    if (save(photo, file, job.folder.ifEmpty { photo.site })) list.saved(photo) else job.failed.incrementAndGet()
                }
            } catch (_: Exception) {
                job.failed.incrementAndGet()
            } finally {
                file.delete()
                val done = job.done.incrementAndGet()
                BackgroundWork.progress(context, key, done.toDouble() / job.total)
                if (done == job.total) {
                    job.running = false
                    val result = if (job.failed.get() < job.total) R.string.photos_saved else R.string.photos_not_saved
                    BackgroundWork.end(context, key, if (job.cancelled) null else context.getString(result))
                }
            }
        }
    }

    /** Las añade a la lista de la tele, descargando cada una a su mejor tamaño. */
    fun toCast(ids: List<Int>): Int {
        val wanted = ids.toSet()
        return Cast.addDownloads(list.list().filter { it.id in wanted }.map { photo ->
            PhotoFetch.nameOf(photo.urls.first(), "image/jpeg").removeSuffix(".jpg") to { file: File -> fetch.best(photo, file) }
        })
    }

    fun cancelDownload() {
        download?.cancelled = true
    }

    private fun save(photo: Photo, file: File, album: String): Boolean {
        val type = fetch.best(photo, file) ?: return false
        return gallery.save(file, PhotoFetch.nameOf(photo.urls.first(), type), type, album)
    }
}
