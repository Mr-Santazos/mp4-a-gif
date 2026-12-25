package io.github.mrsantazos.mp4agif

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.SystemClock
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.io.File
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Lo de la tele que depende de Android. Para lo demás no hace falta un dispositivo: ver CastPlayerTest. */
@RunWith(AndroidJUnit4::class)
class CastDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val folder = File(context.cacheDir, "cast-test").apply { deleteRecursively(); mkdirs() }

    private fun ffmpeg(vararg args: String): File {
        Tools.prepare(context)
        val process = Tools.process(context, "ffmpeg", listOf("-v", "error", "-y") + args).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        assertEquals(text, 0, process.waitFor())
        return File(args.last())
    }

    /** Prepara algo y se lo descarga como haría la tele. Devuelve su tipo y el archivo. */
    private fun prepared(kind: String, type: String, source: String, model: String = "Chromecast", convert: Boolean = false, zoom: Zoom = Zoom.NONE, speed: Double = 1.0): Pair<String, File> {
        val preparer = CastPreparer(context, File(folder, "out"))
        try {
            val result = CompletableFuture<Result<CastReady>>()
            preparer.prepare(CastItem("item", kind, "prueba", type, source), CastDevice("", "", model, "", 0), 2, true, convert, Look(zoom, speed), result::complete)
            val ready = result.get(300, TimeUnit.SECONDS).getOrThrow()
            val file = File(folder, "received")
            // a mano: las conexiones de Android no dejan leer sin cifrar, y la app solo sirve
            Socket("127.0.0.1", preparer.port).use { socket ->
                socket.getOutputStream().write("GET ${ready.path} HTTP/1.1\r\nRange: bytes=0-\r\n\r\n".toByteArray())
                val input = DataInputStream(socket.getInputStream().buffered())
                @Suppress("DEPRECATION")
                val head = generateSequence { input.readLine()?.ifEmpty { null } }.toList()
                assertTrue("$head", head.first().startsWith("HTTP/1.1 206") && "Content-Type: ${ready.type}" in head)
                file.outputStream().use(input::copyTo)
            }
            return ready.type to file
        } finally {
            preparer.close()
        }
    }

    @Test
    fun photoFromTheGallery() {
        val picture = Bitmap.createBitmap(4000, 3000, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val original = File(folder, "a.jpg").apply { outputStream().use { picture.compress(Bitmap.CompressFormat.JPEG, 90, it) } }
        val name = "prueba-${System.currentTimeMillis()}.jpg"
        assertTrue(Gallery(context.contentResolver).save(original, name, "image/jpeg"))
        val images = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val uri = context.contentResolver.query(images, arrayOf(MediaStore.MediaColumns._ID), "${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(name), null)!!
            .use { assertTrue(it.moveToFirst()); android.content.ContentUris.withAppendedId(images, it.getLong(0)) }
        try {
            val (type, file) = prepared(CastItem.IMAGE, "image/jpeg", uri.toString())
            assertEquals("image/jpeg", type)
            val bitmap = BitmapFactory.decodeFile(file.path)
            assertEquals(1440 to 1080, bitmap.width to bitmap.height)
            // al doble se ve todo el ancho que cabe en la pantalla, con el detalle de la original
            val near = BitmapFactory.decodeFile(prepared(CastItem.IMAGE, "image/jpeg", uri.toString(), zoom = Zoom.of(2.0, 0.5, 0.5)).second.path)
            assertEquals(1920.0, near.width.toDouble(), 2.0)
            assertEquals(1080.0, near.height.toDouble(), 2.0)
        } finally {
            context.contentResolver.delete(uri, null, null)
        }
    }

    @Test
    fun animations() {
        val gif = ffmpeg("-f", "lavfi", "-i", "testsrc2=s=320x240:r=10:d=1", File(folder, "a.gif").path)
        val (type, file) = prepared(CastItem.ANIMATION, "image/gif", gif.path)
        assertEquals("video/mp4", type)
        assertTrue(file.length() > 0)
        val still = ffmpeg("-f", "lavfi", "-i", "color=s=320x240", "-frames:v", "1", File(folder, "b.gif").path)
        assertEquals("image/jpeg", prepared(CastItem.ANIMATION, "image/gif", still.path).first)
        assertEquals("video/mp4", prepared(CastItem.ANIMATION, "image/gif", gif.path, zoom = Zoom.of(3.0, 0.5, 0.5)).first)
    }

    @Test
    fun videos() {
        val video = ffmpeg("-f", "lavfi", "-i", "testsrc2=s=320x240:r=30:d=1", "-f", "lavfi", "-i", "sine=d=1", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", File(folder, "a.mp4").path)
        // si la tele puede con él, va tal cual
        assertEquals(video.length(), prepared(CastItem.VIDEO, "video/mp4", video.path).second.length())
        val (type, file) = prepared(CastItem.VIDEO, "video/mp4", video.path, convert = true)
        assertEquals("video/mp4", type)
        assertTrue(file.length() > 0 && file.length() != video.length())
        assertEquals("video/mp4", prepared(CastItem.VIDEO, "video/mp4", video.path, zoom = Zoom.of(2.0, 0.2, 0.8)).first)
        // uno de la galería, que ffmpeg lee del servidor de la app
        val name = "prueba-${System.currentTimeMillis()}.mp4"
        assertTrue(Gallery(context.contentResolver).save(video, name, "video/mp4"))
        val all = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val uri = context.contentResolver.query(all, arrayOf(MediaStore.MediaColumns._ID), "${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(name), null)!!
            .use { assertTrue(it.moveToFirst()); android.content.ContentUris.withAppendedId(all, it.getLong(0)) }
        try {
            val near = prepared(CastItem.VIDEO, "video/mp4", uri.toString(), zoom = Zoom.of(2.0, 0.2, 0.8)).second
            android.media.MediaMetadataRetriever().use {
                it.setDataSource(near.path)
                assertEquals(213.0, it.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)!!.toDouble(), 3.0)
            }
            // la velocidad, cambiando solo los tiempos, o codificando si pasa de 60 fps o hay zoom
            for ((speed, zoom) in listOf(0.5 to Zoom.NONE, 2.0 to Zoom.NONE, 4.0 to Zoom.NONE, 0.5 to Zoom.of(2.0, 0.5, 0.5))) {
                val changed = prepared(CastItem.VIDEO, "video/mp4", uri.toString(), zoom = zoom, speed = speed).second
                android.media.MediaMetadataRetriever().use {
                    it.setDataSource(changed.path)
                    assertEquals("$speed", 1000 / speed, it.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toDouble(), 150.0)
                }
            }
        } finally {
            context.contentResolver.delete(uri, null, null)
        }
        val other = ffmpeg("-i", video.path, "-c", "copy", File(folder, "a.mkv").path)
        assertEquals("video/mp4", prepared(CastItem.VIDEO, "video/x-matroska", other.path).first)
    }

    @Test
    fun findsTvs() {
        val nsd = context.getSystemService(NsdManager::class.java)
        val listener = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) = Unit
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
        }
        nsd.registerService(NsdServiceInfo().apply {
            serviceName = "Chromecast-prueba"
            serviceType = "_googlecast._tcp"
            port = 8009
            setAttribute("fn", "Salón")
            setAttribute("md", "Chromecast")
            setAttribute("id", "abc")
            setAttribute("ca", "5")
        }, NsdManager.PROTOCOL_DNS_SD, listener)
        val devices = CastDevices(context) {}
        try {
            devices.start()
            val limit = SystemClock.elapsedRealtime() + 60_000
            while (devices.list().none { it.id == "abc" }) {
                assertTrue("no se encuentra", SystemClock.elapsedRealtime() < limit)
                Thread.sleep(200)
            }
            val found = devices.list().first { it.id == "abc" }
            assertEquals("Salón" to 8009, found.name to found.port)
        } finally {
            devices.stop()
            nsd.unregisterService(listener)
        }
    }
}
