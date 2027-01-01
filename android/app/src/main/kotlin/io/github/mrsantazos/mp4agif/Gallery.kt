package io.github.mrsantazos.mp4agif

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Build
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
        // los vídeos, junto a los GIF: en dos carpetas del mismo nombre parecía que faltaban. Android 10 no lo permite
        val folder = if (isImage || Build.VERSION.SDK_INT >= 30) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_MOVIES
        val uri = resolver.insert(
            if (isImage) MediaStore.Images.Media.getContentUri(volume) else MediaStore.Video.Media.getContentUri(volume),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, shortName(name))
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
    private val saved = ConcurrentHashMap<String, Uri>()

    /** Copia un archivo en segundo plano. El avance se consulta con [copyState]. */
    fun startCopy(file: File, name: String, onSaved: () -> Unit): String {
        val copy = UUID.randomUUID().toString()
        copies[copy] = state("working", 0.0)
        thread { if (saveVideo(copy, file, name) { copies[copy] = state("working", it) }) onSaved() }
        return copy
    }

    /** Copia un archivo y espera a que termine. Devuelve su identificador para [savedUri], o null si no se ha podido. */
    fun copyNow(file: File, name: String, onProgress: (Double) -> Unit): String? =
        UUID.randomUUID().toString().takeIf { saveVideo(it, file, name, onProgress) }

    private fun saveVideo(copy: String, file: File, name: String, onProgress: (Double) -> Unit): Boolean {
        val total = file.length().coerceAtLeast(1)
        // la galería ordena por la fecha que lleva dentro el vídeo: sin esto, uno antiguo no sale entre los recientes
        runCatching { Mp4Date.set(file, System.currentTimeMillis()) }.onFailure { Log.w("Gallery", "fecha", it) }
        val uri = store(file, name, typeOf(file), "") { onProgress(it.toDouble() / total) }
        if (uri != null) saved[copy] = uri
        copies[copy] = state(if (uri != null) "done" else "error", 1.0)
        return uri != null
    }

    /** Dónde ha quedado una copia terminada. */
    fun savedUri(copy: String): Uri? = saved[copy]

    fun copyState(copy: String): String = copies[copy] ?: state("error", 0.0)

    private fun state(status: String, progress: Double) =
        JSONObject().put("status", status).put("progress", progress).toString()

    fun save(file: File, name: String, type: String, album: String = "", onProgress: (Long) -> Unit = {}): Boolean =
        store(file, name, type, album, onProgress) != null

    private fun store(file: File, name: String, type: String, album: String, onProgress: (Long) -> Unit): Uri? {
        val id = begin(name, type, album)
        val item = items[id] ?: return null
        val copied = runCatching { file.inputStream().use { copy(it, item.out, onProgress) } }
            .onFailure { Log.e("Gallery", "save", it) }
        if (!end(id, copied.isSuccess)) return null
        // no basta con que Android acepte el archivo: tiene que estar ahí, y entero
        val size = runCatching { resolver.openFileDescriptor(item.uri, "r")!!.use { it.statSize } }
            .onFailure { Log.e("Gallery", "comprobación", it) }.getOrDefault(-1)
        if (size == file.length()) return item.uri
        Log.e("Gallery", "se han guardado $size bytes de ${file.length()}")
        runCatching { resolver.delete(item.uri, null, null) }
        return null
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

    companion object {
        private const val MAX_NAME_BYTES = 180

        /** Android no admite nombres de más de 255 bytes, y un emoji ocupa cuatro. Conserva la extensión. */
        fun shortName(name: String): String {
            val extension = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
            val base = StringBuilder()
            var bytes = 0
            for (point in name.removeSuffix(extension).codePoints()) {
                val text = String(Character.toChars(point))
                bytes += text.toByteArray().size
                if (bytes > MAX_NAME_BYTES) break
                base.append(text)
            }
            return "$base$extension"
        }
    }
}
