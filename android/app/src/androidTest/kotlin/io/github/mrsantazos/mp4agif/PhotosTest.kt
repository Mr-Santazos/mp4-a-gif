package io.github.mrsantazos.mp4agif

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class PhotosTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun state() = JSONObject(Photos.state(JSONObject()))

    private fun waitFor(what: String, done: () -> Boolean) {
        val limit = SystemClock.elapsedRealtime() + 120_000
        while (!done()) {
            assertTrue(what, SystemClock.elapsedRealtime() < limit)
            Thread.sleep(200)
        }
    }

    /** Mide, reduce y guarda una foto en la carpeta de su web. La otra no se puede descargar. */
    @Test
    fun savesPhotosInAFolderPerSite() {
        Photos.init(context)
        Photos.clear()
        val site = "prueba-${System.currentTimeMillis()}.com"
        val picture = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val bytes = ByteArrayOutputStream().also { picture.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        val url = "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
        Photos.list.add(listOf(url), emptyList(), null, 0, 0, "https://www.$site/album")
        Photos.list.add(listOf("https://localhost:1/no.jpg"), emptyList(), null, 500, 500, "https://$site/")

        Photos.measure()
        waitFor("medir") { state().getInt("measuring") == 0 }
        val photos = JSONArray(Photos.describe())
        assertEquals(1200, photos.getJSONObject(0).getInt("w"))

        val id = photos.getJSONObject(0).getInt("id")
        val thumb = BitmapFactory.decodeStream(Photos.thumb("$id")!!.data)
        assertTrue("miniatura de ${thumb.width}", thumb.width in 320..700)

        Photos.download(listOf(id, photos.getJSONObject(1).getInt("id")), "Mis fotos/$site")
        waitFor("descargar") { !state().getJSONObject("download").getBoolean("running") }
        assertEquals(1, state().getJSONObject("download").getInt("failed"))

        val table = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val columns = arrayOf(MediaStore.Images.Media.RELATIVE_PATH, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.SIZE)
        context.contentResolver.query(table, columns, "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?", arrayOf("%$site%"), null)!!.use {
            assertEquals(1, it.count)
            it.moveToFirst()
            assertEquals("Pictures/MP4 a GIF/Mis fotos $site/", it.getString(0))
            assertEquals("foto.jpg", it.getString(1))
            assertEquals(bytes.size, it.getInt(2))
        }
        context.contentResolver.delete(table, "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?", arrayOf("%$site%"))
    }
}
