package io.github.mrsantazos.mp4agif

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoListTest {
    private val page = "https://www.fotos.com/album"
    private val list = PhotoList()

    private fun add(vararg urls: String, other: List<String> = emptyList(), width: Int = 1000) =
        list.add(urls.toList(), other, urls.last(), width, width, page)

    @Test
    fun joinsRepeatedPhotosInOrder() {
        add("https://a.com/1.jpg", "https://a.com/1-small.jpg", width = 0)
        add("https://a.com/2.jpg")
        add("https://a.com/1.jpg", width = 1600)
        assertEquals(listOf("https://a.com/1.jpg", "https://a.com/2.jpg"), list.list().map { it.urls.first() })
        assertEquals(1600, list.list().first().width)
        assertEquals("fotos.com", list.list().first().site)
    }

    @Test
    fun addsOnlyTheRequestsThePageDidNotShow() {
        val image = mapOf("accept" to "image/avif,image/webp,*/*")
        list.addRequest("https://a.com/1-medium", image, page)
        list.addRequest("https://a.com/frame", image, page)
        list.addRequest("https://a.com/data.json", mapOf("Accept" to "*/*"), page)
        add("https://a.com/1.jpg", other = listOf("https://a.com/1-medium"))
        assertEquals(listOf("https://a.com/frame"), list.takeRequests().map { it.urls.single() })
        list.addRequest("https://a.com/frame", image, page)
        assertTrue(list.takeRequests().isEmpty())
        assertEquals(2, list.list().size)
    }

    @Test
    fun countsPhotosButNotIcons() {
        add("https://a.com/icon.png", width = 32)
        add("https://a.com/unknown.jpg", width = 0)
        add("https://a.com/photo.jpg", width = 800)
        assertEquals(2, list.count())
        list.measured(list.list()[1], 16, 16)
        assertEquals(1, list.count())
    }

    @Test
    fun prefersTheOriginalOfAThumbnail() {
        assertEquals("https://pbs.twimg.com/media/Ab?format=jpg&name=orig", PhotoList.original("https://pbs.twimg.com/media/Ab?format=jpg&name=small"))
        assertEquals("https://i.pinimg.com/originals/a/b.jpg", PhotoList.original("https://i.pinimg.com/236x/a/b.jpg"))
        assertEquals("https://b.com/wp-content/uploads/gato.jpg", PhotoList.original("https://b.com/wp-content/uploads/gato-300x200.jpg"))
        assertEquals("https://lh3.googleusercontent.com/abc=s0", PhotoList.original("https://lh3.googleusercontent.com/abc=w400-h300-no"))
        assertNull(PhotoList.original("https://a.com/gato-300x200.jpg"))
        add("https://i.pinimg.com/236x/a/b.jpg", width = 236)
        // si el original no existe, queda la que se ve; y lo que mide el original no se sabe todavía
        assertEquals(listOf("https://i.pinimg.com/originals/a/b.jpg", "https://i.pinimg.com/236x/a/b.jpg"), list.list().single().urls)
        assertEquals(0, list.list().single().width)
    }

    @Test
    fun namesTheFolderAfterTheSite() {
        assertEquals("instagram.com", PhotoList.siteOf("https://www.instagram.com/ana/?hl=es"))
        assertEquals("fotos.ejemplo.es", PhotoList.siteOf("https://fotos.ejemplo.es:8443/a|b?c"))
        assertEquals("web", PhotoList.siteOf("about:blank"))
        assertEquals("web", PhotoList.siteOf("https://.."))
    }

    @Test
    fun cleansTheFolderNameSomeoneTypes() {
        assertEquals("Boda de Ana 2026", PhotoList.folderName("  Boda de Ana / 2026. "))
        assertEquals("", PhotoList.folderName(" ../.. ").replace(".", "").trim())
        assertEquals("", PhotoList.folderName("   "))
        assertEquals(60, PhotoList.folderName("a".repeat(200)).length)
    }

    @Test
    fun recognisesImagesByTheirContent() {
        fun type(text: String) = PhotoFetch.typeOfImage(text.toByteArray(Charsets.ISO_8859_1))
        assertEquals("image/jpeg", type("\u00ff\u00d8\u00ff\u00e0"))
        assertEquals("image/webp", type("RIFF1234WEBPVP8 "))
        assertEquals("image/avif", type("\u0000\u0000\u0000 ftypavif"))
        assertEquals("image/svg+xml", type("<?xml version=\"1.0\"?>\n<svg xmlns=\"x\">"))
        assertNull(type("<!DOCTYPE html><html><body><svg></svg>"))
        assertNull(type(""))
    }

    @Test
    fun namesFiles() {
        assertEquals("playa al sol.jpg", PhotoFetch.nameOf("https://a.com/x/playa%20al%20sol.JPG?w=1", "image/jpeg"))
        assertEquals("foto.webp", PhotoFetch.nameOf("https://a.com/", "image/webp"))
        assertEquals("a b.png", PhotoFetch.nameOf("https://a.com/a%2Fb.jpg", "image/png"))
        assertEquals("foto.png", PhotoFetch.nameOf("data:image/png;base64,AAAA", "image/png"))
        assertFalse(PhotoFetch.nameOf("https://a.com/..%2F..%2Fetc", "image/png").startsWith("."))
    }
}
