package io.github.mrsantazos.mp4agif

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaRequestsTest {
    private fun isVideo(url: String, vararg headers: Pair<String, String>) = MediaRequests.isVideo(url, mapOf(*headers))

    @Test
    fun recognisesVideos() {
        assertTrue(isVideo("https://a.com/v/film.mp4?token=1"))
        assertTrue(isVideo("https://a.com/hls/master.m3u8"))
        assertTrue(isVideo("https://a.com/Dash/Manifest.MPD#x"))
        assertTrue(isVideo("https://a.com/get/82731", "range" to "bytes=0-"))
    }

    @Test
    fun ignoresPiecesAndOtherFiles() {
        assertFalse(isVideo("https://a.com/hls/seg-12.mp4"))
        assertFalse(isVideo("https://a.com/hls/init.mp4"))
        assertFalse(isVideo("https://a.com/hls/0001.ts", "Range" to "bytes=0-"))
        assertFalse(isVideo("https://a.com/v.mp4?bytestart=0&byteend=900"))
        assertFalse(isVideo("https://a.com/song.mp3", "Range" to "bytes=0-"))
        assertFalse(isVideo("https://a.com/page"))
        assertFalse(isVideo("blob:https://a.com/1234"))
    }

    @Test
    fun listsNewestFirstWithoutDuplicates() {
        val requests = MediaRequests()
        assertTrue(requests.add("https://a.com/ad.mp4", mapOf("Referer" to "https://a.com/")))
        assertTrue(requests.add("https://a.com/film.mp4", emptyMap()))
        assertFalse(requests.add("https://a.com/ad.mp4", mapOf("Referer" to "https://a.com/")))
        assertEquals(listOf("https://a.com/film.mp4", "https://a.com/ad.mp4"), requests.list().map { it.url })
        assertEquals("https://a.com/", requests.list().last().referer)
    }

    @Test
    fun writesCookiesForTheWholeSite() {
        assertEquals(
            listOf(".instagram.com\tTRUE\t/\tTRUE\t0\tsessionid\t1%3Aa=b", ".instagram.com\tTRUE\t/\tTRUE\t0\tcsrftoken\tx"),
            Cookies.lines("www.instagram.com", "sessionid=1%3Aa=b; csrftoken=x")
        )
        assertEquals(emptyList<String>(), Cookies.lines("x.com", null))
    }
}
