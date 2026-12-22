package io.github.mrsantazos.mp4agif

import android.media.MediaMetadataRetriever
import android.provider.MediaStore
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Pruebas en un dispositivo o emulador. La página de la que se extrae el vídeo se elige con
 * ./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.url=https://…
 */
@RunWith(AndroidJUnit4::class)
class ExtractorTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val url = InstrumentationRegistry.getArguments().getString("url")!!

    private fun extract(extractor: Extractor, url: String): Pair<String, JSONObject> {
        val id = extractor.start(url)
        while (true) {
            val state = JSONObject(extractor.state(id))
            if (state.getString("status") != "working") return id to state
            Thread.sleep(500)
        }
    }

    @Test
    fun extractsPlayableVideo() {
        val extractor = Extractor(context)
        val (id, state) = extract(extractor, url)
        assertEquals(state.toString(), "ready", state.getString("status"))
        assertTrue(state.getString("title").isNotBlank())

        val copy = File(context.cacheDir, "prueba.${state.getString("ext")}")
        extractor.open(id)!!.data.use { input -> copy.outputStream().use(input::copyTo) }
        MediaMetadataRetriever().use {
            it.setDataSource(copy.path)
            assertEquals("yes", it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO))
        }
        copy.delete()
        extractor.cancel(id)
        assertEquals("error", JSONObject(extractor.state(id)).getString("status"))
        extractor.close()
    }

    @Test
    fun savesToGallery() {
        val gallery = Gallery(context.contentResolver)
        val name = "prueba-${System.nanoTime()}.gif"
        val bytes = "GIF89a".toByteArray()
        val id = gallery.begin(name, "image/gif")
        assertTrue(gallery.write(id, Base64.encodeToString(bytes, Base64.NO_WRAP)))
        assertTrue(gallery.end(id, true))

        val images = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val columns = arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.SIZE)
        context.contentResolver.query(images, columns, "_display_name=?", arrayOf(name), null)!!.use {
            assertTrue(it.moveToFirst())
            assertEquals("Pictures/MP4 a GIF/", it.getString(0))
            assertEquals(bytes.size, it.getInt(1))
        }
        context.contentResolver.delete(images, "_display_name=?", arrayOf(name))
    }
}
