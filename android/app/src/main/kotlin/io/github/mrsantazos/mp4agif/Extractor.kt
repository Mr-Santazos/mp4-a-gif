package io.github.mrsantazos.mp4agif

import android.content.Context
import android.net.Uri
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Extrae el vídeo de un enlace con yt-dlp, en el propio móvil. Hace lo mismo que server/server.py. */
class Extractor(private val context: Context) {
    private class Job(val url: String, val page: JSONObject?, val folder: File) {
        @Volatile var state = working(null, null, null)
        @Volatile var file: File? = null
        @Volatile var cancelled = false
        @Volatile var videos = emptyList<JSONObject>()
        /** Al guardar varios: cuál se está trayendo, cuántos son y cuántos se han guardado ya. */
        @Volatile var batch: Batch? = null

        fun working(progress: Double?, kind: String?) {
            val now = working(progress, kind, batch)
            state = now
        }
    }

    private class Batch(val item: Int, val total: Int, val saved: Int)

    private val jobs = ConcurrentHashMap<String, Job>()
    private val root = File(context.cacheDir, "videos")
    // uno a uno: actualizar yt-dlp mientras se usa lo rompería
    private val worker = Executors.newSingleThreadExecutor()

    init {
        worker.execute {
            root.deleteRecursively()
            // la primera vez descomprime Python y ffmpeg: se adelanta para que el primer enlace no espere
            runCatching { Tools.prepare(context) }.onFailure { Log.e(TAG, "preparación", it) }
        }
    }

    /** Busca los vídeos de la página. Cuando el estado pasa a «choose», se sigue con [pick]. */
    fun start(url: String, page: String = ""): String {
        val id = UUID.randomUUID().toString()
        val job = Job(url, page.takeIf { it.isNotEmpty() }?.let(::JSONObject), File(root, id))
        jobs[id] = job
        run(id, job) { attempt(job) { find(id, job) } }
        return id
    }

    /** Descarga uno de los vídeos encontrados. height = 0 elige la mejor resolución hasta 1080p. */
    fun pick(id: String, item: Int, height: Int) {
        val job = jobs[id] ?: return
        val video = job.videos.getOrNull(item) ?: return
        job.working(null, null)
        run(id, job) { attempt(job) { download(id, job, item, video, height) } }
    }

    /**
     * Descarga varios de los vídeos encontrados y los guarda uno a uno, sin abrirlos. Si uno falla, sigue con los demás.
     * save: guarda el archivo con ese nombre y devuelve el identificador de la copia, o null si no ha podido.
     */
    fun saveAll(id: String, items: List<Int>, height: Int, save: (File, String, (Double) -> Unit) -> String?) {
        val job = jobs[id] ?: return
        val chosen = items.distinct().filter { it in job.videos.indices }
        if (chosen.isEmpty()) return
        val names = names(chosen.map { job.videos[it].getString("title") })
        job.batch = Batch(1, chosen.size, 0)
        job.working(null, null)
        var saved = 0
        val title = context.getString(R.string.saving_originals)
        run(id, job, title, { context.resources.getQuantityString(R.plurals.originals_saved, saved, saved).takeIf { saved > 0 } }) {
            val failed = JSONArray()
            var last: String? = null
            chosen.forEachIndexed { i, item ->
                if (job.cancelled) return@run
                job.batch = Batch(i + 1, chosen.size, saved)
                job.working(null, null)
                BackgroundWork.progress(context, "extract-$id", i.toDouble() / chosen.size)
                try {
                    Tools.prepare(context)
                    val file = retrying(job) { fetch(id, job, item, job.videos[item], height) }
                    if (job.cancelled) return@run
                    job.working(0.0, "save")
                    last = save(file, "${names[i]}.${file.extension}") { job.working(it, "save") }
                        ?: throw IllegalStateException(NOT_SAVED)
                    saved++
                } catch (e: Exception) {
                    if (job.cancelled) return@run
                    Log.e(TAG, "guardar ${item + 1}", e)
                    failed.put(JSONObject().put("title", names[i]).put("error", explain(e)))
                }
            }
            job.folder.listFiles()?.forEach { if (it.name.startsWith("video.")) it.delete() }
            job.state = JSONObject().put("status", "saved").put("saved", saved).put("copy", last.orEmpty())
                .put("failed", failed).toString()
        }
    }

    fun file(id: String): File? = jobs[id]?.file

    /** Descarga la última versión de yt-dlp, si la hay. */
    fun update() {
        worker.execute {
            runCatching {
                Tools.prepare(context)
                YoutubeDL.updateYoutubeDL(context)
            }.onFailure { Log.w(TAG, "actualizar yt-dlp", it) }
        }
    }

    fun state(id: String): String = jobs[id]?.state ?: failed("El vídeo ya no está disponible.")

    /** Cancela la extracción o, si ya había terminado, borra el vídeo. */
    fun cancel(id: String) {
        val job = jobs.remove(id) ?: return
        job.cancelled = true
        YoutubeDL.destroyProcessById(id)
        worker.execute { job.folder.deleteRecursively() }
    }

    fun close() {
        jobs.keys.forEach(::cancel)
        worker.shutdown()
    }

    /** result: lo que se avisa al terminar si la app no está a la vista, o null para no avisar. */
    private fun run(
        id: String, job: Job, title: String = context.getString(R.string.extracting), result: () -> String? = { null }, step: () -> Unit
    ) {
        val key = "extract-$id"
        BackgroundWork.begin(context, key, title)
        worker.execute {
            try {
                if (!job.cancelled) step()
            } finally {
                BackgroundWork.end(context, key, result().takeIf { !job.cancelled })
            }
        }
    }

    private fun attempt(job: Job, step: () -> Unit) {
        try {
            Tools.prepare(context)
            retrying(job, step)
        } catch (e: Exception) {
            if (job.cancelled) return
            Log.e(TAG, "extracción", e)
            job.state = failed(explain(e))
        }
    }

    private fun <T> retrying(job: Job, step: () -> T): T = try {
        step()
    } catch (e: Exception) {
        // las webs cambian a menudo: si falla sin motivo claro, lo reintenta con el último yt-dlp
        if (job.cancelled || explain(e) != UNKNOWN) throw e
        Log.w(TAG, "se actualiza yt-dlp y se reintenta", e)
        job.working(null, "update")
        if (YoutubeDL.updateYoutubeDL(context) != YoutubeDL.UpdateStatus.DONE || job.cancelled) throw e
        job.working(null, null)
        step()
    }

    private fun request(job: Job, urls: List<String>): YoutubeDLRequest {
        job.folder.mkdirs()
        val request = YoutubeDLRequest(urls).addOption("--no-playlist").addOption("--socket-timeout", "20")
        Cookies.forUrls(urls)?.let {
            val file = File(job.folder, "cookies.txt")
            file.writeText(it)
            request.addOption("--cookies", file.path)
        }
        return request
    }

    private fun dump(id: String, request: YoutubeDLRequest): List<JSONObject> {
        // --ignore-errors: un vídeo que falla no impide elegir los demás de la página
        request.addOption("--dump-json").addOption("--ignore-errors").addOption("-I", "1:$MAX_CHOICES")
        return YoutubeDL.execute(request, id).out.lines().filter { it.startsWith("{") }.map(::JSONObject)
    }

    /** Lo que encuentra yt-dlp en la dirección de la página. */
    private fun findInPage(id: String, job: Job): List<JSONObject> = try {
        dump(id, request(job, listOf(job.url)))
    } catch (e: YoutubeDLException) {
        val host = Uri.parse(job.url).host.orEmpty()
        if (job.cancelled || !Regex("(^|\\.)(x|twitter)\\.com$").containsMatchIn(host)) throw e
        // la vía pública que usa X para los tuits insertados en otras webs: no necesita sesión
        try {
            dump(id, request(job, listOf(job.url)).addOption("--extractor-args", "twitter:api=syndication"))
        } catch (_: YoutubeDLException) {
            throw e
        }
    }

    /** Los vídeos que ha pedido la página mientras estaba abierta en [BrowserActivity]. */
    private fun findPlayed(id: String, job: Job): List<JSONObject> {
        val page = job.page ?: return emptyList()
        val media = page.getJSONArray("media").let { list -> (0 until list.length()).map(list::getJSONObject) }
        val found = media.groupBy { it.text("referer") }.flatMap { (referer, items) ->
            val request = request(job, items.map { it.getString("url") }).addOption("--user-agent", page.getString("agent"))
            if (referer != null) request.addOption("--referer", referer)
            try {
                dump(id, request)
            } catch (e: YoutubeDLException) {
                if (job.cancelled) throw e
                Log.w(TAG, "vídeo detectado", e)
                emptyList()
            }
        }
        // una lista HLS y cada una de sus resoluciones se detectan por separado: basta con la lista
        val variants = found.filter { formats(it).size > 1 }.flatMap { info -> formats(info).map { it.text("url") } }.toSet()
        return found.filter { formats(it).size > 1 || it.text("url") !in variants }
            .onEach { info -> page.text("title")?.takeIf(String::isNotBlank)?.let { info.put("title", it) } }
    }

    private fun find(id: String, job: Job) {
        val inPage = runCatching { findInPage(id, job) }
        if (job.cancelled) return
        val known = inPage.getOrDefault(emptyList())
        // si yt-dlp conoce la web, su resultado es mejor que lo detectado
        val found = if (known.any { it.text("extractor_key") != "Generic" }) known
        else (findPlayed(id, job) + known).distinctBy { it.text("url") ?: it.text("id") }.take(MAX_CHOICES)
        if (found.isEmpty()) inPage.getOrThrow()
        val videos = found.filterNot { it.optBoolean("is_live") || it.optString("live_status") == "is_upcoming" }
        if (videos.isEmpty()) throw IllegalStateException(if (found.isEmpty()) "no video" else "is_live")
        videos.forEachIndexed { i, info -> info(job, i).writeText(info.toString()) }
        job.videos = videos.map(::describe)
        job.state = JSONObject().put("status", "choose").put("videos", JSONArray(job.videos)).toString()
    }

    private fun info(job: Job, item: Int) = File(job.folder, "info-$item.json")

    /** Lo que la página necesita para que se elija un vídeo y su resolución. */
    private fun describe(info: JSONObject): JSONObject {
        val heights = formats(info)
            .filter { it.optString("vcodec") != "none" && it.optInt("height") > 0 && !it.optBoolean("has_drm") }
            .map { minOf(it.getInt("height"), it.optInt("width").takeIf { w -> w > 0 } ?: Int.MAX_VALUE) }
            .distinct().sortedDescending()
        val direct = info.text("protocol") in setOf("http", "https")
        return JSONObject()
            .put("title", info.text("title") ?: "video")
            .put("duration", info.optDouble("duration").takeIf { it > 0 } ?: JSONObject.NULL)
            .put("thumbnail", info.text("thumbnail") ?: JSONObject.NULL)
            // si no hay miniatura, la página enseña un fotograma del propio archivo
            .put("preview", info.text("url").takeIf { direct } ?: JSONObject.NULL)
            .put("heights", JSONArray(heights))
            .put("index", info.optInt("playlist_index", 1))
    }

    private fun formats(info: JSONObject): List<JSONObject> {
        val formats = info.optJSONArray("formats") ?: JSONArray()
        return (0 until formats.length()).map(formats::getJSONObject)
    }

    private fun download(id: String, job: Job, item: Int, video: JSONObject, height: Int) {
        val file = fetch(id, job, item, video, height)
        job.file = file
        job.state = JSONObject()
            .put("status", "ready")
            .put("title", video.getString("title"))
            .put("ext", file.extension)
            .toString()
    }

    /** Trae uno de los vídeos a la carpeta del trabajo, en lugar del que hubiera. */
    private fun fetch(id: String, job: Job, item: Int, video: JSONObject, height: Int): File {
        job.folder.listFiles()?.forEach { if (it.name.startsWith("video.")) it.delete() }
        val request = request(job, listOf(job.url))
            // reutiliza lo ya encontrado; si los enlaces han caducado, yt-dlp vuelve a abrir la página
            .addOption("--load-info-json", info(job, item).path)
            .addOption("-I", "${video.getInt("index")}")
            .addOption("-o", "${job.folder}/video.%(ext)s")
            // H.264 y AAC si existen en la resolución elegida: es lo que abre el WebView de cualquier móvil
            .addOption("-f", "bv*+ba/b")
            .addOption("-S", "res:${if (height > 0) height else 1080},vcodec:h264,acodec:aac")
            .addOption("--merge-output-format", "mp4")
            .addOption("--remux-video", "webm>webm/mov>mov/mp4")
            .addOption("--max-filesize", "${MAX_MB}M")
            .addOption("--newline")
            .addOption("--progress-template", "download:$MARK %(info.vcodec)s %(progress._percent_str)s")
        val output = YoutubeDL.execute(request, id) { _, _, line ->
            if (line.startsWith(MARK)) {
                val (codec, percent) = line.removePrefix(MARK).trim().split(Regex("\\s+"), 2)
                val progress = percent.removeSuffix("%").toDoubleOrNull()?.div(100)
                job.working(progress, if (codec == "none") "audio" else "video")
            }
        }.out
        return job.folder.listFiles()?.firstOrNull { it.name.startsWith("video.") && it.extension != "part" }
            ?: throw IllegalStateException(output)
    }

    companion object {
        private const val TAG = "Extractor"
        private const val MARK = "[mp4agif]"
        private const val MAX_MB = 2000
        private const val MAX_CHOICES = 12
        private const val UNKNOWN = "No se ha podido extraer el vídeo de ese enlace."

        private const val NOT_SAVED = "no se ha guardado"

        /**
         * Nombres de archivo para unos títulos. Los vídeos detectados en una página se llaman todos como ella: se numeran,
         * porque Android no admite más de 32 archivos con el mismo nombre.
         */
        fun names(titles: List<String>): List<String> {
            val clean = titles.map { title ->
                val points = title.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f\\s]+"), " ").trim().codePoints().limit(80).toArray()
                String(points, 0, points.size).ifBlank { "video" }
            }
            val seen = HashMap<String, Int>()
            return clean.map { name ->
                val n = seen.merge(name, 1, Int::plus)
                if (clean.count { it == name } > 1) "$name $n" else name
            }
        }

        private fun working(progress: Double?, kind: String?, batch: Batch?) = JSONObject()
            .put("status", "working")
            .put("progress", progress ?: JSONObject.NULL)
            .put("kind", kind ?: JSONObject.NULL)
            .apply { if (batch != null) put("item", batch.item).put("total", batch.total).put("saved", batch.saved) }
            .toString()

        /** optString devuelve "null" cuando el valor es null. */
        private fun JSONObject.text(name: String) = if (isNull(name)) null else getString(name)

        private fun failed(message: String) = JSONObject().put("status", "error").put("error", message).toString()

        private val reasons = listOf(
            "larger than max-filesize" to "El vídeo pesa más de $MAX_MB MB, que es el máximo.",
            "is_live" to "Es una emisión en directo: solo se pueden traer vídeos terminados.",
            "drm" to "Este vídeo está protegido contra copia (DRM) y no se puede extraer.",
            "rate.?limit|too many requests|http error 429" to "La web está limitando las descargas. Prueba más tarde.",
            "private|log ?in|logged.?in|sign in|cookies|members.only" to "La web no deja ver este vídeo sin iniciar sesión, o es privado.",
            "not available in your|geo.?restrict" to "Este vídeo no está disponible en tu país.",
            "unsupported url|no video|no media" to "No se ha encontrado ningún vídeo en ese enlace.",
            "unavailable|removed|http error 404|http error 410" to "El vídeo ya no existe o no está disponible.",
            "resolve|timed out|unreachable|connection|no address" to "No se ha podido conectar con esa web. Comprueba tu conexión.",
            NOT_SAVED to "No se ha podido guardar en la galería. Comprueba que queda espacio en el móvil.",
            "no space left" to "No queda espacio en el móvil.",
        ).map { (pattern, text) -> Regex(pattern, RegexOption.IGNORE_CASE) to text }

        /** Convierte un error de yt-dlp en algo que se entienda. */
        private fun explain(e: Exception): String {
            // los avisos (WARNING) no son la causa del fallo
            val message = e.message.orEmpty().lines().filterNot { it.startsWith("WARNING") }.joinToString("\n")
            return reasons.firstOrNull { (pattern, _) -> pattern.containsMatchIn(message) }?.second ?: UNKNOWN
        }
    }
}
