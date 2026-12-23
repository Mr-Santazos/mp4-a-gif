package io.github.mrsantazos.mp4agif

import android.annotation.SuppressLint
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/** Lo que cuenta la tele de lo que está enseñando. */
data class MediaState(val player: String, val idleReason: String?, val time: Double?, val duration: Double?)

/** Lo que se manda a la tele. */
data class Media(val url: String, val type: String, val title: String?)

/**
 * La conexión con un Chromecast, o con una tele que lo lleve dentro. Abre en ella el reproductor de Google para archivos
 * y lo maneja. Los avisos de [Listener] llegan desde otro hilo.
 */
class CastConnection(private val host: String, private val port: Int, private val listener: Listener) {
    interface Listener {
        /** El reproductor está abierto: ya se puede usar [load]. */
        fun onReady(connection: CastConnection)
        /** Novedades de lo último que se ha mandado con [load]. */
        fun onMedia(connection: CastConnection, state: MediaState)
        /** La tele no puede con lo último que se ha mandado. */
        fun onFailed(connection: CastConnection)
        fun onVolume(connection: CastConnection, level: Double)
        /** taken: la tele se ha puesto con otra cosa, o alguien la ha parado. Si no, se ha perdido la conexión. */
        fun onClosed(connection: CastConnection, taken: Boolean)
    }

    private val requests = AtomicInteger()
    private val out = Executors.newSingleThreadScheduledExecutor()
    private lateinit var socket: Socket
    @Volatile private var closed = false
    @Volatile private var received = 0L
    @Volatile private var session: String? = null
    private var transport: String? = null

    // lo último que se ha mandado; se usa desde varios hilos
    private val lock = Any()
    private var loading = 0
    private var url: String? = null
    private var mediaSession: Int? = null

    /** La dirección del móvil en la red de la tele. */
    val localAddress: String get() = socket.localAddress.hostAddress.orEmpty().substringBefore('%').let { if (':' in it) "[$it]" else it }

    /** Bloquea hasta conectar. Lanza IOException si no se puede. */
    fun open() {
        val plain = Socket()
        try {
            plain.connect(InetSocketAddress(host, port), TIMEOUT)
            plain.soTimeout = TIMEOUT
            socket = (tls.socketFactory.createSocket(plain, host, port, true) as SSLSocket).apply { startHandshake() }
            socket.soTimeout = 0
            if (closed) throw IOException("cancelada")
        } catch (e: Exception) {
            plain.close()
            out.shutdownNow()
            throw e
        }
        received = System.nanoTime()
        thread(name = "cast", isDaemon = true, block = ::read)
        out.scheduleWithFixedDelay({
            if (System.nanoTime() - received > SILENCE) lost(false)
            else write(PLATFORM, HEARTBEAT, JSONObject().put("type", "PING"))
        }, BEAT, BEAT, TimeUnit.SECONDS)
        send(PLATFORM, CONNECTION, JSONObject().put("type", "CONNECT"))
        send(PLATFORM, RECEIVER, request("LAUNCH").put("appId", PLAYER))
    }

    fun load(media: Media, at: Double) = synchronized(lock) {
        val image = media.type.startsWith("image/")
        val request = request("LOAD")
        loading = request.getInt("requestId")
        url = media.url
        mediaSession = null
        val metadata = JSONObject().put("metadataType", if (image) 4 else 0)
        media.title?.let { metadata.put("title", it) }
        request.put("sessionId", session).put("autoplay", true).put("currentTime", at).put(
            "media", JSONObject().put("contentId", media.url).put("contentType", media.type)
                .put("streamType", if (image) "NONE" else "BUFFERED").put("metadata", metadata)
        )
        send(transport ?: return, MEDIA, request)
    }

    fun play() = control("PLAY")
    fun pause() = control("PAUSE")
    fun seek(time: Double) = control("SEEK") { put("currentTime", time) }
    fun askState() = control("GET_STATUS")

    fun volume(level: Double) =
        send(PLATFORM, RECEIVER, request("SET_VOLUME").put("volume", JSONObject().put("level", level.coerceIn(0.0, 1.0))))

    /** Cierra el reproductor de la tele y la conexión. No avisa con [Listener.onClosed]. */
    fun stop() {
        if (closed) return
        closed = true
        try {
            out.execute {
                session?.let { write(PLATFORM, RECEIVER, request("STOP").put("sessionId", it)) }
                write(PLATFORM, CONNECTION, JSONObject().put("type", "CLOSE"))
                runCatching { socket.close() }
            }
        } catch (_: RejectedExecutionException) {
        }
        out.shutdown()
    }

    private fun control(type: String, more: JSONObject.() -> Unit = {}) = synchronized(lock) {
        val target = transport ?: return
        val media = mediaSession ?: return
        send(target, MEDIA, request(type).put("mediaSessionId", media).apply(more))
    }

    private fun request(type: String) = JSONObject().put("type", type).put("requestId", requests.incrementAndGet())

    private fun send(to: String, namespace: String, message: JSONObject) {
        try {
            out.execute { write(to, namespace, message) }
        } catch (_: RejectedExecutionException) {
            // ya está cerrada
        }
    }

    private fun write(to: String, namespace: String, message: JSONObject) {
        try {
            socket.getOutputStream().apply { write(CastMessage(SENDER, to, namespace, message.toString()).encode()) }.flush()
        } catch (_: Exception) {
            lost(false)
        }
    }

    private fun read() {
        try {
            val input = DataInputStream(socket.getInputStream().buffered())
            while (!closed) {
                val message = CastMessage.read(input)
                received = System.nanoTime()
                // los mensajes binarios, que aquí no se usan, no traen texto
                if (message.payload.isNotEmpty()) handle(message, JSONObject(message.payload))
            }
        } catch (_: Exception) {
            lost(false)
        }
    }

    private fun lost(taken: Boolean) {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        out.shutdownNow()
        runCatching { socket.close() }
        listener.onClosed(this, taken)
    }

    private fun handle(message: CastMessage, json: JSONObject) {
        when (json.optString("type")) {
            "PING" -> send(message.source, HEARTBEAT, JSONObject().put("type", "PONG"))
            "CLOSE" -> if (message.source == transport || message.source == PLATFORM) lost(true)
            "LAUNCH_ERROR" -> lost(true)
            "RECEIVER_STATUS" -> receiver(json.optJSONObject("status") ?: return)
            "MEDIA_STATUS" -> media(json)
            "LOAD_FAILED", "INVALID_PLAYER_STATE", "INVALID_REQUEST" ->
                if (synchronized(lock) { json.optInt("requestId") == loading }) listener.onFailed(this)
        }
    }

    private fun receiver(status: JSONObject) {
        status.optJSONObject("volume")?.optDouble("level")?.takeIf { !it.isNaN() }?.let { listener.onVolume(this, it) }
        val apps = status.optJSONArray("applications")
        val all = (0 until (apps?.length() ?: 0)).map { apps!!.getJSONObject(it) }
        if (session != null) {
            if (all.none { it.optString("sessionId") == session }) lost(true)
            return
        }
        val app = all.firstOrNull { it.optString("appId") == PLAYER && it.optString("transportId").isNotEmpty() } ?: return
        session = app.getString("sessionId")
        synchronized(lock) { transport = app.getString("transportId") }
        send(app.getString("transportId"), CONNECTION, JSONObject().put("type", "CONNECT"))
        listener.onReady(this)
    }

    private fun media(json: JSONObject) {
        val list = json.optJSONArray("status") ?: return
        val ours = synchronized(lock) {
            val all = (0 until list.length()).map(list::getJSONObject)
            // la tele sigue contando cosas de lo anterior un momento después de mandarle algo nuevo
            val found = all.firstOrNull {
                mediaSession != null && it.optInt("mediaSessionId") == mediaSession ||
                    it.optJSONObject("media")?.optString("contentId") == url
            } ?: all.firstOrNull { mediaSession == null && loading != 0 && json.optInt("requestId") == loading }
            found?.also { mediaSession = it.optInt("mediaSessionId") }
        } ?: return
        fun number(value: Double?) = value?.takeIf { it.isFinite() && it >= 0 }
        listener.onMedia(
            this, MediaState(
                ours.optString("playerState"), ours.optString("idleReason").ifEmpty { null },
                number(ours.optDouble("currentTime")), number(ours.optJSONObject("media")?.optDouble("duration"))
            )
        )
    }

    companion object {
        private const val PLAYER = "CC1AD845" // el reproductor de Google para archivos sueltos
        private const val SENDER = "sender-0"
        private const val PLATFORM = "receiver-0"
        private const val CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
        private const val HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
        private const val RECEIVER = "urn:x-cast:com.google.cast.receiver"
        private const val MEDIA = "urn:x-cast:com.google.cast.media"
        private const val TIMEOUT = 8000
        private const val BEAT = 5L
        private const val SILENCE = 20_000_000_000L

        /**
         * Cada Chromecast se firma su propio certificado, así que no hay con qué comprobarlo. Solo se usa en estas
         * conexiones de la red de casa, por las que no viaja nada más que la dirección de lo que se va a ver.
         */
        private val tls: SSLContext by lazy {
            val any = @SuppressLint("CustomX509TrustManager") object : X509TrustManager {
                @SuppressLint("TrustAllX509TrustManager")
                override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) = Unit
                @SuppressLint("TrustAllX509TrustManager")
                override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) = Unit
                override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            }
            SSLContext.getInstance("TLS").apply { init(null, arrayOf(any), SecureRandom()) }
        }
    }
}
