package io.github.mrsantazos.mp4agif

import java.util.Locale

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
data class Input(val path: String, val hasAudio: Boolean, val transfer: String?, val matrix: String?, val height: Int)

/** Traduce los ajustes de la página a los argumentos de ffmpeg. */
object FfmpegArgs {
    fun build(c: Conversion, inputs: List<Input>, output: String): List<String> {
        val video = c.format == "mp4"
        // en GIF y PNG la velocidad cambia los fotogramas por segundo; en MP4, qué momentos se eligen
        val rate = if (video) c.fps else (c.fps * c.speed).coerceAtMost(if (c.format == "gif") 50.0 else 1000.0)
        val sound = video && c.audio && inputs.any { it.hasAudio }
        val args = mutableListOf("-nostdin", "-hide_banner", "-loglevel", "error", "-progress", "pipe:1", "-y")
        val graph = StringBuilder()
        c.clips.forEachIndexed { i, clip ->
            val input = inputs[i]
            args += listOf("-ss", n(clip.start), "-t", n(clip.end - clip.start), "-i", input.path)
            graph.append("[$i:v:0]${picture(c, clip, input, rate, video)}[v$i];")
            if (sound) graph.append(sound(i, clip, input, c.speed)).append("[a$i];")
        }
        c.clips.indices.forEach { graph.append("[v$it]").append(if (sound) "[a$it]" else "") }
        graph.append("concat=n=${c.clips.size}:v=1:a=${if (sound) 1 else 0}[v]").append(if (sound) "[a]" else "")
        if (c.format == "gif") {
            // una paleta propia en cada fotograma, sin guardar el vídeo entero en memoria
            graph.append(";[v]split[p][q];[p]palettegen=max_colors=${c.colors}:stats_mode=single:reserve_transparent=0[pal];")
                .append("[q][pal]paletteuse=new=1:dither=${if (c.dither) "floyd_steinberg" else "none"}[out]")
        }
        args += listOf("-filter_complex", graph.toString(), "-map", if (c.format == "gif") "[out]" else "[v]")
        if (sound) args += listOf("-map", "[a]", "-c:a", "aac", "-b:a", "256k")
        args += listOf("-frames:v", "${c.frames}", "-map_metadata", "-1")
        args += when (c.format) {
            "gif" -> listOf("-gifflags", "-transdiff", "-loop", if (c.loop) "0" else "-1", "-f", "gif")
            "png" -> listOf("-c:v", "apng", "-pred", "mixed", "-plays", if (c.loop) "0" else "1", "-f", "apng")
            else -> listOf(
                "-c:v", "libx264", "-preset", "veryfast", "-crf", mapOf("max" to "16", "high" to "20").getOrDefault(c.quality, "26"),
                "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", "tv",
                "-movflags", "+faststart", "-f", "mp4",
            )
        }
        return args + output
    }

    /** Una copia ligera en vídeo de un GIF o PNG animado que el WebView no puede enseñar. */
    fun preview(format: String, input: String, output: String) = listOf(
        "-nostdin", "-hide_banner", "-loglevel", "error", "-y", "-f", if (format == "png") "apng" else "gif", "-i", input,
        "-vf", "scale=w='trunc(min(720,iw)/2)*2':h=-2,format=yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18",
        "-movflags", "+faststart", "-f", "mp4", output,
    )

    private fun picture(c: Conversion, clip: Clip, input: Input, rate: Double, video: Boolean): String {
        val steps = mutableListOf("setpts=PTS/${n(c.speed)}", "fps=${n(rate)}:start_time=0")
        if (clip.cropW < 1 || clip.cropH < 1) {
            steps += "crop=iw*${n(clip.cropW)}:ih*${n(clip.cropH)}:iw*${n(clip.x)}:ih*${n(clip.y)}"
        }
        val hdr = input.transfer == "smpte2084" || input.transfer == "arib-std-b67"
        if (hdr) {
            // los móviles graban en HDR: sin esto, los colores salen apagados. 203 nits es el blanco normal en HDR
            steps += "setparams=color_trc=${input.transfer}:color_primaries=bt2020:colorspace=bt2020nc"
            steps += "zscale=t=linear:npl=203,format=gbrpf32le,zscale=p=bt709,tonemap=mobius:desat=0:peak=5:param=0.6"
            steps += "zscale=t=bt709:m=bt709:r=tv,format=yuv420p"
        }
        val guess = if (!hdr && input.matrix in setOf(null, "unknown") && input.height >= 720) ":in_color_matrix=bt709" else ""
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
