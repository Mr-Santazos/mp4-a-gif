package io.github.mrsantazos.mp4agif

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URI

class CastTest {
    @Test
    fun message() {
        val message = CastMessage("sender-0", "receiver-0", "urn:x", "ñ".repeat(200))
        val bytes = message.encode()
        assertEquals(bytes.size - 4, bytes[2] * 256 + (bytes[3].toInt() and 0xff))
        assertEquals(message, CastMessage.decode(bytes.copyOfRange(4, bytes.size)))
        assertArrayEquals(
            byteArrayOf(0, 0, 0, 15, 8, 0, 18, 1, 97, 26, 1, 98, 34, 1, 99, 40, 0, 50, 0),
            CastMessage("a", "b", "c", "").encode()
        )
    }

    @Test
    fun ranges() {
        assertEquals(0L..9L, MediaServer.rangeOf("bytes=0-", 10))
        assertEquals(2L..4L, MediaServer.rangeOf("bytes=2-4", 10))
        assertEquals(2L..9L, MediaServer.rangeOf("bytes=2-400", 10))
        assertEquals(7L..9L, MediaServer.rangeOf("bytes=-3", 10))
        assertTrue(MediaServer.rangeOf("bytes=10-", 10)!!.isEmpty())
        assertNull(MediaServer.rangeOf("bytes=1-2,4-5", 10))
    }

    @Test
    fun server() {
        val file = File.createTempFile("cast", "").apply { writeText("0123456789") }
        MediaServer().use { server ->
            val base = "http://127.0.0.1:${server.port}"
            val path = server.share("a.mp4", MediaServer.FileContent(file), "video/mp4")
            fun get(path: String, range: String? = null) = (URI(base + path).toURL().openConnection() as HttpURLConnection)
                .apply { if (range != null) setRequestProperty("Range", range) }
            assertEquals("0123456789", get("$path?1").inputStream.reader().readText())
            val part = get(path, "bytes=3-5")
            assertEquals(206, part.responseCode)
            assertEquals("bytes 3-5/10", part.getHeaderField("Content-Range"))
            assertEquals("345", part.inputStream.reader().readText())
            assertEquals(416, get(path, "bytes=20-").responseCode)
            assertEquals(404, get("/a.mp4").responseCode)
            assertEquals(404, get("/otra/a.mp4").responseCode)
        }
        file.delete()
    }

    @Test
    fun whatEachTvPlays() {
        assertTrue(CastPreparer.isBasic("Chromecast"))
        assertFalse(CastPreparer.isBasic("Chromecast Ultra"))
        assertTrue(CastPreparer.plays("video/avc", "audio/mp4a-latm", 1080, 1920, basic = true))
        assertFalse(CastPreparer.plays("video/avc", null, 3840, 2160, basic = true))
        assertFalse(CastPreparer.plays("video/hevc", null, 1920, 1080, basic = true))
        assertTrue(CastPreparer.plays("video/hevc", null, 3840, 2160, basic = false))
        assertFalse(CastPreparer.plays("video/avc", "audio/ac3", 1920, 1080, basic = false))
        assertFalse(CastDevices.hasScreen("199172"))
        assertTrue(CastDevices.hasScreen("465413"))
    }

    @Test
    fun conversions() {
        assumeTrue(runCatching { run("ffmpeg", "-version") }.isSuccess)
        val folder = File.createTempFile("mp4agif", "").apply { delete(); mkdirs() }
        fun path(name: String) = File(folder, name).path
        try {
            run("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=s=301x201:r=50:d=1", path("a.gif"))
            run("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=s=300x200:r=10:d=1", "-f", "apng", path("a.png"))
            run("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "color=s=300x200:d=0.04", "-frames:v", "1", path("one.png"))
            assertTrue(Cast.isAnimatedPng(File(path("a.png")).inputStream()))
            assertFalse(Cast.isAnimatedPng(File(path("one.png")).inputStream()))
            assertFalse(Cast.isAnimatedPng(File(path("a.gif")).inputStream()))
            for (name in listOf("a.gif", "a.png")) {
                run("ffmpeg", *FfmpegArgs.animationForTv(path(name), path("once.mp4")).toTypedArray())
                run("ffmpeg", *FfmpegArgs.repeat(path("once.mp4"), 5, path("all.mp4")).toTypedArray())
                assertEquals(name, 5.0, probe(path("all.mp4"), "format=duration").toDouble(), 0.3)
            }
            run("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=s=1080x2400:r=60:d=1", "-f", "lavfi", "-i", "sine=d=1", "-c:v", "libx265", "-preset", "ultrafast",
                "-x265-params", "log-level=none", "-pix_fmt", "yuv420p10le", "-color_trc", "arib-std-b67", "-color_primaries", "bt2020", "-colorspace", "bt2020nc", path("phone.mp4"))
            run("ffmpeg", *FfmpegArgs.forTv(Input(path("phone.mp4"), true, "arib-std-b67", null, 2400, 1080), path("tv.mp4")).toTypedArray())
            assertEquals("h264,High,486,1080,yuv420p,41,30/1", probe(path("tv.mp4"), "stream=codec_name,profile,width,height,pix_fmt,level,r_frame_rate", "v"))
            assertEquals("aac", probe(path("tv.mp4"), "stream=codec_name", "a"))
            run("ffmpeg", *FfmpegArgs.repackForTv(path("tv.mp4"), path("copy.mp4")).toTypedArray())
            assertEquals("aac", probe(path("copy.mp4"), "stream=codec_name", "a"))
        } finally {
            folder.deleteRecursively()
        }
    }

    private fun probe(path: String, what: String, stream: String = "v") =
        run("ffprobe", "-v", "error", "-select_streams", stream, "-show_entries", what, "-of", "csv=p=0", path).trim()

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "${command.toList()}: $text" }
        return text
    }
}
