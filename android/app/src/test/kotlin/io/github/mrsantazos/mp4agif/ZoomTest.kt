package io.github.mrsantazos.mp4agif

import io.github.mrsantazos.mp4agif.Zoom.Area
import org.junit.Assert.assertEquals
import org.junit.Test

class ZoomTest {
    @Test
    fun area() {
        assertEquals(Area(0, 0, 4000, 3000), Zoom.NONE.area(4000, 3000))
        assertEquals(Area(480, 270, 960, 540), Zoom.of(2.0, 0.5, 0.5).area(1920, 1080))
        assertEquals(Area(0, 540, 960, 540), Zoom.of(2.0, 0.0, 1.0).area(1920, 1080)) // sin salirse
        // una foto vertical: primero se comen las bandas negras
        assertEquals(Area(0, 500, 1000, 1000), Zoom.of(2.0, 0.5, 0.5).area(1000, 2000))
        assertEquals(Zoom.NONE, Zoom.of(1.0, 0.1, 0.9))
    }

    /** El filtro de ffmpeg tiene que dar lo mismo. */
    @Test
    fun filter() {
        if (runCatching { ProcessBuilder("ffmpeg", "-version").start().waitFor() }.getOrNull() != 0) return
        for ((w, h) in listOf(1920 to 1080, 1000 to 2000, 640 to 480)) for (zoom in listOf(Zoom.of(2.0, 0.5, 0.5), Zoom.of(4.0, 0.1, 0.95), Zoom.of(1.25, 1.0, 0.0))) {
            val process = ProcessBuilder("ffmpeg", "-hide_banner", "-loglevel", "debug", "-f", "lavfi", "-i", "color=s=${w}x$h,format=yuv444p", "-vf", zoom.filter(), "-frames:v", "1", "-f", "null", "-")
                .redirectErrorStream(true).start()
            val text = process.inputStream.bufferedReader().readText()
            val found = Regex("w:$w h:$h sar:\\S+ -> w:(\\d+) h:(\\d+)").find(text)!!.groupValues.drop(1).map(String::toInt)
            val area = zoom.area(w, h)
            assertEquals("$w $h $zoom", area.width.toDouble(), found[0].toDouble(), 1.0)
            assertEquals("$w $h $zoom", area.height.toDouble(), found[1].toDouble(), 1.0)
        }
    }
}
