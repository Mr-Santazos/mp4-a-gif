package io.github.mrsantazos.mp4agif

import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Convierte con el ffmpeg de la app un vídeo creado con ese mismo ffmpeg. */
@RunWith(AndroidJUnit4::class)
class ConverterTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun convertsPickedFile() {
        val source = File(context.cacheDir, "origen.mp4")
        Tools.prepare(context)
        val create = Tools.process(
            context, "ffmpeg", listOf(
                "-y", "-v", "error", "-f", "lavfi", "-i", "testsrc=s=320x240:r=10:d=2", "-f", "lavfi", "-i", "sine=d=2",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", source.path
            )
        ).redirectErrorStream(true).start()
        val message = create.inputStream.bufferedReader().readText()
        assertEquals(message, 0, create.waitFor())

        val converter = Converter(context) { null }
        val picked = JSONArray(converter.register(listOf(Uri.fromFile(source)))).getJSONObject(0)
        for (format in listOf("mp4", "gif", "png")) {
            val id = converter.start(spec(format, picked.getString("id")))
            val state = wait(converter, id)
            assertEquals(state.toString(), "ready", state.getString("status"))
            val file = converter.file(id)!!
            assertEquals(state.getLong("size"), file.length())
            assertTrue(file.length() > 100)
            if (format == "mp4") MediaMetadataRetriever().use {
                it.setDataSource(file.path)
                assertEquals("120", it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH))
                assertEquals("yes", it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))
            }
            if (format != "mp4") {
                converter.startPreview(id)
                while (converter.previewState(id) == "working") Thread.sleep(500)
                assertTrue(converter.previewFile(id)!!.length() > 100)
            }
            converter.cancel(id)
            assertNull(converter.file(id))
        }
        converter.close()
        source.delete()
    }

    private fun wait(converter: Converter, id: String): JSONObject {
        while (true) {
            val state = JSONObject(converter.state(id))
            Log.i("ConverterTest", state.toString())
            if (state.getString("status") != "working") return state
            Thread.sleep(500)
        }
    }

    private fun spec(format: String, source: String) = JSONObject()
        .put("format", format).put("width", 160).put("height", 120).put("rotation", 90)
        .put("fps", 20).put("speed", 1).put("frames", 40).put("loop", true).put("colors", 256).put("dither", true)
        .put("quality", "max").put("audio", true)
        .put("clips", JSONArray().put(
            JSONObject().put("source", source).put("start", 0).put("end", 2)
                .put("x", 0.25).put("y", 0.25).put("w", 0.5).put("h", 0.5).put("width", 160).put("height", 120)
        )).toString()
}
