package io.github.mrsantazos.mp4agif

import java.util.Locale
import kotlin.math.abs

/** Un tramo de un vídeo. x, y, cropW y cropH van de 0 a 1; width y height son el tamaño dentro del resultado sin girar. */
data class Clip(
    val source: String, val start: Double, val end: Double,
    val x: Double, val y: Double, val cropW: Double, val cropH: Double,
    val width: Int, val height: Int,
)

/** Lo que se elige en la página. width y height son el tamaño del resultado antes de girarlo. */
data class Conversion(
    val format: String, val width: Int, val height: Int, val rotation: Int,
    val fps: Double, val speed: Double, val frames: Int, val loop: Boolean,
    val colors: Int, val dither: Boolean, val quality: String, val audio: Boolean, val clips: List<Clip>,
)

/** Lo que hace falta saber de cada archivo antes de convertirlo. */
data class Input(val path: String, val hasAudio: Boolean, val transfer: String?, val matrix: String?, val height: Int, val width: Int = 0) {
    val hdr get() = transfer == "smpte2084" || transfer == "arib-std-b67"
}

/** Un trozo de un tramo: count fotogramas del resultado desde first, o hasta el final del tramo si count es null. */
data class Part(val clip: Int, val first: Int, val count: Int?)

/** Traduce los ajustes de la página a los argumentos de ffmpeg. */
object FfmpegArgs {
    /** Fotogramas por segundo. En GIF y PNG los cambia la velocidad; en MP4, la velocidad cambia qué momentos se eligen. */
    fun rate(c: Conversion) =
        if (c.format == "mp4") c.fps else (c.fps * c.speed).coerceAtMost(if (c.format == "gif") 50.0 else 1000.0)

    /**
     * Reparte un GIF o PNG en trozos para convertirlos a la vez: sus fotogramas no dependen unos de otros, y ffmpeg solo
     * usaría un núcleo. Son más trozos que procesos porque unos núcleos son más lentos que otros.
     */
    fun parts(c: Conversion, workers: Int): List<Part> {
        val size = maxOf((c.frames + workers * 3 - 1) / (workers * 3), 10)
        return c.clips.flatMapIndexed { i, clip ->
            val frames = Math.round((clip.end - clip.start) / c.speed * rate(c)).toInt()
            val count = maxOf(frames / size, 1)
            (0 until count).map { Part(i, it * size, if (it == count - 1) null else size) }
        }
    }

    /** Bytes que puede llegar a ocupar cada ffmpeg de [buildPart], según lo medido con vídeos de hasta 4K. */
    fun memory(c: Conversion, input: Input): Long {
        val source = input.height.toLong() * (if (input.width > 0) input.width else input.height * 2)
        return 60_000_000 + source * (if (input.hdr) 62 else 24) + c.width.toLong() * c.height * 50
    }

    /** Convierte un solo trozo, con los mismos fotogramas que tendría en el resultado completo. */
    fun buildPart(c: Conversion, part: Part, input: Input, output: String): List<String> {
        val whole = c.clips[part.clip]
        val rate = rate(c)
        val clip = whole.copy(start = whole.start + part.first * c.speed / rate)
        val length = n(clip.end - clip.start)
        // sin accurate_seek también llega el fotograma anterior al corte, que es el que se ve hasta el siguiente
        val seek = if (part.first == 0) listOf("-ss", n(clip.start), "-t", length) else listOf("-noaccurate_seek", "-ss", n(clip.start))
        val graph = StringBuilder("[0:v:0]")
        if (part.first > 0) graph.append("trim=end=$length,")
        graph.append(picture(c, clip, input, rate, false, part.count)).append("[v]")
        if (c.format == "gif") graph.append(palette(c))
        return COMMON + listOf("-filter_complex_threads", "1", "-threads", "1") + seek + listOf("-i", input.path) +
            listOf("-filter_complex", graph.toString(), "-map", if (c.format == "gif") "[out]" else "[v]") +
            listOf("-frames:v", "${part.count ?: c.frames}", "-map_metadata", "-1") + encoder(c) + output
    }

    fun build(c: Conversion, inputs: List<Input>, output: String): List<String> {
        val video = c.format == "mp4"
        val rate = rate(c)
        val sound = video && c.audio && inputs.any { it.hasAudio }
        val args = COMMON.toMutableList()
        val graph = StringBuilder()
        c.clips.forEachIndexed { i, clip ->
            val input = inputs[i]
            args += listOf("-ss", n(clip.start), "-t", n(clip.end - clip.start), "-i", input.path)
            graph.append("[$i:v:0]${picture(c, clip, input, rate, video)}[v$i];")
            if (sound) graph.append(sound(i, clip, input, c.speed)).append("[a$i];")
        }
        c.clips.indices.forEach { graph.append("[v$it]").append(if (sound) "[a$it]" else "") }
        graph.append("concat=n=${c.clips.size}:v=1:a=${if (sound) 1 else 0}[v]").append(if (sound) "[a]" else "")
        if (c.format == "gif") graph.append(palette(c))
        args += listOf("-filter_complex", graph.toString(), "-map", if (c.format == "gif") "[out]" else "[v]")
        if (sound) args += listOf("-map", "[a]", "-c:a", "aac", "-b:a", "256k")
        args += listOf("-frames:v", "${c.frames}", "-map_metadata", "-1")
        return args + encoder(c) + output
    }

    private val COMMON = listOf("-nostdin", "-hide_banner", "-loglevel", "error", "-progress", "pipe:1", "-y")

    /** Una paleta propia en cada fotograma, sin guardar el vídeo entero en memoria. */
    private fun palette(c: Conversion) =
        ";[v]split[p][q];[p]palettegen=max_colors=${c.colors}:stats_mode=single:reserve_transparent=0[pal];" +
            "[q][pal]paletteuse=new=1:dither=${if (c.dither) "floyd_steinberg" else "none"}[out]"

    private fun encoder(c: Conversion) = when (c.format) {
        "gif" -> listOf("-gifflags", "-transdiff", "-loop", if (c.loop) "0" else "-1", "-f", "gif")
        "png" -> listOf("-c:v", "apng", "-pred", "mixed", "-plays", if (c.loop) "0" else "1", "-f", "apng")
        else -> h264(mapOf("max" to "16", "high" to "20").getOrDefault(c.quality, "26"))
    }

    private fun h264(crf: String) = listOf(
        "-c:v", "libx264", "-preset", "veryfast", "-crf", crf,
        "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", "tv",
        "-movflags", "+faststart", "-f", "mp4",
    )

    /**
     * Una vuelta entera de un GIF, en un vídeo de ese tamaño y de los fotogramas exactos que le tocan. Los de todos los
     * GIF salen iguales por dentro, así que [join] los une sin volver a codificarlos.
     */
    fun gifToVideo(gif: String, info: GifInfo, width: Int, height: Int, output: String): List<String> {
        val ratio = info.width.toDouble() / info.height * height / width
        val (w, h) = when {
            abs(ratio - 1) <= 0.01 -> width to height
            ratio > 1 -> width to even(width.toDouble() * info.height / info.width)
            else -> even(height.toDouble() * info.width / info.height) to height
        }
        val frames = gifFrames(info)
        val steps = listOf(
            "format=gbrap,premultiply=inplace=1", // lo transparente, en negro
            "scale=$w:$h:flags=lanczos:out_color_matrix=bt709:out_range=tv,format=yuv420p",
            "pad=$width:$height:(ow-iw)/2:(oh-ih)/2,setsar=1",
            // el último fotograma también dura lo suyo
            "fps=$GIF_FPS:start_time=0,tpad=stop_mode=clone:stop=$frames,trim=end_frame=$frames",
        )
        return COMMON + listOf("-f", "gif", "-ignore_loop", "1", "-i", gif, "-vf", steps.joinToString(","), "-an", "-map_metadata", "-1") +
            h264("16") + output
    }

    /** Los GIF cambian de imagen cada 2 centésimas como mucho: a 50 fps se ven todos sus fotogramas y con su duración. */
    private const val GIF_FPS = 50

    fun gifFrames(info: GifInfo) = Math.round(info.centis * GIF_FPS / 100.0).toInt().coerceAtLeast(1)

    /** list: un archivo de texto hecho con [joinList]. */
    fun join(list: String, output: String) =
        COMMON + listOf("-f", "concat", "-safe", "0", "-i", list, "-c", "copy", "-movflags", "+faststart", "-f", "mp4", output)

    fun joinList(files: List<String>) = files.joinToString("") { "file '${it.replace("'", "'\\''")}'\n" }

    private fun even(size: Double) = maxOf(2, Math.round(size / 2).toInt() * 2)

    /** Una copia ligera en vídeo de un GIF o PNG animado que el WebView no puede enseñar. */
    fun preview(format: String, input: String, output: String) = listOf(
        "-nostdin", "-hide_banner", "-loglevel", "error", "-y", "-f", if (format == "png") "apng" else "gif", "-i", input,
        "-vf", "scale=w='trunc(min(720,iw)/2)*2':h=-2,format=yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18",
        "-movflags", "+faststart", "-f", "mp4", output,
    )

    /** Los móviles graban en HDR: sin esto, los colores salen apagados. 203 nits es el blanco normal en HDR. */
    private fun toneMap(input: Input) = listOf(
        "setparams=color_trc=${input.transfer}:color_primaries=bt2020:colorspace=bt2020nc",
        "zscale=t=linear:npl=203,format=gbrpf32le,zscale=p=bt709,tonemap=mobius:desat=0:peak=5:param=0.6",
        "zscale=t=bt709:m=bt709:r=tv,format=yuv420p",
    )

    /** Un MP4 que admite cualquier Chromecast: H.264 de hasta 1080p y 30 fps. */
    fun forTv(input: Input, output: String, look: Look = Look.PLAIN): List<String> {
        val filters = looks(look) + (if (input.hdr) toneMap(input) else emptyList()) + TV_SIZE + "format=yuv420p"
        return COMMON + listOf("-i", input.path, "-map", "0:v:0", "-map", "0:a:0?", "-vf", filters.joinToString(","), "-fpsmax", "30") +
            listOf("-c:v", "libx264", "-preset", if (look.on) "superfast" else "veryfast", "-crf", "21", "-maxrate", "10M", "-bufsize", "20M") + TV_LEVEL +
            tempo(look.speed) + listOf("-c:a", "aac", "-b:a", "192k", "-ac", "2", "-map_metadata", "-1", "-movflags", "+faststart", "-f", "mp4", output)
    }

    /** Cambia la velocidad sin tocar las imágenes, solo cuándo sale cada una. Tarda segundos aunque el vídeo sea largo. */
    fun retimeForTv(input: String, speed: Double, output: String) =
        COMMON + listOf("-i", input, "-map", "0:v:0", "-map", "0:a:0?", "-c:v", "copy", "-bsf:v", "setts=ts=TS/${n(speed)}:duration=DURATION/${n(speed)}") +
            tempo(speed) + listOf("-c:a", "aac", "-b:a", "192k", "-ac", "2", "-map_metadata", "-1", "-movflags", "+faststart", "-f", "mp4", output)

    /** La velocidad del sonido, sin que las voces se vuelvan agudas o graves. Cada paso puede ir de la mitad al doble. */
    private fun tempo(speed: Double): List<String> {
        if (speed == 1.0) return emptyList()
        val steps = ArrayList<Double>()
        var left = speed
        while (left > 2) { steps += 2.0; left /= 2 }
        while (left < 0.5) { steps += 0.5; left /= 0.5 }
        return listOf("-af", (steps + left).joinToString(",") { "atempo=${n(it)}" })
    }

    private fun looks(look: Look) = listOfNotNull(look.zoom.filter().takeIf { look.zoom.on }, "setpts=PTS/${n(look.speed)}".takeIf { look.fast })

    /** Lo mismo, si ya es H.264 y solo falla el tipo de archivo. */
    fun repackForTv(input: String, output: String) =
        COMMON + listOf("-i", input, "-map", "0:v:0", "-map", "0:a:0?", "-c", "copy", "-movflags", "+faststart", "-f", "mp4", output)

    /** Un GIF o PNG animado, una sola vuelta. */
    fun animationForTv(input: String, output: String, look: Look = Look.PLAIN) =
        COMMON + listOf("-i", input, "-vf", (looks(look) + "fps=$TV_FPS" + TV_SIZE + "format=yuv420p").joinToString(","), "-an") +
            listOf("-c:v", "libx264", "-preset", "veryfast", "-crf", "18", "-maxrate", "12M", "-bufsize", "24M") + TV_LEVEL +
            listOf("-movflags", "+faststart", "-f", "mp4", output)

    /** Repite un vídeo sin volver a codificarlo. */
    fun repeat(input: String, times: Int, output: String) =
        COMMON + listOf("-stream_loop", "${times - 1}", "-i", input, "-c", "copy", "-movflags", "+faststart", "-f", "mp4", output)

    const val TV_FPS = 30
    private const val TV_SIZE = "scale=w='min(1920,iw)':h='min(1080,ih)':force_original_aspect_ratio=decrease:force_divisible_by=2:flags=bicubic,setsar=1"
    private val TV_LEVEL = listOf("-profile:v", "high", "-level", "4.1")

    private fun picture(c: Conversion, clip: Clip, input: Input, rate: Double, video: Boolean, count: Int? = null): String {
        val steps = mutableListOf("setpts=PTS/${n(c.speed)}", "fps=${n(rate)}:start_time=0")
        if (count != null) steps += "trim=end_frame=$count"
        if (clip.cropW < 1 || clip.cropH < 1) {
            steps += "crop=iw*${n(clip.cropW)}:ih*${n(clip.cropH)}:iw*${n(clip.x)}:ih*${n(clip.y)}"
        }
        if (input.hdr) steps += toneMap(input)
        val guess = if (!input.hdr && input.matrix in setOf(null, "unknown") && input.height >= 720) ":in_color_matrix=bt709" else ""
        val target = if (video) ":out_color_matrix=bt709:out_range=tv" else ""
        steps += "scale=${clip.width}:${clip.height}:flags=lanczos$guess$target"
        steps += "format=${if (video) "yuv420p" else "rgb24"}"
        if (clip.width != c.width || clip.height != c.height) steps += "pad=${c.width}:${c.height}:(ow-iw)/2:(oh-ih)/2"
        when (c.rotation) {
            90 -> steps += "transpose=1"
            180 -> steps += "hflip,vflip"
            270 -> steps += "transpose=2"
        }
        steps += "setsar=1"
        return steps.joinToString(",")
    }

    private fun sound(i: Int, clip: Clip, input: Input, speed: Double): String {
        val length = n((clip.end - clip.start) / speed)
        val stereo = "aformat=sample_fmts=fltp:sample_rates=48000:channel_layouts=stereo"
        if (!input.hasAudio) return "anullsrc=r=48000:cl=stereo,atrim=0:$length,$stereo"
        val tempo = if (speed == 1.0) "" else "asetrate=${Math.round(48000 * speed)},"
        return "[$i:a:0]aresample=48000:async=1:first_pts=0,${tempo}aresample=48000,apad,atrim=0:$length,$stereo"
    }

    private fun n(value: Double) = String.format(Locale.ROOT, "%.6f", value)
}
