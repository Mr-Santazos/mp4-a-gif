package io.github.mrsantazos.mp4agif

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import java.io.File
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Guarda archivos en la galería. Llegan por trozos porque el WebView no puede pasar un archivo entero. */
class Gallery(private val resolver: ContentResolver) {
    private class Item(val uri: Uri, val out: OutputStream)

    private val items = ConcurrentHashMap<String, Item>()

    /** Devuelve un identificador, o una cadena vacía si no se puede guardar. */
    fun begin(name: String, type: String): String = try {
        val isImage = type.startsWith("image/")
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val folder = if (isImage) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_MOVIES
        val uri = resolver.insert(
            if (isImage) MediaStore.Images.Media.getContentUri(volume) else MediaStore.Video.Media.getContentUri(volume),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, type)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/MP4 a GIF")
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

    /** Copia un archivo entero, sin pasar por la página. */
    fun save(file: File, name: String, type: String): Boolean {
        val id = begin(name, type)
        val item = items[id] ?: return false
        val copied = runCatching { file.inputStream().use { it.copyTo(item.out) } }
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
