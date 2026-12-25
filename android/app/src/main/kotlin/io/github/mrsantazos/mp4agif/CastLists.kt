package io.github.mrsantazos.mp4agif

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** Una lista guardada con su nombre. */
class CastList(val id: String, val name: String, val items: List<CastItem>, val seconds: Int, val repeat: Boolean)

/** Las listas guardadas. Cada cambio se escribe en [file] antes de darlo por hecho. */
class CastLists(private val file: File) {
    private var lists = emptyList<CastList>()
    /** false: el archivo está, pero no se entiende. Sus vídeos y fotos no se deben borrar. */
    val readable: Boolean

    init {
        readable = !file.exists() || try {
            val json = JSONArray(file.readText())
            lists = (0 until json.length()).map(json::getJSONObject).map {
                CastList(it.getString("id"), it.getString("name"), itemsOf(it.getJSONArray("items")), it.getInt("seconds"), it.getBoolean("repeat"))
            }
            true
        } catch (_: Exception) {
            false
        }
        // la próxima vez que se guarde no puede llevarse por delante lo que no se ha entendido
        if (!readable) file.copyTo(File(file.path + ".bad"), overwrite = true)
    }

    @Synchronized fun all(): List<CastList> = lists
    @Synchronized fun items(): List<CastItem> = lists.flatMap { it.items }
    fun get(id: String?) = all().firstOrNull { it.id == id }
    fun named(name: String) = all().firstOrNull { it.name.equals(name, ignoreCase = true) }

    /** Añade una lista, o la pone en lugar de la que tenga su mismo id. */
    @Synchronized fun put(list: CastList) = write((lists.filter { it.id != list.id } + list).sortedBy { it.name.lowercase() })

    @Synchronized fun remove(id: String) = write(lists.filter { it.id != id })

    private fun write(new: List<CastList>) {
        val json = JSONArray(new.map {
            JSONObject().put("id", it.id).put("name", it.name).put("items", jsonOf(it.items)).put("seconds", it.seconds).put("repeat", it.repeat)
        })
        val part = File(file.path + ".part")
        part.writeText(json.toString())
        if (!part.renameTo(file)) throw IOException("no se puede renombrar")
        lists = new
    }

    companion object {
        fun jsonOf(items: List<CastItem>) = JSONArray(items.map {
            JSONObject().put("id", it.id).put("kind", it.kind).put("title", it.title).put("type", it.type).put("source", it.source).apply {
                if (it.look.on) put("look", it.look.run { JSONObject().put("scale", zoom.scale).put("x", zoom.x).put("y", zoom.y).put("speed", speed) })
            }
        })

        fun itemsOf(json: JSONArray) = (0 until json.length()).map(json::getJSONObject).map {
            CastItem(it.getString("id"), it.getString("kind"), it.getString("title"), it.getString("type"), it.getString("source")).apply {
                it.optJSONObject("look")?.let { l -> look = Look(Zoom.of(l.getDouble("scale"), l.getDouble("x"), l.getDouble("y")), Look.speed(l.getDouble("speed"))) }
            }
        }
    }
}
