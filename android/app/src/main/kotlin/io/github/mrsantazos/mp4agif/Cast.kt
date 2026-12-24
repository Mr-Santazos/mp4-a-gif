package io.github.mrsantazos.mp4agif

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.ThumbnailUtils
import android.net.Uri
import android.net.wifi.WifiManager
import android.provider.OpenableColumns
import android.system.Os
import android.util.Log
import android.util.Size
import android.webkit.WebResourceResponse
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/** La lista para la tele y su reproducción. Como [Photos], sigue aunque se cierre la pantalla. */
object Cast {
    private const val TAG = "Cast"
    private const val MAX_ITEMS = 300 // Android limita a cuántos archivos se conserva el permiso
    private const val THUMB = 160

    lateinit var player: CastPlayer
        private set
    private lateinit var context: Context
    private lateinit var preparer: CastPreparer
    private lateinit var devices: CastDevices
    private val dlna = DlnaSearch()
    private var multicast: WifiManager.MulticastLock? = null
    /** Los archivos que ha traído la app; los del móvil se leen de donde están. */
    private lateinit var folder: File
    private lateinit var thumbs: File
    private val saver = Executors.newSingleThreadExecutor()
    private val downloads = Executors.newFixedThreadPool(3)
    private val thumbers = Semaphore(3)
    @Volatile private var lastDevice: CastDevice? = null

    @Synchronized fun init(context: Context) {
        if (::context.isInitialized) return
        this.context = context.applicationContext
        folder = File(context.filesDir, "cast").apply { mkdirs() }
        val converted = File(context.cacheDir, "cast").apply { deleteRecursively(); mkdirs() }
        thumbs = File(context.cacheDir, "cast-thumbs").apply { mkdirs() }
        preparer = CastPreparer(this.context, converted)
        devices = CastDevices(this.context) {}
        player = CastPlayer(object : CastPlayer.Source {
            override fun prepare(
                item: CastItem, device: CastDevice, seconds: Int, urgent: Boolean, convert: Boolean, done: (Result<CastReady>) -> Unit
            ) = preparer.prepare(item, device, seconds, urgent, convert, done)
            override fun cancel() = preparer.close()
            override val port get() = preparer.port
            override fun changed() = CastService.update()
        })
        load()
    }

    // ---- la lista ----

    fun addPicked(uris: List<Uri>) = saver.execute {
        val new = uris.mapNotNull { uri ->
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: SecurityException) {
                Log.w(TAG, "permiso", e) // servirá hasta que se cierre la app
            }
            val type = context.contentResolver.getType(uri).orEmpty()
            val kind = runCatching { kindOf(type) { context.contentResolver.openInputStream(uri)!! } }.getOrNull() ?: return@mapNotNull null
            CastItem(newId(), kind, nameOf(uri), type, uri.toString())
        }
        add(new)
    }

    /** Un archivo de la app. Se conserva aunque la app borre el suyo. */
    fun addFile(file: File, name: String): Boolean {
        val id = newId()
        val copy = File(folder, id)
        try {
            // un enlace al mismo archivo no ocupa más espacio
            runCatching { Os.link(file.path, copy.path) }.onFailure { file.copyTo(copy, overwrite = true) }
        } catch (e: IOException) {
            Log.e(TAG, "añadir", e)
            copy.delete()
            return false
        }
        val type = typeOf(file)
        val kind = kindOf(type) { copy.inputStream() } ?: return false
        return add(listOf(CastItem(id, kind, name, type, copy.path))) > 0
    }

    /** Cosas que hay que descargar: su nombre, y cómo bajarla a un archivo, que devuelve su tipo o null. Devuelve cuántas caben. */
    fun addDownloads(new: List<Pair<String, (File) -> String?>>): Int {
        val room = (MAX_ITEMS - player.list().size).coerceAtLeast(0)
        // el tipo no se sabe hasta tener el archivo
        val items = new.take(room).map { (name, fetch) ->
            val id = newId()
            CastItem(id, CastItem.IMAGE, name, "", File(folder, id).path).apply { pending = true } to fetch
        }
        player.add(items.map { it.first })
        for ((item, fetch) in items) downloads.execute {
            val file = File(item.source)
            val type = if (player.list().any { it === item }) runCatching { fetch(file) }.getOrNull() else null
            val kind = type?.let { runCatching { kindOf(it) { file.inputStream() } }.getOrNull() }
            val done = if (kind != null) CastItem(item.id, kind, item.title, type, item.source) else item.apply { error = "No se ha podido descargar." }
            if (!player.replace(item, done)) file.delete()
            save()
        }
        return items.size
    }

    private fun add(new: List<CastItem>): Int {
        val room = (MAX_ITEMS - player.list().size).coerceAtLeast(0)
        new.drop(room).forEach(::discard)
        player.add(new.take(room))
        save()
        return minOf(new.size, room)
    }

    fun remove(id: String) {
        val item = player.list().firstOrNull { it.id == id } ?: return
        player.remove(id)
        discard(item)
        save()
    }

    fun clear() {
        val all = player.list()
        player.clear()
        all.forEach(::discard)
        save()
    }

    private fun discard(item: CastItem) {
        preparer.forget(item.id)
        File(thumbs, item.id).delete()
        if (!item.source.startsWith("content:")) {
            File(item.source).delete()
        } else if (player.list().none { it.source == item.source }) {
            runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(item.source), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }

    private fun newId() = UUID.randomUUID().toString()

    private fun nameOf(uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()?.substringBeforeLast('.')?.ifBlank { null } ?: "Sin nombre"

    private fun kindOf(type: String, open: () -> InputStream) = when {
        type.startsWith("video/") -> CastItem.VIDEO
        type == "image/gif" -> CastItem.ANIMATION
        type == "image/png" || type == "image/apng" -> if (open().use(::isAnimatedPng)) CastItem.ANIMATION else CastItem.IMAGE
        type.startsWith("image/") -> CastItem.IMAGE
        else -> null
    }

    /** Un PNG animado lo dice antes de los datos de la imagen. */
    fun isAnimatedPng(input: InputStream): Boolean {
        val data = DataInputStream(input.buffered())
        try {
            if (data.readLong() != -0x76afb1b8f2f5e5f6L) return false
            while (true) {
                val size = data.readInt()
                when (data.readInt()) {
                    0x6163544c -> return true // acTL
                    0x49444154, 0x49454e44 -> return false // IDAT, IEND
                }
                var left = size + 4L
                while (left > 0) left -= data.skip(left).also { if (it <= 0) return false }
            }
        } catch (_: IOException) {
            return false
        }
    }

    // ---- la reproducción ----

    @Synchronized fun search(on: Boolean) {
        if (on) {
            devices.start()
            dlna.start()
            // sin esto, algunos móviles no dejan pasar las respuestas de la red
            if (multicast == null) multicast = context.getSystemService(WifiManager::class.java).createMulticastLock("mp4agif:buscar").apply { acquire() }
        } else {
            devices.stop()
            dlna.stop()
            multicast?.release()
            multicast = null
        }
    }

    /** Las teles encontradas. Si una tiene Google Cast y DLNA, solo sale una vez: con Google Cast. */
    private fun found(): List<CastDevice> {
        val cast = devices.list()
        val hosts = cast.map { it.host }.toSet()
        return cast + dlna.list().filter { it.host !in hosts }.sortedBy { it.name.lowercase() }
    }

    /** device e item: vacíos para usar la última tele y empezar por el principio. */
    fun play(device: String, item: String): Boolean {
        val on = found().firstOrNull { it.id == device } ?: lastDevice?.takeIf { it.id == device || device.isEmpty() } ?: return false
        lastDevice = on
        player.play(on, item.ifEmpty { null })
        // después: si arrancara antes, vería que no hay nada en la tele y se pararía
        CastService.start(context)
        save()
        return true
    }

    fun control(action: String) = when (action) {
        "pause" -> player.pause()
        "resume" -> player.resume()
        "next" -> player.next()
        "previous" -> player.previous()
        "stop" -> player.stop()
        else -> Unit
    }

    fun options(seconds: Int, repeat: Boolean) {
        player.seconds = seconds
        player.repeat = repeat
        save()
    }

    fun state(): String {
        val s = player.state()
        fun device(d: CastDevice) = JSONObject().put("id", d.id).put("name", d.name).put("model", d.model).put("dlna", d.dlna != null)
        val found = found()
        return JSONObject().put("phase", s.phase.name.lowercase()).put("revision", s.revision)
            .put("item", s.item?.id ?: JSONObject.NULL).put("index", s.index).put("total", s.total)
            .put("time", s.time).put("duration", s.duration ?: JSONObject.NULL).put("volume", s.volume ?: JSONObject.NULL)
            .put("message", s.message ?: JSONObject.NULL)
            .put("device", s.device?.takeIf { s.phase != CastPlayer.Phase.OFF }?.let(::device) ?: JSONObject.NULL)
            .put("last", lastDevice?.let(::device) ?: JSONObject.NULL)
            .put("devices", JSONArray(found.map(::device)))
            .put("seconds", player.seconds).put("repeat", player.repeat)
            .put("preparing", preparer.progress?.let { JSONObject().put("id", it.first).put("progress", it.second) } ?: JSONObject.NULL)
            .toString()
    }

    fun describe(): String = JSONArray(player.list().map {
        JSONObject().put("id", it.id).put("kind", it.kind).put("title", it.title).put("pending", it.pending).put("error", it.error ?: JSONObject.NULL)
    }).toString()

    fun thumb(id: String): WebResourceResponse? {
        val item = player.list().firstOrNull { it.id == id && !it.pending } ?: return null
        val file = File(thumbs, id)
        thumbers.acquire()
        try {
            if (!file.exists()) {
                val size = Size(THUMB, THUMB)
                val bitmap = when {
                    item.source.startsWith(ContentResolver.SCHEME_CONTENT + ":") -> context.contentResolver.loadThumbnail(Uri.parse(item.source), size, null)
                    item.kind == CastItem.VIDEO -> ThumbnailUtils.createVideoThumbnail(File(item.source), size, null)
                    // por su contenido: el archivo no tiene extensión, que es en lo que se fija ThumbnailUtils
                    else -> ImageDecoder.decodeBitmap(ImageDecoder.createSource(File(item.source))) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        val scale = (THUMB.toDouble() / minOf(info.size.width, info.size.height)).coerceAtMost(1.0)
                        decoder.setTargetSize(maxOf(1, (info.size.width * scale).toInt()), maxOf(1, (info.size.height * scale).toInt()))
                    }
                }
                file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it) }
            }
            return WebResourceResponse("image/jpeg", null, file.inputStream())
        } catch (e: Exception) {
            Log.w(TAG, "miniatura", e)
            file.delete()
            return null
        } finally {
            thumbers.release()
        }
    }

    // ---- guardar la lista ----

    private val saved get() = File(folder, "list.json")

    private fun save() = saver.execute {
        try {
            val items = player.list().filter { !it.pending }.map {
                JSONObject().put("id", it.id).put("kind", it.kind).put("title", it.title).put("type", it.type).put("source", it.source)
            }
            val json = JSONObject().put("items", JSONArray(items)).put("seconds", player.seconds).put("repeat", player.repeat)
            lastDevice?.let {
                json.put("device", JSONObject().put("id", it.id).put("name", it.name).put("model", it.model).put("host", it.host).put("port", it.port)
                    .put("transport", it.dlna?.transport).put("volume", it.dlna?.volume))
            }
            val part = File(folder, "list.part")
            part.writeText(json.toString())
            if (!part.renameTo(saved)) throw IOException("no se puede renombrar")
        } catch (e: Exception) {
            Log.e(TAG, "guardar la lista", e)
        }
    }

    private fun load() {
        try {
            if (saved.exists()) {
                val json = JSONObject(saved.readText())
                val items = json.getJSONArray("items")
                player.add((0 until items.length()).map(items::getJSONObject).map {
                    CastItem(it.getString("id"), it.getString("kind"), it.getString("title"), it.getString("type"), it.getString("source"))
                }.filter { it.source.startsWith("content:") || File(it.source).exists() })
                player.seconds = json.getInt("seconds")
                player.repeat = json.getBoolean("repeat")
                lastDevice = json.optJSONObject("device")?.let {
                    CastDevice(it.getString("id"), it.getString("name"), it.getString("model"), it.getString("host"), it.getInt("port"),
                        if (it.has("transport")) DlnaUrls(it.getString("transport"), if (it.has("volume")) it.getString("volume") else null) else null)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "leer la lista", e)
        }
        // lo que se quedó a medias si la app se cerró de golpe
        val used = player.list().map { it.id }.toSet()
        folder.listFiles { file -> !file.name.startsWith("list.") && file.name !in used }?.forEach(File::delete)
        thumbs.listFiles { file -> file.name !in used }?.forEach(File::delete)
    }
}
