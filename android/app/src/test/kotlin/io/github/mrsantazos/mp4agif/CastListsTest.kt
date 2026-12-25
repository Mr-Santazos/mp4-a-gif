package io.github.mrsantazos.mp4agif

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CastListsTest {
    @get:Rule val folder = TemporaryFolder()
    private val file by lazy { File(folder.root, "list.saved.json") }

    private fun list(id: String, name: String, vararg items: String) =
        CastList(id, name, items.map { CastItem(it, CastItem.VIDEO, "título $it", "video/mp4", "/x/$it") }, 20, true)

    @Test
    fun remembers() {
        CastLists(file).apply { put(list("1", "Verano", "a", "b")); put(list("2", "Navidad", "b")) }
        val lists = CastLists(file)
        assertEquals(listOf("Navidad", "Verano"), lists.all().map { it.name })
        val summer = lists.named("verano")!!
        assertEquals(listOf("a", "b"), summer.items.map { it.id })
        assertEquals("título a", summer.items[0].title)
        assertEquals("/x/a", summer.items[0].source)
        assertEquals(20, summer.seconds)
        assertTrue(summer.repeat)
    }

    @Test
    fun remembersZoomAndSpeed() {
        val look = Look(Zoom.of(2.0, 0.3, 0.7), 1.5)
        CastLists(file).put(list("1", "Verano", "a", "b").apply { items[0].look = look })
        assertEquals(listOf(look, Look.PLAIN), CastLists(file).get("1")!!.items.map { it.look })
    }

    @Test
    fun replacesAndRemoves() {
        val lists = CastLists(file)
        lists.put(list("1", "Verano", "a", "b"))
        lists.put(list("1", "Verano", "c"))
        assertEquals(listOf("c"), lists.items().map { it.id })
        lists.remove("1")
        assertNull(lists.get("1"))
        assertTrue(CastLists(file).all().isEmpty())
    }

    @Test
    fun keepsWhatItCannotRead() {
        file.writeText("[{")
        assertFalse(CastLists(file).readable)
        assertEquals("[{", File(file.path + ".bad").readText())
    }
}
