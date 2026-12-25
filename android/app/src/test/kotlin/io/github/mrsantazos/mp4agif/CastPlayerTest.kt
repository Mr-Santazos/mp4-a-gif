package io.github.mrsantazos.mp4agif

import io.github.mrsantazos.mp4agif.CastPlayer.Phase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

/** La lista entera, por la red, contra un Chromecast de mentira. */
class CastPlayerTest {
    private val cast = FakeCast()
    private val server = MediaServer()
    private val device = CastDevice("tele", "Salón", "Chromecast", "127.0.0.1", cast.port)
    private val prepared = ArrayList<String>()
    private val player = CastPlayer(object : CastPlayer.Source {
        override fun prepare(
            item: CastItem, device: CastDevice, seconds: Int, urgent: Boolean, convert: Boolean, zoom: Zoom, done: (Result<CastReady>) -> Unit
        ) {
            synchronized(prepared) { prepared += item.id + if (urgent) "" else " (adelantado)" }
            if (item.title == "roto") return done(Result.failure(IOException("roto")))
            val text = (item.title + if (convert) " convertido" else "").toByteArray()
            val type = if (item.kind == CastItem.IMAGE) "image/jpeg" else "video/mp4"
            done(Result.success(CastReady(server.share(item.id, object : MediaServer.Content {
                override val length = text.size.toLong()
                override fun open(from: Long) = ByteArrayInputStream(text, from.toInt(), text.size)
            }, type), type)))
        }
        override fun cancel() = Unit
        override val port = server.port
        override fun changed() = Unit
    })

    @After
    fun close() {
        player.stop()
        server.close()
        cast.close()
    }

    private fun item(title: String, kind: String = CastItem.VIDEO) = CastItem(title, kind, title, "", "")
    private fun photo(title: String) = item(title, CastItem.IMAGE)

    private fun until(what: String, condition: () -> Boolean) {
        val limit = System.nanoTime() + 15_000_000_000
        while (!condition()) {
            if (System.nanoTime() > limit) throw AssertionError("$what: ${player.state()} ${cast.shown}")
            Thread.sleep(20)
        }
    }

    private fun untilShown(vararg titles: String) = until("se esperaba ${titles.toList()}") {
        cast.shown == titles.toList() && player.state().phase == Phase.PLAYING
    }

    @Test
    fun wholeList() {
        player.seconds = 1
        player.add(listOf(photo("foto"), item("video"), item("otro")))
        player.play(device)
        untilShown("foto", "video") // la foto pasa sola
        assertEquals(1, player.state().index)
        assertEquals(60.0, player.state().duration!!, 0.0)
        assertEquals(0.05, player.state().volume!!, 0.0)
        assertEquals(0.05, cast.volume, 0.0)
        cast.finish()
        untilShown("foto", "video", "otro")
        assertTrue("video (adelantado)" in prepared)
        cast.finish()
        until("tenía que parar") { player.state().phase == Phase.OFF }
        assertNull(player.state().message)
        until("no se ha cerrado en la tele") { cast.messages.last().getString("type") in setOf("STOP", "CLOSE") }
    }

    @Test
    fun repeats() {
        player.repeat = true
        player.add(listOf(item("a"), item("b")))
        player.play(device, "b")
        untilShown("b")
        cast.finish()
        untilShown("b", "a")
        cast.finish()
        untilShown("b", "a", "b")
    }

    @Test
    fun sameItemAgain() {
        player.repeat = true
        player.add(listOf(item("a")))
        player.play(device)
        untilShown("a")
        cast.finish()
        untilShown("a", "a")
        Thread.sleep(300)
        assertEquals(2, cast.shown.size)
    }

    @Test
    fun lastPhotoStays() {
        player.seconds = 1
        player.add(listOf(photo("a"), photo("b")))
        player.play(device)
        untilShown("a", "b")
        Thread.sleep(1500)
        assertEquals(Phase.PLAYING, player.state().phase)
        player.add(listOf(photo("c"))) // al añadir más, sigue
        untilShown("a", "b", "c")
    }

    @Test
    fun convertsWhatTheTvRejects() {
        cast.rejects += "raro"
        player.add(listOf(item("raro"), item("b")))
        player.play(device)
        untilShown("raro convertido")
        assertNull(player.list().first().error)
    }

    @Test
    fun skipsWhatFails() {
        cast.rejects += "foto"
        player.add(listOf(item("roto"), photo("foto"), item("b")))
        player.play(device)
        untilShown("b")
        assertEquals("roto", player.list()[0].error)
        assertNotNull(player.list()[1].error)
    }

    @Test
    fun stopsIfNothingWorks() {
        player.repeat = true
        player.add(listOf(item("roto"), item("roto")))
        player.play(device)
        until("tenía que parar") { player.state().phase == Phase.OFF }
        assertNotNull(player.state().message)
    }

    @Test
    fun controls() {
        player.seconds = 1
        player.add(listOf(photo("a"), item("b"), item("c")))
        player.play(device)
        untilShown("a")
        player.pause()
        Thread.sleep(1500)
        assertEquals(listOf("a"), cast.shown)
        player.resume()
        untilShown("a", "b")
        player.pause()
        until("pausa") { cast.messages.last().getString("type") == "PAUSE" && player.state().phase == Phase.PAUSED }
        player.seek(30.0)
        until("salto") { cast.messages.last().optDouble("currentTime") == 30.0 }
        player.allowLoud()
        player.setVolume(0.7)
        until("volumen") { cast.messages.last().optJSONObject("volume")?.getDouble("level") == 0.7 }
        player.next()
        untilShown("a", "b", "c")
        player.previous()
        untilShown("a", "b", "c", "b")
        player.remove("b")
        untilShown("a", "b", "c", "b", "c")
        player.move("c", -1)
        assertEquals(listOf("c", "a"), player.list().map { it.id })
        assertEquals(0, player.state().index)
    }

    @Test
    fun reconnects() {
        player.add(listOf(item("a"), item("b")))
        player.play(device, "b")
        untilShown("b")
        cast.drop()
        untilShown("b", "b")
        assertEquals(2, cast.connections)
        // sigue por donde iba, no desde el principio
        assertTrue(cast.messages.last { it.getString("type") == "LOAD" }.getDouble("currentTime") >= 1.5)
    }

    @Test
    fun stopsWhenSomeoneElseTakesTheTv() {
        player.add(listOf(item("a")))
        player.play(device)
        untilShown("a")
        cast.takeOver()
        until("tenía que parar") { player.state().phase == Phase.OFF }
        assertNotNull(player.state().message)
        assertEquals(1, cast.connections)
    }

    @Test
    fun saysWhenThereIsNoTv() {
        cast.close()
        player.add(listOf(item("a")))
        player.play(device)
        until("tenía que parar") { player.state().phase == Phase.OFF }
        assertNotNull(player.state().message)
    }
}
