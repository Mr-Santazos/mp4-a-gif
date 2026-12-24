package io.github.mrsantazos.mp4agif

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/** Un GIF de la pestaña «Fusión», copiado en la app: ffmpeg no puede abrir los archivos de otras apps. */
class Gif(val id: String, val name: String, val file: File, val info: GifInfo)

/** Los GIF elegidos en «Fusión». El orden lo lleva la página. */
class Gifs(private val context: Context) {
    private val folder = File(context.cacheDir, "gifs")
    private val worker = Executors.newSingleThreadExecutor()
    private val items = LinkedHashMap<String, Gif>()
    private var created = 0
    private var adding = 0
    private var failed = 0
    private var full = false

    init {
        worker.execute {
            folder.deleteRecursively()
            folder.mkdirs()
        }
    }

    @Synchronized fun add(uris: List<Uri>) {
        if (adding == 0) {
            failed = 0
            full = false
        }
        adding += uris.size
        for (uri in uris) {
            val id = "${++created}"
            worker.execute {
                val gif = runCatching { open(id, uri) }.onFailure {
                    Log.e("Gifs", "añadir", it)
                    File(folder, id).delete()
                }.getOrNull()
                synchronized(this) {
                    if (gif != null) items[id] = gif else failed++
                    if (gif == null && folder.usableSpace < MIN_SPACE) full = true
                    adding--
                }
            }
        }
    }

    private fun open(id: String, uri: Uri): Gif {
        val file = File(folder, id)
        (context.contentResolver.openInputStream(uri) ?: throw IOException("no se puede leer")).use { input ->
            file.outputStream().use { copy(input, it) {} }
        }
        val info = file.inputStream().buffered().use(GifInfo::read)
        if (info.width == 0 || info.height == 0) throw IOException("sin tamaño")
        // la página enseña solo el primer fotograma: con muchos GIF grandes en marcha se quedaría sin memoria
        runCatching {
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, size, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val scale = (THUMB.toDouble() / minOf(size.size.width, size.size.height)).coerceAtMost(1.0)
                decoder.setTargetSize(maxOf(1, (size.size.width * scale).toInt()), maxOf(1, (size.size.height * scale).toInt()))
            }
            File(folder, "$id.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }.onFailure { Log.w("Gifs", "miniatura", it) }
        return Gif(id, nameOf(context.contentResolver, uri), file, info)
    }

    /** adding: cuántos quedan por copiar. failed: cuántos no se han podido abrir de la última vez. */
    @Synchronized fun state(): String = JSONObject().put("adding", adding).put("failed", failed).put("full", full).put(
        "items", JSONArray(items.values.map {
            JSONObject().put("id", it.id).put("name", it.name).put("width", it.info.width).put("height", it.info.height)
                .put("frames", it.info.frames).put("centis", it.info.centis)
        })
    ).toString()

    @Synchronized fun get(ids: List<String>): List<Gif> = ids.mapNotNull(items::get)

    fun thumb(id: String): File? = synchronized(this) { items[id] }?.let { File(folder, "${it.id}.png") }?.takeIf(File::exists)

    @Synchronized fun remove(id: String) {
        val gif = items.remove(id) ?: return
        worker.execute {
            gif.file.delete()
            File(folder, "$id.png").delete()
        }
    }

    fun close() {
        worker.execute { folder.deleteRecursively() }
        worker.shutdown()
    }

    private companion object {
        const val THUMB = 160
        const val MIN_SPACE = 50L shl 20
    }
}
