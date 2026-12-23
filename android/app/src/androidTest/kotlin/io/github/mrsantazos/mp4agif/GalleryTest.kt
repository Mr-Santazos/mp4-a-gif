package io.github.mrsantazos.mp4agif

import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Guarda varios archivos seguidos, como al trabajar con un vídeo detrás de otro. */
@RunWith(AndroidJUnit4::class)
class GalleryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val gallery = Gallery(context.contentResolver)

    private class Row(val name: String, val folder: String, val taken: Long, val size: Long)

    private fun row(uri: Uri) = context.contentResolver.query(
        uri, arrayOf("_display_name", "relative_path", "datetaken", "_size", MediaStore.MediaColumns.IS_PENDING), null, null, null
    )!!.use {
        assertTrue(it.moveToFirst())
        assertEquals(0, it.getInt(4))
        Row(it.getString(0), it.getString(1), it.getLong(2), it.getLong(3))
    }

    private fun save(file: File, name: String): Uri {
        val copy = gallery.startCopy(file, name) {}
        while (JSONObject(gallery.copyState(copy)).getString("status") == "working") Thread.sleep(100)
        assertEquals(name, "done", JSONObject(gallery.copyState(copy)).getString("status"))
        return gallery.savedUri(copy)!!
    }

    private fun create(name: String, vararg options: String): File {
        Tools.prepare(context)
        val file = File(context.cacheDir, name)
        val args = listOf("-y", "-v", "error", "-f", "lavfi", "-i", "testsrc=s=320x240:r=10:d=1") + options + file.path
        val process = Tools.process(context, "ffmpeg", args).redirectErrorStream(true).start()
        val message = process.inputStream.bufferedReader().readText()
        assertEquals(message, 0, process.waitFor())
        return file
    }

    @Test
    fun savesOneVideoAfterAnother() {
        val start = System.currentTimeMillis() - 1000
        // publicado hace años, como muchos de los que se extraen de una web
        val video = create("viejo.mp4", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-metadata", "creation_time=2019-05-04T10:00:00Z")
        val gif = create("animado.gif")
        val title = "prueba-${System.nanoTime()}"
        val saved = mutableListOf<Uri>()
        try {
            saved += save(video, "$title.mp4")
            saved += save(gif, "$title.gif")
            saved += save(video, "$title.mp4")
            saved += save(video, title + "😀".repeat(80) + ".mp4")
            val rows = saved.map(::row)
            assertEquals(listOf("$title.mp4", "$title.gif", "$title (1).mp4"), rows.take(3).map { it.name })
            assertTrue(rows[3].name, rows[3].name.startsWith("$title😀") && rows[3].name.endsWith("😀.mp4"))
            assertEquals(listOf(video, gif, video, video).map { it.length() }, rows.map { it.size })
            if (Build.VERSION.SDK_INT >= 30) assertEquals(setOf("Pictures/MP4 a GIF/"), rows.map { it.folder }.toSet())
            for (i in listOf(0, 2, 3)) assertTrue("${rows[i].taken}", rows[i].taken >= start)
        } finally {
            saved.forEach { context.contentResolver.delete(it, null, null) }
            video.delete()
            gif.delete()
        }
    }
}
