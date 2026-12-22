package io.github.mrsantazos.mp4agif

import android.media.MediaMetadataRetriever
import android.net.Uri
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

    private fun wait(extractor: Extractor, id: String): JSONObject {
        while (true) {
            val state = JSONObject(extractor.state(id))
            if (state.getString("status") != "working") return state
            Thread.sleep(500)
        }
    }

    private fun exists(collection: Uri, name: String) =
        context.contentResolver.query(collection, null, "_display_name=?", arrayOf(name), null)!!.use { it.count == 1 }

    @Test
    fun extractsPlayableVideo() {
        val extractor = Extractor(context)
        val id = extractor.start(url)
        val found = wait(extractor, id)
        assertEquals(found.toString(), "choose", found.getString("status"))
        // el último de la página, a su menor resolución
        val item = found.getJSONArray("videos").length() - 1
        val heights = found.getJSONArray("videos").getJSONObject(item).getJSONArray("heights")
        val height = if (heights.length() > 0) heights.getInt(heights.length() - 1) else 0
        extractor.pick(id, item, height)
        val state = wait(extractor, id)
        assertEquals(state.toString(), "ready", state.getString("status"))
        assertTrue(state.getString("title").isNotBlank())

        val copy = File(context.cacheDir, "prueba.${state.getString("ext")}")
        extractor.open(id)!!.data.use { input -> copy.outputStream().use(input::copyTo) }
        MediaMetadataRetriever().use {
            it.setDataSource(copy.path)
            assertEquals("yes", it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO))
            if (height > 0) {
                assertEquals("$height", it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT))
            }
        }

        val videos = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val name = "prueba-${System.nanoTime()}.${copy.extension}"
        val original = extractor.file(id)!!
        assertTrue(Gallery(context.contentResolver).save(original, name, Extractor.typeOf(original)))
        assertTrue(exists(videos, name))
        context.contentResolver.delete(videos, "_display_name=?", arrayOf(name))
        copy.delete()
        extractor.cancel(id)
        assertEquals("error", JSONObject(extractor.state(id)).getString("status"))
        extractor.close()
    }

    @Test
    fun comparesVersions() {
        assertTrue(Updater.isNewer("1.10", "1.9"))
        assertTrue(Updater.isNewer("2.0", "1.9.3"))
        assertTrue(!Updater.isNewer("1.1", "1.1"))
        assertTrue(!Updater.isNewer("1.1", "1.1.1"))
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
