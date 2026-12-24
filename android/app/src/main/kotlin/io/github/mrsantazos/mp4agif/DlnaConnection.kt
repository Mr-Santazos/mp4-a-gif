package io.github.mrsantazos.mp4agif

import org.w3c.dom.Element
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs
import kotlin.math.roundToInt

/** Las direcciones de una tele con DLNA: para reproducir y, si deja, para el volumen. */
data class DlnaUrls(val transport: String, val volume: String?)

/**
 * Una tele con DLNA (UPnP), como las Samsung y las LG. No avisa de lo que pasa en ella: hay que preguntárselo cada segundo.
 * Todo va en un solo hilo, así que una orden espera a que la tele conteste a la anterior.
 */
class DlnaConnection(private val urls: DlnaUrls, private val listener: TvLink.Listener) : TvLink {
    /** La tele ha entendido la orden y dice que no. */
    private class Refused(val code: Int) : IOException("UPnP $code")

    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "dlna").apply { isDaemon = true } }
    @Volatile private var closed = false
    @Volatile private var loads = 0
    /** El último volumen pedido: se repite con cada cosa nueva, porque algunas teles lo cambian solas. */
    @Volatile private var level: Double? = null

    @Volatile override var localAddress = ""
        private set

    // lo de aquí abajo solo lo toca el hilo
    private var media: Media? = null
    private var started = false
    private var sent = 0L
    private var seekTo = 0.0
    private var time = 0.0
    private var timeAt = 0L
    private var duration: Double? = null
    private var silent = 0
    private var idle = 0

    override fun open() {
        val answer = try {
            transport("GetTransportInfo")
        } catch (e: Exception) {
            worker.shutdownNow()
            throw e
        }
        localAddress = answer.localAddress
        if (closed) return
        worker.scheduleWithFixedDelay({ guarded(::poll) }, 1, 1, TimeUnit.SECONDS)
        run { currentVolume()?.let { listener.onVolume(this, it) } }
        listener.onReady(this)
    }

    override fun load(media: Media, at: Double) {
        val mine = ++loads
        run {
            if (mine != loads) return@run // ya se ha pedido otra cosa
            // algunas teles no aceptan nada nuevo sin parar antes lo que tienen
            if (this.media != null) ignored { transport("Stop") }
            this.media = null
            start(media, at, mine)
        }
    }

    private fun start(new: Media, at: Double, mine: Int) {
        val limit = System.nanoTime() + PATIENCE
        var set = false
        while (!closed && mine == loads) {
            try {
                if (!set) transport("SetAVTransportURI", "CurrentURI" to new.url, "CurrentURIMetaData" to describe(new))
                if (!set) sendVolume() // antes de que suene
                set = true
                transport("Play", "Speed" to "1")
                sendVolume()
                break
            } catch (e: Refused) {
                // la primera vez, la tele pregunta en su pantalla si se fía del móvil; y tras cada cosa nueva tarda un poco en poder empezar
                val asking = e.code == 401 || e.code == 403
                val waits = asking || set && e.code in setOf(701, 501, 704, 705)
                if (!waits || System.nanoTime() > limit) return if (asking) listener.onDenied(this) else listener.onFailed(this, new.url)
            } catch (e: IOException) {
                if (System.nanoTime() > limit) return lost(false)
            }
            Thread.sleep(700)
        }
        if (closed || mine != loads) return
        media = new
        started = false
        sent = System.nanoTime()
        seekTo = at
        hold(at)
        duration = null
        silent = 0
        idle = 0
        // de las fotos, muchas teles no cuentan nada
        if (isImage(new)) listener.onMedia(this, new.url, MediaState("PLAYING", null, null, null))
    }

    override fun play() = run { ignored { transport("Play", "Speed" to "1") } }
    override fun pause() = run { ignored { transport("Pause") } }
    override fun seek(time: Double) = run {
        ignored { transport("Seek", "Unit" to "REL_TIME", "Target" to clock(time)) }
        hold(time)
    }
    override fun askState() = Unit // ya se pregunta cada segundo

    override fun volume(level: Double) {
        this.level = level
        run(::sendVolume)
    }

    private fun sendVolume() {
        val url = urls.volume ?: return
        val level = level ?: return
        // solo si hace falta: muchas teles enseñan el volumen en la pantalla cada vez que se les cambia
        if (currentVolume()?.let { abs(it - level) < 0.006 } == true) return
        ignored { call(url, RENDERING, "SetVolume", "Channel" to "Master", "DesiredVolume" to "${(level * 100).roundToInt().coerceIn(0, 100)}") }
    }

    override fun stop() {
        if (closed) return
        closed = true
        loads++
        try {
            worker.execute { ignored { transport("Stop") } }
        } catch (_: RejectedExecutionException) {
        }
        worker.shutdown()
    }

    private fun run(task: () -> Unit) {
        try {
            worker.execute { guarded(task) }
        } catch (_: RejectedExecutionException) {
            // ya está cerrada
        }
    }

    /** Un fallo suelto no puede dejar de preguntar para siempre. */
    private fun guarded(task: () -> Unit) {
        if (closed) return
        try {
            task()
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            if (++silent >= MAX_SILENT) lost(false)
        }
    }

    private fun ignored(task: () -> Unit) {
        try {
            task()
        } catch (_: IOException) {
        }
    }

    private fun lost(taken: Boolean) {
        if (closed) return
        closed = true
        worker.shutdownNow()
        listener.onClosed(this, taken)
    }

    private fun hold(at: Double) {
        time = at
        timeAt = System.nanoTime()
    }

    private fun currentVolume(): Double? {
        val url = urls.volume ?: return null
        return try {
            call(url, RENDERING, "GetVolume", "Channel" to "Master").text("CurrentVolume")?.toDoubleOrNull()?.let { (it / 100).coerceIn(0.0, 1.0) }
        } catch (_: IOException) {
            null
        }
    }

    private fun poll() {
        val current = media ?: return
        // antes que el estado: así se sabe que aún no había terminado cuando tenía ese volumen
        val volume = currentVolume()
        val info = transport("GetTransportInfo")
        silent = 0
        val state = info.text("CurrentTransportState").orEmpty()
        if (volume != null && (isImage(current) || state == "PLAYING" || state == "PAUSED_PLAYBACK")) listener.onVolume(this, volume)
        if (isImage(current)) return
        val broken = info.text("CurrentTransportStatus") == "ERROR_OCCURRED"
        when (state) {
            "PLAYING", "PAUSED_PLAYBACK" -> {
                val place = transport("GetPositionInfo")
                secondsOf(place.text("TrackDuration"))?.takeIf { it > 0 }?.let { duration = it }
                secondsOf(place.text("RelTime"))?.let(::hold)
                if (!started && seekTo > 1) ignored { transport("Seek", "Unit" to "REL_TIME", "Target" to clock(seekTo)); hold(seekTo) }
                started = true
                idle = 0
                listener.onMedia(this, current.url, MediaState(if (state == "PLAYING") "PLAYING" else "PAUSED", null, time, duration))
            }
            "TRANSITIONING" -> listener.onMedia(this, current.url, MediaState("BUFFERING", null, null, duration))
            "STOPPED", "NO_MEDIA_PRESENT" -> {
                if (!started) {
                    // aún no ha empezado, o no ha sabido abrirlo
                    if (broken || System.nanoTime() - sent > START) {
                        media = null
                        listener.onFailed(this, current.url)
                    }
                    return
                }
                // dos veces seguidas: algunas pasan un momento por aquí al saltar a otro punto
                if (++idle < 2) return
                media = null
                // si no iba por el final, la han parado con el mando
                val at = time + (System.nanoTime() - timeAt) / 1e9
                val ended = duration.let { it == null || at >= it - 4 }
                listener.onMedia(this, current.url, MediaState("IDLE", if (broken) "ERROR" else if (ended) "FINISHED" else "CANCELLED", null, null))
            }
        }
    }

    // ---- las órdenes, que son XML por HTTP ----

    private class Reply(private val root: Element?, val localAddress: String) {
        fun text(name: String) = root?.let { textOf(it, name) }
    }

    private fun transport(action: String, vararg values: Pair<String, String>) = call(urls.transport, TRANSPORT, action, *values)

    private fun call(url: String, service: String, action: String, vararg values: Pair<String, String>): Reply {
        val inside = (listOf("InstanceID" to "0") + values).joinToString("") { (name, value) -> "<$name>${escape(value)}</$name>" }
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:$action xmlns:u=\"$service\">$inside</u:$action></s:Body></s:Envelope>"
        val answer = LanHttp.request("POST", url, mapOf("Content-Type" to "text/xml; charset=\"utf-8\"", "SOAPAction" to "\"$service#$action\""), body, TIMEOUT)
        val root = runCatching { parse(answer.body) }.getOrNull()
        if (answer.code != 200) throw Refused(root?.let { textOf(it, "errorCode") }?.toIntOrNull() ?: answer.code)
        return Reply(root, answer.localAddress)
    }

    companion object {
        private const val TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
        private const val RENDERING = "urn:schemas-upnp-org:service:RenderingControl:1"
        private const val TIMEOUT = 6000
        private const val PATIENCE = 30_000_000_000L
        private const val START = 12_000_000_000L
        private const val MAX_SILENT = 4

        private fun isImage(media: Media) = media.type.startsWith("image/")

        fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

        /** Lo que la tele puede hacer con un archivo. Va en la descripción y en las respuestas de [MediaServer]: las Samsung lo miran. */
        fun features(type: String) =
            if (type.startsWith("image/")) (if (type == "image/jpeg") "DLNA.ORG_PN=JPEG_LRG;" else "") + "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=00F00000000000000000000000000000"
            else "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"

        fun describe(media: Media): String {
            val kind = if (isImage(media)) "object.item.imageItem.photo" else "object.item.videoItem"
            return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
                "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"><item id=\"1\" parentID=\"0\" restricted=\"1\">" +
                "<dc:title>${escape(media.title ?: "MP4 a GIF")}</dc:title><upnp:class>$kind</upnp:class>" +
                "<res protocolInfo=\"http-get:*:${media.type}:${features(media.type)}\">${escape(media.url)}</res></item></DIDL-Lite>"
        }

        fun clock(seconds: Double): String {
            val s = seconds.coerceAtLeast(0.0).toLong()
            return "%d:%02d:%02d".format(java.util.Locale.ROOT, s / 3600, s / 60 % 60, s % 60)
        }

        fun secondsOf(clock: String?): Double? {
            val parts = clock?.trim()?.split(':')?.map { it.toDoubleOrNull() ?: return null } ?: return null
            return if (parts.size == 3) parts[0] * 3600 + parts[1] * 60 + parts[2] else null
        }

        fun parse(xml: String): Element {
            // nada de definiciones propias: aquí no hacen falta, y se prestan a abusos
            if ("<!DOCTYPE" in xml) throw IOException("DOCTYPE")
            val builder = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
            return builder.parse(xml.trim().trimEnd('\u0000').byteInputStream()).documentElement
        }

        fun textOf(root: Element, name: String): String? =
            root.getElementsByTagNameNS("*", name).item(0)?.textContent?.trim()?.ifEmpty { null }
    }
}
