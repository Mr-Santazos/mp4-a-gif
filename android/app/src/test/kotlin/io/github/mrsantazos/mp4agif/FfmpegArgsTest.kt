package io.github.mrsantazos.mp4agif

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class FfmpegArgsTest {
    private fun clip(start: Double = 0.0, end: Double = 2.0, width: Int = 320, height: Int = 180) =
        Clip("a", start, end, 0.0, 0.0, 1.0, 1.0, width, height)

    private fun conversion(format: String, vararg clips: Clip) =
        Conversion(format, 320, 180, 0, 10.0, 1.0, 20 * clips.size, true, 256, true, "max", true, clips.toList())

    private fun input(path: String = "a.mp4", audio: Boolean = true) = Input(path, audio, null, null, 360)

    private fun graph(args: List<String>) = args[args.indexOf("-filter_complex") + 1]

    @Test
    fun speedChangesTheRateOfImagesButNotOfVideo() {
        assertTrue("fps=20.000000" in graph(FfmpegArgs.build(conversion("gif", clip()).copy(speed = 2.0), listOf(input()), "o")))
        assertTrue("fps=10.000000" in graph(FfmpegArgs.build(conversion("mp4", clip()).copy(speed = 2.0), listOf(input()), "o")))
    }

    @Test
    fun audioOnlyWhenThereIsSome() {
        assertFalse("[a]" in FfmpegArgs.build(conversion("mp4", clip()), listOf(input(audio = false)), "o"))
        val mixed = graph(FfmpegArgs.build(conversion("mp4", clip(), clip()), listOf(input(), input(audio = false)), "o"))
        assertTrue("anullsrc" in mixed && "[1:a:0]" !in mixed)
    }

    /** Convierte de verdad si hay ffmpeg en el ordenador. */
    @Test
    fun convertsWithFfmpeg() {
        assumeTrue(runCatching { run("ffmpeg", "-version") }.isSuccess)
        val folder = File.createTempFile("mp4agif", "").apply { delete(); mkdirs() }
        try {
            val source = File(folder, "a.mp4").path
            run(
                "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc=s=640x360:r=30:d=3", "-f", "lavfi", "-i", "sine=d=3",
                "-c:v", "mpeg4", "-c:a", "aac", source
            )
            val rotated = conversion("mp4", clip(1.0, 3.0), clip(0.0, 2.0, 100, 180)).copy(rotation = 90)
            check(folder, rotated, listOf(input(source), input(source)), "180x320", 40, audio = true)
            check(folder, rotated.copy(speed = 2.0, frames = 20), listOf(input(source), input(source, false)), "180x320", 20, audio = true)
            check(folder, conversion("gif", clip()), listOf(input(source)), "320x180", 20, audio = false)
            checkPreview(folder, "gif")
            check(folder, conversion("png", clip()).copy(loop = false), listOf(input(source)), "320x180", 20, audio = false)
            checkPreview(folder, "png")
            val hdr = File(folder, "hdr.mp4").path
            val toHdr = "setparams=color_trc=bt709:color_primaries=bt709:colorspace=bt709,zscale=t=arib-std-b67:p=bt2020:m=bt2020nc,format=yuv420p10le"
            run("ffmpeg", "-v", "error", "-i", source, "-vf", "scale=out_color_matrix=bt709,format=yuv444p,$toHdr", "-c:v", "libx265", "-an", hdr)
            val zoom = clip().copy(x = 0.25, y = 0.25, cropW = 0.5, cropH = 0.5)
            check(folder, conversion("mp4", zoom), listOf(input(hdr, false).copy(transfer = "arib-std-b67")), "320x180", 20, audio = false)
        } finally {
            folder.deleteRecursively()
        }
    }

    private fun check(folder: File, c: Conversion, inputs: List<Input>, size: String, frames: Int, audio: Boolean) {
        val out = File(folder, "out.${c.format}").path
        run("ffmpeg", *FfmpegArgs.build(c, inputs, out).toTypedArray())
        val video = run(
            "ffprobe", "-v", "error", "-count_frames", "-select_streams", "v", "-show_entries", "stream=width,height,nb_read_frames",
            "-of", "csv=p=0:s=x", out
        ).trim()
        assertEquals("${size}x$frames", video)
        val sound = run("ffprobe", "-v", "error", "-select_streams", "a", "-show_entries", "stream=duration", "-of", "csv=p=0", out).trim()
        assertEquals(audio, sound.isNotEmpty())
        if (audio) assertEquals(frames / c.fps, sound.toDouble(), 0.05)
    }

    private fun checkPreview(folder: File, format: String) {
        val out = File(folder, "preview.mp4").path
        run("ffmpeg", *FfmpegArgs.preview(format, File(folder, "out.$format").path, out).toTypedArray())
        val size = run("ffprobe", "-v", "error", "-count_frames", "-show_entries", "stream=width,height,nb_read_frames", "-of", "csv=p=0:s=x", out)
        assertEquals("320x180x20", size.trim())
    }

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { output }
        return output
    }
}
