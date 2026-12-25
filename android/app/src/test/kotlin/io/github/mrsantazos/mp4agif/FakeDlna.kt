package io.github.mrsantazos.mp4agif

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Una tele con DLNA de mentira. Su ficha es como la de una Samsung. */
class FakeDlna : AutoCloseable {
    /** Lo que se ha enseñado: el contenido del archivo. */
    val shown = CopyOnWriteArrayList<String>()
    val actions = CopyOnWriteArrayList<String>()
    val rejects = CopyOnWriteArrayList<String>()
    /** Cuántas veces contesta todavía que no se fía del móvil. */
    @Volatile var asksFirst = 0
    @Volatile var state = "NO_MEDIA_PRESENT"
    @Volatile var time = 0
    @Volatile var volume = 20
    /** El más alto que se le ha pedido. */
    @Volatile var maxVolume = 0
    /** Pone este volumen ella sola cada vez que empieza algo. */
    @Volatile var ownVolume: Int? = null
    private var url = ""

    private val server = ServerSocket(0)
    private val search = DatagramSocket(0, java.net.InetAddress.getLoopbackAddress())
    val searchAddress = InetSocketAddress("127.0.0.1", search.localPort)
    val device get() = DlnaSearch.deviceOf("http://127.0.0.1:${server.localPort}/dmr", description)!!

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                runCatching { client.use(::serve) }
            }
        }
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val question = DatagramPacket(ByteArray(2048), 2048).also(search::receive)
                    check("M-SEARCH" in String(question.data, 0, question.length))
                    val answer = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nLOCATION: http://127.0.0.1:${server.localPort}/dmr\r\n\r\n".toByteArray()
                    search.send(DatagramPacket(answer, answer.size, question.socketAddress))
                }
            }
        }
    }

    override fun close() {
        server.close()
        search.close()
    }

    /** Se acaba el vídeo. */
    fun finish() {
        time = 59
        Thread.sleep(1500) // hasta que lo vea el móvil
        state = "STOPPED"
    }

    private fun serve(client: Socket) {
        val input = client.getInputStream().buffered()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
        val size = Regex("Content-Length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
        val body = ByteArray(size).also { java.io.DataInputStream(input).readFully(it) }.decodeToString()
        val (code, answer) = if (head.startsWith("GET /dmr ")) 200 to description else answer(Regex("SOAPAction: \"[^#]+#(\\w+)\"").find(head)!!.groupValues[1], body)
        // a trozos, como contestan algunas
        val bytes = answer.toByteArray()
        client.getOutputStream().write("HTTP/1.1 $code X\r\nTransfer-Encoding: chunked\r\n\r\n${bytes.size.toString(16)}\r\n".toByteArray() + bytes + "\r\n0\r\n\r\n".toByteArray())
    }

    private fun answer(action: String, body: String): Pair<Int, String> {
        fun value(name: String) = DlnaConnection.textOf(DlnaConnection.parse(body), name).orEmpty()
        fun refuse(code: Int) = 500 to "<s:Envelope xmlns:s=\"x\"><s:Body><s:Fault><detail><UPnPError xmlns=\"y\"><errorCode>$code</errorCode></UPnPError></detail></s:Fault></s:Body></s:Envelope>"
        if (!action.startsWith("Get")) actions += action
        var out = ""
        when (action) {
            "SetAVTransportURI" -> {
                if (asksFirst-- > 0) return 403 to ""
                val item = DlnaConnection.parse(value("CurrentURIMetaData"))
                url = value("CurrentURI")
                check(DlnaConnection.textOf(item, "res") == url)
                state = "STOPPED"
            }
            "Play" -> {
                if (state != "PAUSED_PLAYBACK") {
                    val reply = LanHttp.request("GET", url)
                    if (reply.body in rejects) return refuse(714)
                    shown += reply.body
                    time = 1
                    ownVolume?.let { volume = it }
                }
                state = "PLAYING"
            }
            "Pause" -> state = "PAUSED_PLAYBACK"
            "Stop" -> state = "STOPPED"
            "Seek" -> time = DlnaConnection.secondsOf(value("Target"))!!.toInt()
            "SetVolume" -> { volume = value("DesiredVolume").toInt(); maxVolume = maxOf(maxVolume, volume) }
            "GetVolume" -> out = "<CurrentVolume>$volume</CurrentVolume>"
            "GetTransportInfo" -> out = "<CurrentTransportState>$state</CurrentTransportState><CurrentTransportStatus>OK</CurrentTransportStatus>"
            "GetPositionInfo" -> out = "<TrackDuration>0:01:00</TrackDuration><RelTime>${DlnaConnection.clock(time.toDouble())}</RelTime>"
        }
        return 200 to "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"x\"><s:Body><u:${action}Response xmlns:u=\"y\">$out</u:${action}Response></s:Body></s:Envelope>"
    }

    companion object {
        val description = """<?xml version="1.0"?>
<root xmlns="urn:schemas-upnp-org:device-1-0" xmlns:sec="http://www.sec.co.kr/dlna"><specVersion><major>1</major><minor>0</minor></specVersion>
<device><deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType><friendlyName>[TV] Samsung &amp; salón</friendlyName>
<manufacturer>Samsung Electronics</manufacturer><modelName>UE43RU7105</modelName><UDN>uuid:1234</UDN><serviceList>
<service><serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType><controlURL>/upnp/control/RenderingControl1</controlURL></service>
<service><serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType><controlURL>/upnp/control/ConnectionManager1</controlURL></service>
<service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>/upnp/control/AVTransport1</controlURL></service>
</serviceList></device></root>"""
    }
}
