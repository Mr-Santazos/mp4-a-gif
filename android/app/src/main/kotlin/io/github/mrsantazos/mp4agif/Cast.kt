package io.github.mrsantazos.mp4agif

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.ThumbnailUtils
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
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
    private const val BIG_THUMB = 640
    private val MAX_PERMISSIONS = if (Build.VERSION.SDK_INT >= 30) 500 else 120

    lateinit var player: CastPlayer
        private set
    private lateinit var context: Context
    private lateinit var preparer: CastPreparer
    private lateinit var devices: CastDevices
    private lateinit var lists: CastLists
    /** La lista guardada que se ha abierto. */
    @Volatile private var opened: String? = null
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
                item: CastItem, device: CastDevice, seconds: Int, urgent: Boolean, convert: Boolean, look: Look, done: (Result<CastReady>) -> Unit
            ) = preparer.prepare(item, device, seconds, urgent, convert, look, done)
            override fun cancel() = preparer.close()
            override val port get() = preparer.port
            override fun changed() = CastService.update()
            override fun lookChanged() = save()
        })
        lists = CastLists(File(folder, "list.saved.json"))
        load()
    }

    // ---- la lista ----

    fun addPicked(uris: List<Uri>) = saver.execute {
        val new = uris.mapNotNull { uri ->
            val type = context.contentResolver.getType(uri).orEmpty()
            val kind = runCatching { kindOf(type) { context.contentResolver.openInputStream(uri)!! } }.getOrNull() ?: return@mapNotNull null
            // Android olvida los permisos más antiguos cuando hay demasiados: a partir de ahí, se copia el archivo
            if (context.contentResolver.persistedUriPermissions.size >= MAX_PERMISSIONS) {
                val id = newId()
                val copy = File(folder, id)
                return@mapNotNull try {
                    context.contentResolver.openInputStream(uri)!!.use { from -> copy.outputStream().use(from::copyTo) }
                    CastItem(id, kind, nameOf(context.contentResolver, uri), type, copy.path)
                } catch (e: Exception) {
                    Log.e(TAG, "copiar", e)
                    copy.delete()
                    null
                }
            }
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: SecurityException) {
                Log.w(TAG, "permiso", e) // servirá hasta que se cierre la app
            }
            CastItem(newId(), kind, nameOf(context.contentResolver, uri), type, uri.toString())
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
        opened = null
        all.forEach(::discard)
        save()
    }

    /** Borra lo que había de algo que se ha quitado, si no hace falta para otra lista. */
    private fun discard(item: CastItem) {
        val now = player.list()
        val kept = now + lists.items()
        if (now.none { it.id == item.id }) preparer.forget(item.id)
        if (kept.none { it.id == item.id }) listOf(item.id, "${item.id}.big").forEach { File(thumbs, it).delete() }
        if (kept.any { it.source == item.source }) return
        if (!item.source.startsWith("content:")) {
            File(item.source).delete()
        } else {
            runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(item.source), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }

    // ---- las listas guardadas ----

    /** Guarda la lista con ese nombre, en lugar de la que ya lo tenga. Devuelve el motivo si no se puede. */
    fun saveList(name: String): String? {
        val title = name.trim().ifEmpty { return "Escribe un nombre para la lista." }
        val items = player.list()
        if (items.any { it.pending }) return "Espera a que termine de descargarse todo para guardar la lista."
        // lo que no se pudo descargar no tiene archivo
        val good = items.filter { it.source.startsWith("content:") || File(it.source).exists() }
        if (good.isEmpty()) return "No hay nada que guardar."
        val old = lists.named(title)
        val new = CastList(old?.id ?: newId(), title, good.map(CastItem::copy), player.seconds, player.repeat)
        try {
            lists.put(new)
        } catch (e: Exception) {
            Log.e(TAG, "guardar con nombre", e)
            return "No se ha podido guardar. Comprueba que queda espacio en el móvil."
        }
        opened = new.id
        old?.items?.forEach(::discard)
        save()
        return null
    }

    fun openList(id: String): Boolean {
        val list = lists.get(id) ?: return false
        val old = player.list()
        player.seconds = list.seconds
        player.repeat = list.repeat
        // nuevos, para no arrastrar los errores de la última vez
        player.open(list.items.map(CastItem::copy))
        opened = id
        old.forEach(::discard)
        save()
        return true
    }

    /** Lo que esté puesto en la lista de ahora se queda. */
    fun deleteList(id: String): Boolean {
        val list = lists.get(id) ?: return false
        try {
            lists.remove(id)
        } catch (e: Exception) {
            Log.e(TAG, "borrar lista", e)
            return false
        }
        if (opened == id) opened = null
        list.items.forEach(::discard)
        save()
        return true
    }

    /** Hay algo en la lista que se perdería al abrir otra. */
    private fun unsaved(): Boolean {
        val now = player.list()
        val list = lists.get(opened) ?: return now.isNotEmpty()
        return now.map { it.id to it.look } != list.items.map { it.id to it.look } || player.seconds != list.seconds || player.repeat != list.repeat
    }

    private fun newId() = UUID.randomUUID().toString()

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
            .put("time", s.time).put("duration", s.duration ?: JSONObject.NULL).put("volume", s.volume ?: JSONObject.NULL).put("volumeLimit", s.volumeLimit)
            .put("zoom", JSONObject().put("scale", s.zoom.scale).put("x", s.zoom.x).put("y", s.zoom.y).put("busy", s.changing).put("failed", s.changeFailed)).put("speed", s.speed)
            .put("message", s.message ?: JSONObject.NULL)
            .put("device", s.device?.takeIf { s.phase != CastPlayer.Phase.OFF }?.let(::device) ?: JSONObject.NULL)
            .put("last", lastDevice?.let(::device) ?: JSONObject.NULL)
            .put("devices", JSONArray(found.map(::device)))
            .put("seconds", player.seconds).put("repeat", player.repeat)
            .put("lists", JSONArray(lists.all().map { JSONObject().put("id", it.id).put("name", it.name).put("count", it.items.size) }))
            .put("opened", opened ?: JSONObject.NULL).put("unsaved", unsaved())
            .put("preparing", preparer.progress?.let { JSONObject().put("id", it.first).put("progress", it.second) } ?: JSONObject.NULL)
            .toString()
    }

    fun describe(): String = JSONArray(player.list().map {
        JSONObject().put("id", it.id).put("kind", it.kind).put("title", it.title).put("pending", it.pending).put("zoom", it.look.zoom.scale).put("speed", it.look.speed).put("error", it.error ?: JSONObject.NULL)
    }).toString()

    /** path: el id, con «big/» delante para una más grande. */
    fun thumb(path: String): WebResourceResponse? {
        val id = path.removePrefix("big/")
        val pixels = if (id == path) THUMB else BIG_THUMB
        val item = player.list().firstOrNull { it.id == id && !it.pending } ?: return null
        val file = File(thumbs, if (id == path) id else "$id.big")
        thumbers.acquire()
        try {
            if (!file.exists()) {
                val size = Size(pixels, pixels)
                val bitmap = when {
                    item.source.startsWith(ContentResolver.SCHEME_CONTENT + ":") -> context.contentResolver.loadThumbnail(Uri.parse(item.source), size, null)
                    item.kind == CastItem.VIDEO -> ThumbnailUtils.createVideoThumbnail(File(item.source), size, null)
                    // por su contenido: el archivo no tiene extensión, que es en lo que se fija ThumbnailUtils
                    else -> ImageDecoder.decodeBitmap(ImageDecoder.createSource(File(item.source))) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        val scale = (pixels.toDouble() / minOf(info.size.width, info.size.height)).coerceAtMost(1.0)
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
            val json = JSONObject().put("items", CastLists.jsonOf(player.list().filter { !it.pending })).put("opened", opened).put("seconds", player.seconds).put("repeat", player.repeat)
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
                opened = json.optString("opened").ifEmpty { null }?.takeIf { lists.get(it) != null }
                player.add(CastLists.itemsOf(json.getJSONArray("items")).filter { it.source.startsWith("content:") || File(it.source).exists() })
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
        if (!lists.readable) return
        val used = (player.list() + lists.items()).map { it.id }.toSet()
        folder.listFiles { file -> !file.name.startsWith("list.") && file.name !in used }?.forEach(File::delete)
        thumbs.listFiles { file -> file.name !in used }?.forEach(File::delete)
    }
}
