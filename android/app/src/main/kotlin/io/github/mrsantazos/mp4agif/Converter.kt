package io.github.mrsantazos.mp4agif

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Convierte con ffmpeg, leyendo y escribiendo en disco: el tamaño no depende de la memoria del WebView. */
class Converter(private val context: Context, private val extracted: (String) -> File?) {
    private class Job(val folder: File) {
        @Volatile var state = working("prepare", 0, 0.0)
        @Volatile var file: File? = null
        @Volatile var previewState = "none"
        @Volatile var cancelled = false
        @Volatile var process: Process? = null
    }

    private class Picked(val uri: Uri, val copy: File)

    private val jobs = ConcurrentHashMap<String, Job>()
    private val picked = ConcurrentHashMap<String, Picked>()
    private val root = File(context.cacheDir, "conversions")
    private val worker = Executors.newSingleThreadExecutor()

    init {
        worker.execute { root.deleteRecursively() }
    }

    /** Registra los vídeos elegidos en el móvil, en el mismo orden en que los recibe la página. */
    fun register(uris: List<Uri>): String = JSONArray(uris.map { uri ->
        val id = UUID.randomUUID().toString()
        picked[id] = Picked(uri, File(root, "input-$id"))
        JSONObject().put("id", id).put("size", size(uri))
    }).toString()

    private fun size(uri: Uri): Long = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
    }.getOrNull() ?: -1

    /** La página ya no usa ese vídeo. */
    fun forget(id: String) {
        val item = picked.remove(id) ?: return
        worker.execute { item.copy.delete() }
    }

    fun start(spec: String): String {
        val id = UUID.randomUUID().toString()
        val job = Job(File(root, id))
        jobs[id] = job
        val key = "convert-$id"
        BackgroundWork.begin(context, key, context.getString(R.string.converting))
        worker.execute {
            try {
                if (!job.cancelled) convert(job, key, parse(JSONObject(spec)))
            } catch (e: Exception) {
                job.folder.deleteRecursively()
                if (!job.cancelled) {
                    Log.e(TAG, "conversión", e)
                    val full = Regex("no space left|ENOSPC", RegexOption.IGNORE_CASE).containsMatchIn(e.message.orEmpty())
                    job.state = JSONObject().put("status", "error").put(
                        "error",
                        if (full) "No queda espacio en el móvil para la conversión."
                        else "Algo ha fallado al convertir. Prueba con un tramo más corto o un ancho menor."
                    ).toString()
                }
            } finally {
                if (job.cancelled) job.folder.deleteRecursively()
                BackgroundWork.end(
                    context, key, if (job.cancelled) null
                    else context.getString(if (job.file != null) R.string.converted else R.string.not_converted)
                )
            }
        }
        return id
    }

    fun state(id: String): String = jobs[id]?.state ?: JSONObject().put("status", "error").put("error", "").toString()

    fun file(id: String): File? = jobs[id]?.file

    /** Crea la vista previa. Cuando [previewState] pasa a «ready», está en [previewFile]. */
    fun startPreview(id: String) {
        val job = jobs[id] ?: return
        val file = job.file ?: return
        job.previewState = "working"
        worker.execute {
            if (job.cancelled) return@execute
            job.previewState = try {
                run(job, "ffmpeg", FfmpegArgs.preview(file.extension, file.path, preview(job).path), File(job.folder, "errors.txt")) {}
                "ready"
            } catch (e: Exception) {
                if (!job.cancelled) Log.e(TAG, "vista previa", e)
                "error"
            }
        }
    }

    fun previewState(id: String): String = jobs[id]?.previewState ?: "error"

    fun previewFile(id: String): File? = jobs[id]?.takeIf { it.previewState == "ready" }?.let(::preview)

    private fun preview(job: Job) = File(job.folder, "preview.mp4")

    /** Cancela la conversión o, si ya había terminado, borra el resultado. */
    fun cancel(id: String) {
        val job = jobs.remove(id) ?: return
        job.cancelled = true
        job.process?.destroy()
        worker.execute { job.folder.deleteRecursively() }
    }

    fun close() {
        jobs.keys.forEach(::cancel)
        picked.keys.forEach(::forget)
        worker.shutdown()
    }

    private fun parse(json: JSONObject): Conversion {
        val clips = json.getJSONArray("clips")
        return Conversion(
            json.getString("format"), json.getInt("width"), json.getInt("height"), json.getInt("rotation"),
            json.getDouble("fps"), json.getDouble("speed"), json.getInt("frames"), json.getBoolean("loop"),
            json.getInt("colors"), json.getBoolean("dither"), json.getString("quality"), json.getBoolean("audio"),
            (0 until clips.length()).map(clips::getJSONObject).map {
                Clip(
                    it.getString("source"), it.getDouble("start"), it.getDouble("end"),
                    it.getDouble("x"), it.getDouble("y"), it.getDouble("w"), it.getDouble("h"),
                    it.getInt("width"), it.getInt("height"),
                )
            })
    }

    private fun convert(job: Job, key: String, conversion: Conversion) {
        Tools.prepare(context)
        job.folder.mkdirs()
        val inputs = conversion.clips.map { probe(job, local(job, it.source)) }
        val output = File(job.folder, "result.${conversion.format}")
        val errors = File(job.folder, "errors.txt")
        run(job, "ffmpeg", FfmpegArgs.build(conversion, inputs, output.path), errors) { line ->
            val frame = line.removePrefix("frame=").takeIf { it != line }?.trim()?.toIntOrNull() ?: return@run
            val progress = (frame.toDouble() / conversion.frames).coerceIn(0.0, 1.0)
            job.state = working("convert", frame, progress)
            BackgroundWork.progress(context, key, progress)
        }
        if (output.length() == 0L) throw IOException("ffmpeg no ha creado nada")
        job.file = output
        job.state = JSONObject().put("status", "ready").put("size", output.length()).toString()
    }

    /** ffmpeg no puede abrir los archivos de otras apps: se copia una vez, y se borra al cerrar el vídeo. */
    private fun local(job: Job, source: String): File {
        extracted(source)?.let { return it }
        val item = picked[source] ?: throw IOException("vídeo desconocido")
        if (item.copy.exists()) return item.copy
        val total = size(item.uri)
        val part = File("${item.copy.path}.part")
        try {
            (context.contentResolver.openInputStream(item.uri) ?: throw IOException("no se puede leer")).use { input ->
                part.outputStream().use { out ->
                    copy(input, out) { done ->
                        if (job.cancelled) throw IOException("cancelado")
                        job.state = working("copy", 0, if (total > 0) done.toDouble() / total else 0.0)
                    }
                }
            }
            if (!part.renameTo(item.copy)) throw IOException("no se puede renombrar")
        } finally {
            part.delete()
        }
        return item.copy
    }

    private fun probe(job: Job, file: File): Input {
        val out = StringBuilder()
        run(
            job, "ffprobe", listOf(
                "-v", "error", "-show_entries", "stream=codec_type,color_transfer,color_space,height", "-of", "json", file.path
            ), File(job.folder, "errors.txt")
        ) { out.append(it) }
        val streams = JSONObject(out.toString()).getJSONArray("streams").let { s -> (0 until s.length()).map(s::getJSONObject) }
        val video = streams.firstOrNull { it.optString("codec_type") == "video" } ?: throw IOException("sin imagen")
        return Input(
            file.path, streams.any { it.optString("codec_type") == "audio" },
            video.optString("color_transfer").ifEmpty { null }, video.optString("color_space").ifEmpty { null }, video.optInt("height")
        )
    }

    private fun run(job: Job, name: String, args: List<String>, errors: File, onLine: (String) -> Unit) {
        val process = Tools.process(context, name, args).redirectError(errors).start()
        job.process = process
        if (job.cancelled) process.destroy()
        try {
            process.inputStream.bufferedReader().useLines { it.forEach(onLine) }
        } catch (e: IOException) {
            if (!job.cancelled) throw e
        }
        val code = process.waitFor()
        job.process = null
        if (code != 0) throw IOException("$name $code: ${errors.readText().takeLast(2000)}")
    }

    private companion object {
        const val TAG = "Converter"

        fun working(kind: String, frame: Int, progress: Double) = JSONObject()
            .put("status", "working").put("kind", kind).put("frame", frame).put("progress", progress).toString()
    }
}
