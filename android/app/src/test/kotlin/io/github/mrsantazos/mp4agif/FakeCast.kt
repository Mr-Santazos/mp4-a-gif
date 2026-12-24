package io.github.mrsantazos.mp4agif

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/** Un Chromecast de mentira: habla el mismo protocolo, lee lo que se le manda y cuenta qué ha enseñado. */
class FakeCast : AutoCloseable {
    /** Lo que se ha enseñado: el contenido del archivo. */
    val shown = CopyOnWriteArrayList<String>()
    val messages = CopyOnWriteArrayList<JSONObject>()
    /** Contenidos que no sabe abrir. */
    val rejects = CopyOnWriteArrayList<String>()
    @Volatile var connections = 0
    @Volatile var volume = 0.4

    private val server = tls.serverSocketFactory.createServerSocket(0) as SSLServerSocket
    private var client: SSLSocket? = null
    private var mediaSession = 0
    private var app: String? = null
    private var media = JSONObject()
    val port get() = server.localPort

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() as SSLSocket }.getOrNull() ?: break
                connections++
                client = socket
                thread(isDaemon = true) { runCatching { serve(socket) } }
            }
        }
    }

    override fun close() {
        server.close()
        drop()
    }

    /** Como si se cortara el wifi. */
    fun drop() = client?.close()

    /** Como si otra app se quedara con la tele. */
    fun takeOver() = status(0, "OTHER")

    /** Termina el vídeo en marcha. */
    fun finish() = mediaStatus(0, "IDLE", "FINISHED")

    private fun serve(socket: SSLSocket) {
        val input = DataInputStream(socket.inputStream)
        while (true) {
            val message = CastMessage.read(input)
            val json = JSONObject(message.payload)
            val request = json.optInt("requestId")
            if (json.getString("type") != "PING") messages += json
            when (json.getString("type")) {
                "PING" -> send(message.namespace, JSONObject().put("type", "PONG"))
                "LAUNCH" -> { status(0, null); app = json.getString("appId"); status(request, app) }
                "LOAD" -> load(request, json)
                "PAUSE" -> mediaStatus(request, "PAUSED")
                "PLAY", "SEEK" -> mediaStatus(request, "PLAYING")
                "SET_VOLUME" -> { volume = json.getJSONObject("volume").getDouble("level"); status(request, app) }
                "STOP" -> { app = null; status(request, null) }
            }
        }
    }

    private fun load(request: Int, json: JSONObject) {
        check(json.getString("sessionId") == "session")
        // la anterior se despide después de recibir la nueva
        if (mediaSession > 0) mediaStatus(0, "IDLE", "INTERRUPTED")
        media = json.getJSONObject("media")
        mediaSession++
        val http = URI(media.getString("contentId")).toURL().openConnection() as HttpURLConnection
        check(http.getHeaderField("Access-Control-Allow-Origin") == "*" && http.contentType == media.getString("contentType"))
        val body = http.inputStream.use { it.readBytes().decodeToString() }
        if (body in rejects) {
            send(MEDIA, JSONObject().put("type", "LOAD_FAILED").put("requestId", request))
            return mediaStatus(0, "IDLE", "ERROR")
        }
        shown += body
        mediaStatus(0, "BUFFERING")
        mediaStatus(request, "PLAYING")
    }

    private fun mediaStatus(request: Int, player: String, reason: String? = null) {
        val status = JSONObject().put("mediaSessionId", mediaSession).put("playerState", player).put("idleReason", reason).put("currentTime", 1.5)
            .put("media", JSONObject(media.toString()).put("duration", 60))
        send(MEDIA, JSONObject().put("type", "MEDIA_STATUS").put("requestId", request).put("status", JSONArray().put(status)))
    }

    private fun status(request: Int, app: String?) {
        val apps = JSONArray()
        if (app != null) apps.put(JSONObject().put("appId", app).put("sessionId", if (app == "OTHER") "other" else "session").put("transportId", "transport"))
        val status = JSONObject().put("applications", apps).put("volume", JSONObject().put("level", volume))
        send("urn:x-cast:com.google.cast.receiver", JSONObject().put("type", "RECEIVER_STATUS").put("requestId", request).put("status", status), "receiver-0")
    }

    @Synchronized private fun send(namespace: String, json: JSONObject, from: String = "transport") {
        client!!.outputStream.apply { write(CastMessage(from, "sender-0", namespace, json.toString()).encode()) }.flush()
    }

    private companion object {
        const val MEDIA = "urn:x-cast:com.google.cast.media"

        /** Con un certificado propio, como los de verdad. */
        val tls: SSLContext by lazy {
            val file = File.createTempFile("cast", ".p12").apply { delete() }
            val keytool = File(System.getProperty("java.home"), "bin/keytool").path
            val process = ProcessBuilder(
                keytool, "-genkeypair", "-alias", "cast", "-keyalg", "RSA", "-dname", "CN=cast", "-storetype", "PKCS12",
                "-keystore", file.path, "-storepass", "password", "-validity", "2"
            ).redirectErrorStream(true).start()
            val text = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { text }
            val store = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, "password".toCharArray()) } }
            file.delete()
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "password".toCharArray()) }
            SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        }
    }
}
