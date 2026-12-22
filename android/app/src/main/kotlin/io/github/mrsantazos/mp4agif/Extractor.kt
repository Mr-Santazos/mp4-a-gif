package io.github.mrsantazos.mp4agif

import android.content.Context
import android.util.Log
import android.webkit.WebResourceResponse
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Extrae el vídeo de un enlace con yt-dlp, en el propio móvil. Hace lo mismo que server/server.py. */
class Extractor(private val context: Context) {
    private class Job(val folder: File) {
        @Volatile var state = working(null, null)
        @Volatile var file: File? = null
        @Volatile var cancelled = false
    }

    private val jobs = ConcurrentHashMap<String, Job>()
    private val root = File(context.cacheDir, "videos")
    // uno a uno: actualizar yt-dlp mientras se usa lo rompería
    private val worker = Executors.newSingleThreadExecutor()

    init {
        worker.execute {
            root.deleteRecursively()
            // la primera vez descomprime Python y ffmpeg: se adelanta para que el primer enlace no espere
            runCatching(::prepare).onFailure { Log.e(TAG, "preparación", it) }
        }
    }

    private fun prepare() {
        YoutubeDL.init(context)
        FFmpeg.init(context)
    }

    fun start(url: String): String {
        val id = UUID.randomUUID().toString()
        val job = Job(File(root, id))
        jobs[id] = job
        worker.execute { run(id, job, url) }
        return id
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

    fun open(id: String): WebResourceResponse? {
        val file = jobs[id]?.file ?: return null
        val type = when (file.extension) {
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            else -> "video/mp4"
        }
        val headers = mapOf("Content-Length" to file.length().toString(), "Cache-Control" to "no-store")
        return WebResourceResponse(type, null, 200, "OK", headers, file.inputStream())
    }

    private fun run(id: String, job: Job, url: String) {
        if (job.cancelled) return
        try {
            prepare()
            try {
                download(id, job, url)
            } catch (e: Exception) {
                // las webs cambian a menudo: si falla sin motivo claro, lo reintenta con el último yt-dlp
                if (job.cancelled || explain(e) != UNKNOWN) throw e
                Log.w(TAG, "se actualiza yt-dlp y se reintenta", e)
                job.state = working(null, "update")
                if (YoutubeDL.updateYoutubeDL(context) != YoutubeDL.UpdateStatus.DONE || job.cancelled) throw e
                job.state = working(null, null)
                job.folder.deleteRecursively()
                download(id, job, url)
            }
        } catch (e: Exception) {
            if (job.cancelled) return
            Log.e(TAG, "extracción", e)
            job.state = failed(explain(e))
        }
    }

    private fun download(id: String, job: Job, url: String) {
        job.folder.mkdirs()
        val title = File(job.folder, "title.txt")
        val request = YoutubeDLRequest(url)
            .addOption("-o", "${job.folder}/video.%(ext)s")
            // H.264 y AAC siempre que existan: es lo que abre el WebView de cualquier móvil
            .addOption("-f", "bv*+ba/b")
            .addOption("-S", "vcodec:h264,res:1080,acodec:aac")
            .addOption("--merge-output-format", "mp4")
            .addOption("--remux-video", "webm>webm/mov>mov/mp4")
            .addOption("--no-playlist")
            .addOption("-I", "1")
            .addOption("--match-filters", "!is_live & live_status!=?is_upcoming")
            .addOption("--max-filesize", "${MAX_MB}M")
            .addOption("--socket-timeout", "20")
            .addOption("--newline")
            .addOption("--progress-template", "download:$MARK %(info.vcodec)s %(progress._percent_str)s")
            .addOption("--print-to-file", "%(title)s")
            .addOption(title.path)
        val output = YoutubeDL.execute(request, id) { _, _, line ->
            if (line.startsWith(MARK)) {
                val (codec, percent) = line.removePrefix(MARK).trim().split(Regex("\\s+"), 2)
                val progress = percent.removeSuffix("%").toDoubleOrNull()?.div(100)
                job.state = working(progress, if (codec == "none") "audio" else "video")
            }
        }.out
        val file = job.folder.listFiles()?.firstOrNull { it.name.startsWith("video.") && it.extension != "part" }
            ?: throw IllegalStateException(output)
        job.file = file
        job.state = JSONObject()
            .put("status", "ready")
            .put("title", title.takeIf { it.exists() }?.readLines()?.firstOrNull { it.isNotBlank() } ?: "video")
            .put("ext", file.extension)
            .toString()
    }

    companion object {
        private const val TAG = "Extractor"
        private const val MARK = "[mp4agif]"
        private const val MAX_MB = 500
        private const val UNKNOWN = "No se ha podido extraer el vídeo de ese enlace."

        private fun working(progress: Double?, kind: String?) = JSONObject()
            .put("status", "working")
            .put("progress", progress ?: JSONObject.NULL)
            .put("kind", kind ?: JSONObject.NULL)
            .toString()

        private fun failed(message: String) = JSONObject().put("status", "error").put("error", message).toString()

        private val reasons = listOf(
            "larger than max-filesize" to "El vídeo pesa más de $MAX_MB MB, que es el máximo.",
            "does not pass filter" to "Es una emisión en directo: solo se pueden traer vídeos terminados.",
            "drm" to "Este vídeo está protegido contra copia (DRM) y no se puede extraer.",
            "rate.?limit|too many requests|http error 429" to "La web está limitando las descargas. Prueba más tarde.",
            "private|log ?in|sign in|cookies|members.only" to "La web no deja ver este vídeo sin iniciar sesión, o es privado.",
            "not available in your|geo.?restrict" to "Este vídeo no está disponible en tu país.",
            "unsupported url|no video|no media" to "No se ha encontrado ningún vídeo en ese enlace.",
            "unavailable|removed|http error 404|http error 410" to "El vídeo ya no existe o no está disponible.",
            "resolve|timed out|unreachable|connection|no address" to "No se ha podido conectar con esa web. Comprueba tu conexión.",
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
