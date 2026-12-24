package io.github.mrsantazos.mp4agif

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

class GifMergeTest {
    private class Frame(val delay: Int, val color: Int)

    private val red = 0
    private val green = 1
    private val blue = 2

    /** Un GIF con cada fotograma de un solo color de la paleta. Sin comprimir de verdad: un código de borrado cada dos píxeles. */
    private fun gif(width: Int, height: Int, vararg frames: Frame, end: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        fun short(n: Int) = out.write(byteArrayOf(n.toByte(), (n shr 8).toByte()))
        out.write("GIF89a".toByteArray())
        short(width)
        short(height)
        out.write(byteArrayOf(0x91.toByte(), 0, 0))
        out.write(intArrayOf(255, 0, 0, 0, 255, 0, 0, 0, 255, 0, 0, 0).map(Int::toByte).toByteArray())
        for (frame in frames) {
            out.write(byteArrayOf(0x21, 0xF9.toByte(), 4, 0, frame.delay.toByte(), (frame.delay shr 8).toByte(), 0, 0, 0x2C, 0, 0, 0, 0))
            short(width)
            short(height)
            out.write(byteArrayOf(0, 2))
            // códigos de 3 bits: 4 borra el diccionario y 5 termina
            val codes = (0 until width * height).flatMap { if (it % 2 == 0) listOf(4, frame.color) else listOf(frame.color) } + 5
            val bits = codes.flatMap { code -> (0..2).map { code shr it and 1 } }
            val data = bits.chunked(8).map { byte -> byte.foldIndexed(0) { i, sum, bit -> sum or (bit shl i) }.toByte() }
            for (block in data.chunked(255)) {
                out.write(block.size)
                out.write(block.toByteArray())
            }
            out.write(0)
        }
        if (end) out.write(0x3B)
        return out.toByteArray()
    }

    private fun read(bytes: ByteArray) = GifInfo.read(bytes.inputStream())

    @Test
    fun addsUpTheTimeOfEveryFrame() {
        assertEquals(GifInfo(32, 16, 3, 5 + 10 + 200), read(gif(32, 16, Frame(5, red), Frame(0, green), Frame(200, blue))))
        assertEquals(GifInfo.STILL, read(gif(32, 16, Frame(0, red))).centis)
    }

    @Test
    fun readsWhatItCanOfADamagedFile() {
        val whole = gif(32, 16, Frame(5, red), Frame(7, green), end = false)
        assertEquals(12, read(whole).centis)
        assertEquals(1, read(whole.copyOf(whole.size - 20)).frames)
        assertThrows(IOException::class.java) { read(whole.copyOf(30)) }
        assertThrows(IOException::class.java) { read("no es un GIF, es otra cosa".toByteArray()) }
    }

    /** Une de verdad si hay ffmpeg en el ordenador, y mira qué color hay en cada momento. */
    @Test
    fun everyGifIsSeenWholeAndInOrder() {
        assumeTrue(runCatching { run("ffmpeg", "-version") }.isSuccess)
        val folder = File.createTempFile("gifs", "").apply { delete(); mkdirs() }
        try {
            val gifs = listOf(
                // el último fotograma dura mucho más que los demás
                gif(64, 32, Frame(6, red), Frame(100, green)),
                gif(20, 40, Frame(2, blue), Frame(3, red), Frame(2, blue), Frame(3, green)),
                gif(64, 32, Frame(0, red)),
            )
            val pieces = gifs.mapIndexed { i, bytes ->
                val source = File(folder, "$i.gif").apply { writeBytes(bytes) }
                File(folder, "it's $i.mp4").path.also { run(*(listOf("ffmpeg") + FfmpegArgs.gifToVideo(source.path, read(bytes), 64, 32, it)).toTypedArray()) }
            }
            val list = File(folder, "list.txt").apply { writeText(FfmpegArgs.joinList(pieces)) }
            val out = File(folder, "out.mp4").path
            run(*(listOf("ffmpeg") + FfmpegArgs.join(list.path, out)).toTypedArray())

            val times = run("ffprobe", "-v", "error", "-select_streams", "v", "-show_entries", "frame=pts_time", "-of", "csv=p=0", out)
                .lines().mapNotNull { it.trim(',', ' ').toDoubleOrNull() }
            assertEquals(53 + 5 + 150, times.size)
            times.forEachIndexed { i, time -> assertEquals(i / 50.0, time, 0.002) }

            // el píxel del centro de cada fotograma
            val raw = File(folder, "raw").path
            run("ffmpeg", "-v", "error", "-i", out, "-vf", "crop=2:2:32:16,scale=1:1", "-pix_fmt", "rgb24", "-f", "rawvideo", raw)
            val colors = File(raw).readBytes().toList().chunked(3).map { p -> p.indices.maxBy { p[it].toInt() and 255 } }
            assertEquals(List(3) { red } + List(50) { green }, colors.take(53))
            assertEquals(listOf(blue, red, blue, green), colors.subList(53, 58).fold(listOf<Int>()) { all, c -> if (all.lastOrNull() == c) all else all + c })
            assertTrue(colors.drop(58).all { it == red })
        } finally {
            folder.deleteRecursively()
        }
    }

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { output }
        return output
    }
}
