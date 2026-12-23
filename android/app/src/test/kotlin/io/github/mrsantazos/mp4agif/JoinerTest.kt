package io.github.mrsantazos.mp4agif

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Convertir por trozos y unirlos tiene que dar los mismos fotogramas que convertirlo todo de una vez. */
class JoinerTest {
    private lateinit var folder: File
    private lateinit var source: Input

    @Before
    fun create() {
        assumeTrue(runCatching { run("ffmpeg", "-version") }.isSuccess)
        folder = File.createTempFile("mp4agif", "").apply { delete(); mkdirs() }
        source = video("a.mp4", "testsrc2=s=640x360:r=30:d=6")
    }

    @After
    fun delete() {
        if (::folder.isInitialized) folder.deleteRecursively()
    }

    private fun video(name: String, filter: String, vararg options: String): Input {
        val path = File(folder, name).path
        run("ffmpeg", "-v", "error", "-f", "lavfi", "-i", filter, "-pix_fmt", "yuv420p", "-g", "60", *options, path)
        return Input(path, false, null, null, 360, 640)
    }

    private fun clip(start: Double = 0.0, end: Double = 6.0, width: Int = 320, height: Int = 180) =
        Clip("a", start, end, 0.0, 0.0, 1.0, 1.0, width, height)

    private fun conversion(format: String, fps: Double, speed: Double, vararg clips: Clip) = Conversion(
        format, 320, 180, 0, fps, speed, clips.sumOf { Math.round((it.end - it.start) * fps).toInt() }, true, 64, true, "max", false, clips.toList()
    )

    @Test fun gif() = same(conversion("gif", 10.0, 1.0, clip()), source)

    @Test fun png() = same(conversion("png", 10.0, 1.0, clip()), source)

    @Test fun moreImagesThanTheVideo() = same(conversion("gif", 50.0, 1.0, clip(0.0, 3.0)), video("slow.mp4", "testsrc2=s=640x360:r=24:d=4"))

    @Test fun otherSpeed() = same(conversion("gif", 10.0, 1.5, clip(0.4, 5.6)), source)

    /** Cada imagen cae justo entre dos fotogramas del vídeo, y ffmpeg elige uno u otro según cómo redondee. */
    @Test fun imagesBetweenTwoFrames() = same(conversion("gif", 15.0, 1.5, clip(0.4, 5.6)), source, exact = false)

    @Test fun webm() = same(conversion("png", 12.0, 0.5, clip(1.0, 5.0)), video("a.webm", "testsrc2=s=640x360:r=25:d=6", "-c:v", "libvpx", "-deadline", "realtime"))

    @Test
    fun screenRecordingWithoutChanges() {
        // las grabaciones de pantalla no guardan fotogramas mientras no cambia nada
        val still = video("still.mp4", "testsrc2=s=640x360:r=30:d=6,select='lt(n,20)+gt(n,130)'", "-fps_mode", "vfr")
        same(conversion("gif", 10.0, 1.0, clip()), still)
    }

    @Test
    fun severalRotatedAndCroppedClips() {
        val zoom = clip(1.0, 4.0, 100, 180).copy(x = 0.25, y = 0.25, cropW = 0.5, cropH = 0.5)
        for (format in listOf("gif", "png")) same(conversion(format, 10.0, 1.0, zoom, clip(2.0, 5.5)).copy(rotation = 90, loop = false), source)
    }

    @Test
    fun partsCoverEveryImageOnce() {
        val c = conversion("gif", 10.0, 1.0, clip(), clip(0.0, 0.5))
        val parts = FfmpegArgs.parts(c, 2)
        assertEquals(listOf(0, 11, 22, 33, 44), parts.filter { it.clip == 0 }.map { it.first })
        assertEquals(listOf(11, 11, 11, 11, null), parts.filter { it.clip == 0 }.map { it.count })
        assertEquals(listOf(Part(1, 0, null)), parts.filter { it.clip == 1 })
    }

    private fun same(c: Conversion, input: Input, exact: Boolean = true) {
        val whole = File(folder, "whole.${c.format}")
        run("ffmpeg", *FfmpegArgs.build(c, c.clips.map { input }, whole.path).toTypedArray())
        val parts = FfmpegArgs.parts(c, 2)
        assertTrue("${parts.size}", parts.size > 2)
        val pieces = parts.mapIndexed { i, part ->
            val file = File(folder, "part$i.${c.format}")
            val log = run("ffmpeg", *FfmpegArgs.buildPart(c, part, input, file.path).toTypedArray())
            val frames = Regex("frame=\\s*(\\d+)").findAll(log).last().groupValues[1].toInt()
            part.count?.let { assertEquals("$part", it, frames) }
            Piece(file, frames)
        }
        val joined = File(folder, "joined.${c.format}")
        Joiner.join(c.format, pieces, joined, FfmpegArgs.rate(c), c.loop, c.frames)
        assertTrue(pieces.none { it.file.exists() })
        val expected = hashes(whole, c.format)
        assertEquals(c.frames, expected.size)
        val found = hashes(joined, c.format)
        if (exact) assertEquals(expected, found) else assertEquals(expected.size, found.size)
        assertEquals(c.frames / FfmpegArgs.rate(c), duration(joined, c.format), 0.02)
    }

    private fun demuxer(format: String) = if (format == "png") "apng" else "gif"

    /** El contenido de cada fotograma, sin su duración: ffmpeg redondea de otra forma. */
    private fun hashes(file: File, format: String) = run(
        "ffmpeg", "-v", "error", "-f", demuxer(format), "-i", file.path, "-pix_fmt", "rgb24", "-fps_mode", "passthrough", "-f", "framemd5", "-"
    ).lines().filter { it.startsWith("0,") }.map { it.substringAfterLast(",").trim() }

    private fun duration(file: File, format: String) = run(
        "ffprobe", "-v", "error", "-f", demuxer(format), "-show_entries", "packet=duration_time", "-of", "csv=p=0", file.path
    ).lines().mapNotNull { it.trim(',', ' ').toDoubleOrNull() }.sum()

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { output }
        return output
    }
}
