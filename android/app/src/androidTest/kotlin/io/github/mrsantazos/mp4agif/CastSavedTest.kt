package io.github.mrsantazos.mp4agif

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Guardar, abrir y borrar listas, y qué pasa con sus archivos. */
@RunWith(AndroidJUnit4::class)
class CastSavedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "prueba ${System.nanoTime()}"
    private val state get() = JSONObject(Cast.state())
    private val titles get() = JSONArray(Cast.describe()).let { l -> (0 until l.length()).map { l.getJSONObject(it).getString("title") } }
    private fun idOf(name: String) = state.getJSONArray("lists").let { l -> (0 until l.length()).map(l::getJSONObject).firstOrNull { it.getString("name") == name }?.getString("id") }

    @Before
    fun start() {
        Cast.init(context)
        Cast.clear()
    }

    @After
    fun clean() {
        idOf(name)?.let(Cast::deleteList)
        idOf("$name b")?.let(Cast::deleteList)
        Cast.clear()
    }

    private fun add(title: String) {
        val file = File(context.cacheDir, "prueba.mp4").apply { writeText(title) }
        assertTrue(Cast.addFile(file, title))
        file.delete()
    }

    private fun files() = Cast.player.list().map { File(it.source) }

    @Test
    fun savedLists() {
        assertNotNull(Cast.saveList(name)) // está vacía
        add("a")
        add("b")
        Cast.options(20, true)
        assertNotNull(Cast.saveList("  "))
        assertNull(Cast.saveList(name))
        assertFalse(state.getBoolean("unsaved"))
        val first = idOf(name)!!
        assertEquals(first, state.getString("opened"))
        val (a, b) = files()

        // cambiar el zoom de lo que está puesto no toca lo guardado hasta que se guarda
        Cast.player.list()[0].look = Look(Zoom.of(2.0, 0.5, 0.5), 1.5)
        assertTrue(state.getBoolean("unsaved"))
        assertTrue(Cast.openList(first))
        assertEquals(Look.PLAIN, Cast.player.list()[0].look)
        Cast.player.list()[0].look = Look(Zoom.of(2.0, 0.5, 0.5), 1.5)
        assertNull(Cast.saveList(name))
        assertFalse(state.getBoolean("unsaved"))

        // vaciar o quitar no toca lo guardado
        Cast.remove(Cast.player.list()[0].id)
        assertTrue(state.getBoolean("unsaved"))
        Cast.clear()
        assertTrue(a.exists() && b.exists())
        assertTrue(state.isNull("opened"))

        // otra lista, y volver a la primera: lo que no está guardado se borra
        add("c")
        Cast.options(5, false)
        val c = files().single()
        assertTrue(Cast.openList(first))
        assertEquals(listOf("a", "b"), titles)
        assertEquals(listOf(Look(Zoom.of(2.0, 0.5, 0.5), 1.5), Look.PLAIN), Cast.player.list().map { it.look })
        assertEquals(20, state.getInt("seconds"))
        assertTrue(state.getBoolean("repeat"))
        assertFalse(c.exists())

        // con otro nombre comparten los archivos, hasta que no los usa ninguna
        assertNull(Cast.saveList("$name b"))
        Cast.remove(Cast.player.list()[0].id)
        assertNull(Cast.saveList("$name b"))
        assertTrue(Cast.deleteList(first))
        assertFalse(a.exists())
        assertTrue(b.exists())
        assertEquals(listOf("b"), titles)
        assertTrue(Cast.deleteList(idOf("$name b")!!))
        assertTrue(b.exists()) // sigue puesta
        Cast.clear()
        assertFalse(b.exists())
    }
}
