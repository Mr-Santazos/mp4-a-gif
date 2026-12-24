package io.github.mrsantazos.mp4agif

import org.w3c.dom.Element
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** Busca teles con DLNA: pregunta a toda la red y contestan con la dirección de su ficha. */
class DlnaSearch(private val target: InetSocketAddress = InetSocketAddress("239.255.255.250", 1900)) {
    private class Found(val device: CastDevice?, var seen: Long)

    private val found = ConcurrentHashMap<String, Found>()
    private val asked: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val readers = Executors.newFixedThreadPool(4) { Thread(it, "dlna-ficha").apply { isDaemon = true } }
    @Volatile private var search: Any? = null

    fun list(): List<CastDevice> = found.values.filter { System.nanoTime() - it.seen < KEEP }.mapNotNull { it.device }.distinctBy { it.id }

    @Synchronized fun start() {
        if (search != null) return
        val mine = Any()
        search = mine
        thread(name = "dlna-busca", isDaemon = true) {
            while (search === mine) {
                try {
                    ask { search === mine }
                } catch (_: Exception) {
                    // sin red, por ejemplo: se vuelve a probar
                    Thread.sleep(PAUSE.toLong())
                }
            }
        }
    }

    @Synchronized fun stop() {
        search = null
    }

    /** Una ronda: pregunta por cada red del móvil y escucha unos segundos. */
    private fun ask(wanted: () -> Boolean) {
        val sockets = addresses().mapNotNull { runCatching { DatagramSocket(InetSocketAddress(it, 0)) }.getOrNull() }
        if (sockets.isEmpty()) throw IOException("sin red")
        try {
            val question = ("M-SEARCH * HTTP/1.1\r\nHOST: ${target.hostString}:${target.port}\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\n" +
                "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n").toByteArray()
            // por radio se pierden mensajes, y nadie los repite
            repeat(2) { sockets.forEach { runCatching { it.send(DatagramPacket(question, question.size, target)) } } }
            val limit = System.nanoTime() + PAUSE * 1_000_000L
            val buffer = ByteArray(4096)
            while (wanted() && System.nanoTime() < limit) for (socket in sockets) {
                socket.soTimeout = 200
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                locationOf(String(packet.data, 0, packet.length))?.let(::read)
            }
        } finally {
            sockets.forEach(DatagramSocket::close)
        }
    }

    private fun addresses() = NetworkInterface.getNetworkInterfaces().asSequence()
        .filter { it.isUp && !it.isLoopback == !target.address.isLoopbackAddress }
        .flatMap { it.inetAddresses.asSequence() }.filterIsInstance<Inet4Address>().toList()

    private fun read(location: String) {
        found[location]?.let {
            it.seen = System.nanoTime()
            return
        }
        if (!asked.add(location)) return
        readers.execute {
            try {
                val answer = LanHttp.request("GET", location)
                if (answer.code == 200) found[location] = Found(deviceOf(location, answer.body), System.nanoTime())
            } catch (_: Exception) {
                // contestará a la siguiente pregunta
            } finally {
                asked -= location
            }
        }
    }

    companion object {
        private const val PAUSE = 4000
        private const val KEEP = 300_000_000_000L

        fun locationOf(answer: String): String? = answer.lineSequence().takeIf { answer.startsWith("HTTP/1.1 200") }
            ?.firstOrNull { it.startsWith("location:", ignoreCase = true) }?.substringAfter(':')?.trim()

        /** Lo que dice la ficha de una tele, o null si no sirve para reproducir. */
        fun deviceOf(location: String, xml: String): CastDevice? {
            val root = DlnaConnection.parse(xml)
            fun all(name: String) = root.getElementsByTagNameNS("*", name).let { list -> (0 until list.length).map { list.item(it) as Element } }
            fun text(name: String) = DlnaConnection.textOf(root, name)
            val base = URI(text("URLBase") ?: location)
            fun control(service: String) = all("service")
                .firstOrNull { DlnaConnection.textOf(it, "serviceType").orEmpty().startsWith("urn:schemas-upnp-org:service:$service:") }
                ?.let { DlnaConnection.textOf(it, "controlURL") }?.let { base.resolve(it.replace(" ", "%20")).toString() }
            val transport = control("AVTransport") ?: return null
            val at = URI(transport)
            // las órdenes van a la propia tele, y a nadie más
            if (at.host != URI(location).host) return null
            val model = listOfNotNull(text("manufacturer")?.removeSuffix(" Electronics"), text("modelName")).distinct().joinToString(" ")
            val volume = control("RenderingControl")?.takeIf { URI(it).host == at.host }
            return CastDevice(
                text("UDN") ?: location, text("friendlyName") ?: "Tele", model.ifEmpty { "DLNA" }, at.host,
                if (at.port > 0) at.port else 80, DlnaUrls(transport, volume)
            )
        }
    }
}
