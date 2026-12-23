package io.github.mrsantazos.mp4agif

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Executors
import kotlin.math.ceil

/** Deja cada cosa como la admite la tele: las fotos a su tamaño, los GIF en vídeo, y los vídeos tal cual si puede con ellos. */
class CastPreparer(private val context: Context, private val folder: File) {
    private class Job(val item: CastItem) {
        @Volatile var cancelled = false
        @Volatile var process: Process? = null

        fun cancel() {
            cancelled = true
            process?.destroy()
        }
    }

    private class Done(val ready: CastReady, val files: List<File>, val seconds: Int, val converted: Boolean, val forBasic: Boolean, val dlna: Boolean)

    private val worker = Executors.newSingleThreadExecutor()
    private val done = HashMap<String, Done>()
    private val jobs = ArrayList<Job>()
    private var server: MediaServer? = null
    private var created = 0

    /** Lo que se está convirtiendo: su id y cuánto lleva, de 0 a 1. */
    @Volatile var progress: Pair<String, Double>? = null
        private set

    val port: Int @Synchronized get() = server().port

    @Synchronized private fun server() = server ?: MediaServer().also { server = it }

    @Synchronized fun prepare(
        item: CastItem, device: CastDevice, seconds: Int, urgent: Boolean, convert: Boolean, result: (Result<CastReady>) -> Unit
    ) {
        // lo que se adelantaba para luego no puede hacer esperar a lo que hace falta ya
        if (urgent) jobs.filter { it.item !== item }.forEach(Job::cancel)
        val job = Job(item)
        jobs += job
        worker.execute {
            val answer = runCatching {
                if (job.cancelled) throw IOException("cancelado")
                make(job, device, seconds, convert)
            }
            answer.exceptionOrNull()?.let { if (!job.cancelled) Log.e(TAG, "${item.kind} ${item.type}", it) }
            progress = null
            synchronized(this) { jobs -= job }
            if (!job.cancelled) result(answer.recoverCatching { throw IOException(explain(it), it) })
        }
    }

    @Synchronized fun cancel() = jobs.forEach(Job::cancel)

    /** Se ha dejado de emitir: cierra el servidor y borra lo convertido. */
    @Synchronized fun close() {
        cancel()
        server?.close()
        server = null
        worker.execute {
            synchronized(this) { if (jobs.isEmpty()) forgetAll(null) }
        }
    }

    fun forget(id: String) = worker.execute {
        contents.remove(id)
        synchronized(this) { done.remove(id) }?.files?.forEach(File::delete)
    }

    @Synchronized private fun forgetAll(except: String?) {
        val old = done.filterKeys { it != except }
        old.values.forEach { it.files.forEach(File::delete) }
        done.keys.removeAll(old.keys)
    }

    private fun make(job: Job, device: CastDevice, seconds: Int, convert: Boolean): CastReady {
        val item = job.item
        val dlna = device.dlna != null
        val basic = !dlna && isBasic(device.model)
        synchronized(this) { done[item.id] }?.let {
            val valid = when (item.kind) {
                CastItem.ANIMATION -> it.seconds == seconds
                CastItem.VIDEO -> it.converted || !convert && it.dlna == dlna && (it.forBasic || !basic)
                else -> it.converted || it.dlna == dlna
            }
            // el servidor puede ser otro
            if (valid) return share(item, it)
        }
        folder.mkdirs()
        if (folder.usableSpace < MIN_SPACE) forgetAll(item.id)
        val files = ArrayList<File>()
        fun file(extension: String) = File(folder, "${item.id}-${++created}.$extension").also { files += it }
        try {
            val (content, type, converted) = when (item.kind) {
                CastItem.IMAGE -> image(item, dlna, ::file)
                CastItem.ANIMATION -> animation(job, seconds, ::file)
                else -> video(job, basic, dlna, convert, ::file)
            }
            val made = Done(CastReady("", type), files, seconds, converted, basic, dlna)
            contents[item.id] = content
            synchronized(this) { done.put(item.id, made) }?.files?.forEach(File::delete)
            return share(item, made)
        } catch (e: Throwable) {
            files.forEach(File::delete)
            throw e
        }
    }

    private val contents = HashMap<String, MediaServer.Content>()

    private fun share(item: CastItem, made: Done): CastReady {
        val extension = made.ready.type.substringAfter('/').replace("jpeg", "jpg")
        return CastReady(server().share("${item.id}.$extension", contents.getValue(item.id), made.ready.type), made.ready.type)
    }

    // ---- fotos ----

    private fun image(item: CastItem, dlna: Boolean, file: (String) -> File): Triple<MediaServer.Content, String, Boolean> {
        val source = if (item.isUri) ImageDecoder.createSource(context.contentResolver, Uri.parse(item.source)) else ImageDecoder.createSource(File(item.source))
        var moves = false
        // también la pone derecha si el móvil la guardó girada
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            moves = info.isAnimated
            val scale = minOf(WIDTH.toDouble() / info.size.width, HEIGHT.toDouble() / info.size.height)
            if (scale < 1) decoder.setTargetSize(maxOf(1, (info.size.width * scale).toInt()), maxOf(1, (info.size.height * scale).toInt()))
        }
        try {
            // un WebP animado: ffmpeg no sabe abrirlo, pero los Chromecast sí
            if (moves && !dlna && item.type == "image/webp") return Triple(content(item, file), item.type, false)
            val out = file("jpg")
            out.outputStream().use { if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)) throw IOException("no se puede guardar") }
            return Triple(MediaServer.FileContent(out), "image/jpeg", true)
        } finally {
            bitmap.recycle()
        }
    }

    private fun animation(job: Job, seconds: Int, file: (String) -> File): Triple<MediaServer.Content, String, Boolean> {
        Tools.prepare(context)
        val input = local(job, file)
        val once = file("mp4")
        var frames = 0
        run(job, "ffmpeg", FfmpegArgs.animationForTv(input.path, once.path)) { line -> number(line, "frame=")?.let { frames = it.toInt() } }
        // un GIF de una sola imagen es una foto
        if (frames < 4) return image(job.item, true, file)
        // las vueltas enteras que hagan falta para que esté en la tele el tiempo de una foto
        val times = ceil(seconds * FfmpegArgs.TV_FPS / frames.toDouble()).toInt().coerceIn(1, MAX_LOOPS)
        if (times == 1) return Triple(MediaServer.FileContent(once), "video/mp4", true)
        val all = file("mp4")
        run(job, "ffmpeg", FfmpegArgs.repeat(once.path, times, all.path)) {}
        once.delete()
        return Triple(MediaServer.FileContent(all), "video/mp4", true)
    }

    // ---- vídeos ----

    private class Tracks(val video: String?, val audio: String?, val width: Int, val height: Int, val seconds: Double)

    private fun video(job: Job, basic: Boolean, dlna: Boolean, convert: Boolean, file: (String) -> File): Triple<MediaServer.Content, String, Boolean> {
        val item = job.item
        val tracks = runCatching { tracks(item) }.onFailure { Log.w(TAG, "pistas", it) }.getOrNull()
        val container = containerOf(item.type).takeIf { !dlna || it == "video/mp4" }
        val plays = tracks != null && plays(tracks.video, tracks.audio, tracks.width, tracks.height, basic) &&
            (!dlna || playsWithDlna(tracks.video, tracks.audio))
        if (!convert && container != null && plays) return Triple(content(item, file), container, false)
        Tools.prepare(context)
        val input = local(job, file)
        val out = file("mp4")
        if (!convert && plays && tracks!!.video == MediaFormat.MIMETYPE_VIDEO_AVC) {
            run(job, "ffmpeg", FfmpegArgs.repackForTv(input.path, out.path)) {}
        } else {
            val total = tracks?.seconds ?: 0.0
            progress = item.id to 0.0
            run(job, "ffmpeg", FfmpegArgs.forTv(probe(job, input), out.path)) { line ->
                number(line, "out_time_us=")?.let { if (total > 0) progress = item.id to (it / 1e6 / total).coerceIn(0.0, 1.0) }
            }
        }
        if (input.parentFile == folder) input.delete()
        return Triple(MediaServer.FileContent(out), "video/mp4", true)
    }

    private fun tracks(item: CastItem): Tracks {
        val extractor = MediaExtractor()
        try {
            if (item.isUri) descriptor(item).use { extractor.setDataSource(it.fileDescriptor) } else extractor.setDataSource(item.source)
            val formats = (0 until extractor.trackCount).map(extractor::getTrackFormat)
            fun first(kind: String) = formats.firstOrNull { it.getString(MediaFormat.KEY_MIME).orEmpty().startsWith(kind) }
            val video = first("video/")
            fun size(key: String) = video?.takeIf { it.containsKey(key) }?.getInteger(key) ?: 0
            return Tracks(
                video?.getString(MediaFormat.KEY_MIME), first("audio/")?.getString(MediaFormat.KEY_MIME),
                size(MediaFormat.KEY_WIDTH), size(MediaFormat.KEY_HEIGHT),
                video?.takeIf { it.containsKey(MediaFormat.KEY_DURATION) }?.getLong(MediaFormat.KEY_DURATION)?.div(1e6) ?: 0.0
            )
        } finally {
            extractor.release()
        }
    }

    private fun probe(job: Job, file: File): Input {
        val out = StringBuilder()
        run(job, "ffprobe", listOf("-v", "error", "-select_streams", "v:0", "-show_entries", "stream=color_transfer,width,height", "-of", "json", file.path)) { out.append(it) }
        val video = JSONObject(out.toString()).getJSONArray("streams").optJSONObject(0) ?: throw IOException("sin imagen")
        return Input(file.path, true, video.optString("color_transfer").ifEmpty { null }, null, video.optInt("height"), video.optInt("width"))
    }

    // ---- archivos ----

    private val CastItem.isUri get() = source.startsWith("content:")

    private fun descriptor(item: CastItem): ParcelFileDescriptor =
        context.contentResolver.openFileDescriptor(Uri.parse(item.source), "r") ?: throw IOException("no se puede leer")

    /** Para que la tele lo lea tal cual. Los de la nube, que no se pueden leer a saltos, se copian antes. */
    private fun content(item: CastItem, file: (String) -> File): MediaServer.Content {
        if (!item.isUri) return MediaServer.FileContent(File(item.source))
        val size = descriptor(item).use {
            runCatching { Os.lseek(it.fileDescriptor, 0, OsConstants.SEEK_SET); it.statSize }.getOrDefault(-1)
        }
        if (size <= 0) return MediaServer.FileContent(copyOf(null, item, file))
        return object : MediaServer.Content {
            override val length = size
            override fun open(from: Long): InputStream {
                val stream = ParcelFileDescriptor.AutoCloseInputStream(descriptor(item))
                (stream as FileInputStream).channel.position(from)
                return stream
            }
        }
    }

    /** ffmpeg no puede abrir los archivos de otras apps. */
    private fun local(job: Job, file: (String) -> File) = if (job.item.isUri) copyOf(job, job.item, file) else File(job.item.source)

    private fun copyOf(job: Job?, item: CastItem, file: (String) -> File): File {
        val target = file("bin")
        (context.contentResolver.openInputStream(Uri.parse(item.source)) ?: throw IOException("no se puede leer")).use { input ->
            target.outputStream().use { out -> copy(input, out) { if (job?.cancelled == true) throw IOException("cancelado") } }
        }
        return target
    }

    private fun run(job: Job, name: String, args: List<String>, onLine: (String) -> Unit) {
        val errors = File(folder, "errors.txt")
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
        if (job.cancelled) throw IOException("cancelado")
        if (code != 0) throw IOException("$name $code: ${errors.readText().takeLast(2000)}")
    }

    companion object {
        private const val TAG = "CastPreparer"
        private const val WIDTH = 1920
        private const val HEIGHT = 1080
        private const val MAX_LOOPS = 500
        private const val MIN_SPACE = 1L shl 30

        private fun number(line: String, key: String) = if (line.startsWith(key)) line.removePrefix(key).trim().toLongOrNull() else null

        private fun explain(e: Throwable) = when {
            Regex("no space left|ENOSPC", RegexOption.IGNORE_CASE).containsMatchIn(e.message.orEmpty()) -> "No queda espacio en el móvil para prepararlo."
            e is SecurityException || e is java.io.FileNotFoundException -> "Ya no se puede abrir: se ha borrado o movido. Quítalo y vuelve a añadirlo."
            else -> "No se ha podido abrir el archivo."
        }

        /** El tipo con el que se anuncia a la tele, o null si no abre esa clase de archivo. Los MOV y 3GP son MP4 por dentro. */
        fun containerOf(type: String) = when (type) {
            "video/mp4", "video/quicktime", "video/x-m4v", "video/3gpp", "video/3gpp2" -> "video/mp4"
            "video/webm" -> "video/webm"
            else -> null
        }

        /**
         * Los Chromecast de HDMI y las pantallas de Google. Todos los que se llaman solo «Chromecast» cuentan, aunque
         * alguno pueda con más: el nombre no los distingue, y con un vídeo que no admiten se oye el sonido sin imagen.
         */
        fun isBasic(model: String) = model.trim().lowercase().let { it == "chromecast" || it.startsWith("google home hub") || it.startsWith("google nest hub") }

        /** Lo que abren casi todas las teles con DLNA. Las que no puedan con HEVC lo dicen, y entonces se convierte. */
        fun playsWithDlna(video: String?, audio: String?) =
            video in setOf("video/avc", "video/hevc") && audio in setOf(null, "audio/mp4a-latm", "audio/mpeg")

        /** https://developers.google.com/cast/docs/media */
        fun plays(video: String?, audio: String?, width: Int, height: Int, basic: Boolean): Boolean {
            val sound = audio == null || audio in setOf("audio/mp4a-latm", "audio/mpeg", "audio/opus", "audio/vorbis", "audio/flac")
            val image = when (video) {
                "video/avc" -> !basic || width.toLong() * height <= 1920 * 1088
                "video/x-vnd.on2.vp8" -> true
                "video/hevc", "video/x-vnd.on2.vp9" -> !basic
                else -> false
            }
            return sound && image
        }
    }
}
