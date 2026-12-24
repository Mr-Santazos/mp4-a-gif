package io.github.mrsantazos.mp4agif

import android.app.ActivityManager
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
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicReference

/** Convierte con ffmpeg, leyendo y escribiendo en disco: el tamaño no depende de la memoria del WebView. */
class Converter(private val context: Context, private val extracted: (String) -> File?) {
    private class Job(val folder: File) {
        @Volatile var state = working("prepare", 0, 0.0)
        @Volatile var file: File? = null
        @Volatile var previewState = "none"
        @Volatile var cancelled = false
        val processes: MutableSet<Process> = ConcurrentHashMap.newKeySet()

        fun stop() = processes.forEach(Process::destroy)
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

    fun start(spec: String): String = launch { job, key -> convert(job, key, parse(JSONObject(spec))) }

    /** Un MP4 con esos GIF, uno detrás de otro y cada uno entero. */
    fun merge(gifs: List<Gif>, width: Int, height: Int): String = launch { job, key -> merge(job, key, gifs, width, height) }

    private fun launch(work: (Job, String) -> Unit): String {
        val id = UUID.randomUUID().toString()
        val job = Job(File(root, id))
        jobs[id] = job
        val key = "convert-$id"
        BackgroundWork.begin(context, key, context.getString(R.string.converting))
        worker.execute {
            try {
                if (!job.cancelled) work(job, key)
            } catch (e: Exception) {
                job.folder.deleteRecursively()
                if (!job.cancelled) {
                    Log.e(TAG, "conversión", e)
                    job.state = JSONObject().put("status", "error").put(
                        "error",
                        if (full(e)) "No queda espacio en el móvil para la conversión."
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
        job.stop()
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
        fun progress(frame: Int) {
            val progress = (frame.toDouble() / conversion.frames).coerceIn(0.0, 1.0)
            job.state = working("convert", frame, progress)
            BackgroundWork.progress(context, key, progress)
        }
        if (!convertInParts(job, conversion, inputs, output, ::progress)) {
            run(job, "ffmpeg", FfmpegArgs.build(conversion, inputs, output.path), errors) { line -> frame(line)?.let(::progress) }
        }
        finish(job, output)
    }

    private fun finish(job: Job, output: File) {
        if (output.length() == 0L) throw IOException("ffmpeg no ha creado nada")
        job.file = output
        job.state = JSONObject().put("status", "ready").put("size", output.length()).toString()
    }

    /** De uno en uno: con todos en el mismo ffmpeg, la memoria crecería con la lista. */
    private fun merge(job: Job, key: String, gifs: List<Gif>, width: Int, height: Int) {
        if (gifs.isEmpty()) throw IOException("no hay nada que unir")
        Tools.prepare(context)
        job.folder.mkdirs()
        val errors = File(job.folder, "errors.txt")
        val total = gifs.sumOf { FfmpegArgs.gifFrames(it.info) }
        var before = 0
        val pieces = gifs.mapIndexed { i, gif ->
            val piece = File(job.folder, "gif-$i.mp4")
            run(job, "ffmpeg", FfmpegArgs.gifToVideo(gif.file.path, gif.info, width, height, piece.path), errors) { line ->
                frame(line)?.let {
                    val done = (before + it).coerceAtMost(total)
                    val progress = done.toDouble() / total
                    job.state = working("convert", done, progress)
                    BackgroundWork.progress(context, key, progress)
                }
            }
            before += FfmpegArgs.gifFrames(gif.info)
            piece
        }
        val output = File(job.folder, "result.mp4")
        val list = File(job.folder, "list.txt").apply { writeText(FfmpegArgs.joinList(pieces.map(File::getPath))) }
        run(job, "ffmpeg", FfmpegArgs.join(list.path, output.path), errors) {}
        pieces.forEach(File::delete)
        finish(job, output)
    }

    private fun frame(line: String) = line.removePrefix("frame=").takeIf { it != line }?.trim()?.toIntOrNull()

    /**
     * Convierte un GIF o PNG con varios ffmpeg a la vez y une los trozos. Con la app detrás, Android le quita los núcleos
     * más rápidos: usar uno solo la haría ir mucho más lenta. Devuelve false si hay que convertirlo de una vez.
     */
    private fun convertInParts(job: Job, conversion: Conversion, inputs: List<Input>, output: File, progress: (Int) -> Unit): Boolean {
        if (conversion.format == "mp4") return false // x264 ya usa todos los núcleos
        val workers = workers(conversion, inputs)
        val parts = FfmpegArgs.parts(conversion, workers)
        if (workers < 2 || parts.size < 2) return false
        val done = AtomicIntegerArray(parts.size)
        val failure = AtomicReference<Exception>()
        val pool = Executors.newFixedThreadPool(minOf(workers, parts.size))
        try {
            val pieces = parts.mapIndexed { i, part ->
                pool.submit<Piece?> {
                    if (failure.get() != null || job.cancelled) return@submit null
                    try {
                        convertPart(job, conversion, part, inputs[part.clip], i, last = part.count == null) {
                            done.set(i, it)
                            synchronized(done) { progress((0 until parts.size).sumOf(done::get)) }
                        }
                    } catch (e: Exception) {
                        // los demás trozos ya no sirven
                        if (failure.compareAndSet(null, e)) job.stop()
                        null
                    }
                }
            }.map { it.get() }
            if (job.cancelled) throw IOException("cancelado")
            failure.get()?.let { throw it }
            Joiner.join(conversion.format, pieces.filterNotNull(), output, FfmpegArgs.rate(conversion), conversion.loop, conversion.frames)
            return true
        } catch (e: Exception) {
            if (job.cancelled || full(e)) throw e
            Log.w(TAG, "por trozos", e)
            progress(0)
            return false
        } finally {
            pool.shutdown()
            parts.indices.forEach { piece(job, conversion, it).delete() }
        }
    }

    private fun piece(job: Job, conversion: Conversion, index: Int) = File(job.folder, "part-$index.${conversion.format}")

    /** Devuelve null si el vídeo se acaba antes de ese trozo. */
    private fun convertPart(
        job: Job, conversion: Conversion, part: Part, input: Input, index: Int, last: Boolean, progress: (Int) -> Unit
    ): Piece? {
        val file = piece(job, conversion, index)
        val errors = File(job.folder, "errors-$index.txt")
        var frames = 0
        try {
            run(job, "ffmpeg", FfmpegArgs.buildPart(conversion, part, input, file.path), errors) { line ->
                frame(line)?.let { frames = it; progress(it) }
            }
        } catch (e: ToolException) {
            // ffmpeg da error si no hay ningún fotograma que escribir; por encima de 128, lo ha cerrado Android
            if (!last || part.first == 0 || frames > 0 || e.code >= 128 && e.code != EMPTY || full(e)) throw e
        }
        if (frames == 0 && last && part.first > 0) return null
        if (!last && frames != part.count) throw IOException("trozo $index: $frames fotogramas en vez de ${part.count}")
        return Piece(file, frames)
    }

    /** Cuántos ffmpeg caben a la vez en los núcleos y la memoria del móvil. */
    private fun workers(conversion: Conversion, inputs: List<Input>): Int {
        val memory = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        val each = inputs.maxOf { FfmpegArgs.memory(conversion, it) }
        val fit = ((memory.availMem - memory.threshold) / each).coerceIn(1, MAX_WORKERS.toLong()).toInt()
        return minOf(Runtime.getRuntime().availableProcessors(), fit)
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
                "-v", "error", "-show_entries", "stream=codec_type,color_transfer,color_space,width,height", "-of", "json", file.path
            ), File(job.folder, "errors.txt")
        ) { out.append(it) }
        val streams = JSONObject(out.toString()).getJSONArray("streams").let { s -> (0 until s.length()).map(s::getJSONObject) }
        val video = streams.firstOrNull { it.optString("codec_type") == "video" } ?: throw IOException("sin imagen")
        return Input(
            file.path, streams.any { it.optString("codec_type") == "audio" },
            video.optString("color_transfer").ifEmpty { null }, video.optString("color_space").ifEmpty { null }, video.optInt("height"),
            video.optInt("width")
        )
    }

    private fun run(job: Job, name: String, args: List<String>, errors: File, onLine: (String) -> Unit) {
        val process = Tools.process(context, name, args).redirectError(errors).start()
        job.processes += process
        if (job.cancelled) process.destroy()
        try {
            process.inputStream.bufferedReader().useLines { it.forEach(onLine) }
        } catch (e: IOException) {
            if (!job.cancelled) throw e
        }
        val code = process.waitFor()
        job.processes -= process
        if (code != 0) throw ToolException(code, "$name $code: ${errors.readText().takeLast(2000)}")
    }

    private class ToolException(val code: Int, message: String) : IOException(message)

    private companion object {
        const val TAG = "Converter"
        const val MAX_WORKERS = 8
        const val EMPTY = 234 // AVERROR(EINVAL): el archivo no tiene ningún fotograma

        fun full(e: Exception) = Regex("no space left|ENOSPC", RegexOption.IGNORE_CASE).containsMatchIn(e.message.orEmpty())

        fun working(kind: String, frame: Int, progress: Double) = JSONObject()
            .put("status", "working").put("kind", kind).put("frame", frame).put("progress", progress).toString()
    }
}
