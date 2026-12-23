package io.github.mrsantazos.mp4agif

import io.github.mrsantazos.mp4agif.CastPlayer.Phase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/** La lista entera en una tele con DLNA de mentira. */
class DlnaTest {
    private val tv = FakeDlna()
    private val server = MediaServer()
    private val player = CastPlayer(object : CastPlayer.Source {
        override fun prepare(
            item: CastItem, device: CastDevice, seconds: Int, urgent: Boolean, convert: Boolean, done: (Result<CastReady>) -> Unit
        ) {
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
        Thread.sleep(200)
        server.close()
        tv.close()
    }

    private fun item(title: String, kind: String = CastItem.VIDEO) = CastItem("${title.hashCode()}", kind, title, "", "")

    private fun until(what: String, seconds: Int = 20, condition: () -> Boolean) {
        val limit = System.nanoTime() + seconds * 1_000_000_000L
        while (!condition()) {
            if (System.nanoTime() > limit) throw AssertionError("$what: ${player.state()} ${tv.shown} ${tv.actions}")
            Thread.sleep(20)
        }
    }

    private fun untilShown(vararg titles: String) = until("se esperaba ${titles.toList()}") {
        tv.shown == titles.toList() && player.state().phase == Phase.PLAYING
    }

    @Test
    fun search() {
        val search = DlnaSearch(tv.searchAddress)
        search.start()
        until("no se encuentra") { search.list().isNotEmpty() }
        search.stop()
        val found = search.list().single()
        assertEquals("[TV] Samsung & salón", found.name)
        assertEquals("Samsung UE43RU7105", found.model)
        assertTrue(found.dlna!!.transport.endsWith("/upnp/control/AVTransport1"))
    }

    @Test
    fun wholeList() {
        tv.asksFirst = 2 // hasta que se acepta en la pantalla
        player.seconds = 2
        player.add(listOf(item("foto", CastItem.IMAGE), item("a & b"), item("c")))
        player.play(tv.device)
        untilShown("foto", "a & b")
        assertEquals(0.2, player.state().volume!!, 0.0)
        until("duración") { player.state().duration == 60.0 }
        tv.finish()
        untilShown("foto", "a & b", "c")
        tv.finish()
        until("tenía que parar") { player.state().phase == Phase.OFF }
        assertNull(player.state().message)
    }

    @Test
    fun controls() {
        player.add(listOf(item("a"), item("b")))
        player.play(tv.device)
        untilShown("a")
        player.pause()
        until("pausa") { tv.state == "PAUSED_PLAYBACK" }
        player.resume()
        until("seguir") { tv.state == "PLAYING" }
        player.seek(30.0)
        until("salto") { tv.time == 30 }
        player.setVolume(0.55)
        until("volumen") { tv.volume == 55 }
        player.next()
        untilShown("a", "b")
        // se para con el mando: no pasa a otra cosa ni vuelve a empezar
        until("ha empezado") { player.state().duration != null }
        tv.state = "STOPPED"
        until("tenía que parar") { player.state().phase == Phase.OFF }
        assertEquals(listOf("a", "b"), tv.shown)
    }

    @Test
    fun convertsWhatTheTvRejects() {
        tv.rejects += "raro"
        player.add(listOf(item("raro")))
        player.play(tv.device)
        untilShown("raro convertido")
    }

    @Test
    fun saysWhenTheTvDoesNotTrustThePhone() {
        tv.asksFirst = 1000
        player.add(listOf(item("a")))
        player.play(tv.device)
        until("tenía que parar", 40) { player.state().phase == Phase.OFF }
        assertTrue(player.state().message!!, "permiso" in player.state().message!!)
        assertTrue(tv.shown.isEmpty())
    }

    @Test
    fun saysWhenTheTvIsOff() {
        player.add(listOf(item("a")))
        val device = tv.device
        tv.close()
        player.play(device)
        until("tenía que parar") { player.state().phase == Phase.OFF }
        assertNotNull(player.state().message)
    }

    @Test
    fun times() {
        assertEquals("1:01:05", DlnaConnection.clock(3665.9))
        assertEquals(3665.5, DlnaConnection.secondsOf("01:01:05.5")!!, 0.0)
        assertNull(DlnaConnection.secondsOf("NOT_IMPLEMENTED"))
    }
}
