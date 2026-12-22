package io.github.mrsantazos.mp4agif

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** Guarda archivos en la galería: los de la app se copian enteros; los que crea la página llegan por trozos. */
class Gallery(private val resolver: ContentResolver) {
    private class Item(val uri: Uri, val out: OutputStream)

    private val items = ConcurrentHashMap<String, Item>()

    /** album: una carpeta dentro de la de la app. Devuelve un identificador, o una cadena vacía si no se puede guardar. */
    fun begin(name: String, type: String, album: String = ""): String = try {
        val isImage = type.startsWith("image/")
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val folder = if (isImage) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_MOVIES
        val uri = resolver.insert(
            if (isImage) MediaStore.Images.Media.getContentUri(volume) else MediaStore.Video.Media.getContentUri(volume),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, type)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/MP4 a GIF/$album")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            })!!
        val id = UUID.randomUUID().toString()
        items[id] = Item(uri, resolver.openOutputStream(uri)!!)
        id
    } catch (e: Exception) {
        Log.e("Gallery", "begin", e)
        ""
    }

    fun write(id: String, base64: String): Boolean = try {
        items.getValue(id).out.write(Base64.decode(base64, Base64.DEFAULT))
        true
    } catch (e: Exception) {
        Log.e("Gallery", "write", e)
        false
    }

    private val copies = ConcurrentHashMap<String, String>()

    /** Copia un archivo en segundo plano. El avance se consulta con [copyState]. */
    fun startCopy(file: File, name: String, onSaved: () -> Unit): String {
        val copy = UUID.randomUUID().toString()
        copies[copy] = state("working", 0.0)
        thread {
            val total = file.length().coerceAtLeast(1)
            val ok = save(file, name, typeOf(file)) { copies[copy] = state("working", it.toDouble() / total) }
            copies[copy] = state(if (ok) "done" else "error", 1.0)
            if (ok) onSaved()
        }
        return copy
    }

    fun copyState(copy: String): String = copies[copy] ?: state("error", 0.0)

    private fun state(status: String, progress: Double) =
        JSONObject().put("status", status).put("progress", progress).toString()

    fun save(file: File, name: String, type: String, album: String = "", onProgress: (Long) -> Unit = {}): Boolean {
        val id = begin(name, type, album)
        val item = items[id] ?: return false
        val copied = runCatching { file.inputStream().use { copy(it, item.out, onProgress) } }
            .onFailure { Log.e("Gallery", "save", it) }
        return end(id, copied.isSuccess)
    }

    /** Publica el archivo, o lo borra si algo ha fallado. */
    fun end(id: String, ok: Boolean): Boolean {
        val item = items.remove(id) ?: return false
        try {
            item.out.close()
            if (ok) {
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                return resolver.update(item.uri, done, null, null) > 0
            }
        } catch (e: Exception) {
            Log.e("Gallery", "end", e)
        }
        resolver.delete(item.uri, null, null)
        return false
    }
}
