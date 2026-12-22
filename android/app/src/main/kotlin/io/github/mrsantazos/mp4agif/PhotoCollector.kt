package io.github.mrsantazos.mp4agif

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject

/**
 * Apunta en [Photos.list] las fotos de la web que tiene abierta un WebView, mientras se navega por ella.
 * Mira la página cada poco, porque muchas webs quitan las fotos que ya han pasado.
 * scroll: baja por la página, para que se carguen todas. onLook: cuántas veces seguidas no ha pasado nada, y si ha cargado.
 */
class PhotoCollector(
    private val web: WebView,
    private val scroll: Boolean,
    private val onLook: (still: Int, ready: Boolean) -> Unit
) {
    private val script = web.context.assets.open("photos.js").use { it.readBytes().decodeToString() }.trim()
    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private var asked = 0L
    // shouldInterceptRequest llega desde otro hilo, donde no se puede leer web.url
    @Volatile private var page = ""

    fun start() {
        running = true
        look()
    }

    fun stop() {
        running = false
        handler.removeCallbacksAndMessages(null)
    }

    fun pageStarted(url: String) {
        page = url
    }

    fun request(request: WebResourceRequest) {
        if (request.method == "GET" && !request.isForMainFrame) {
            Photos.list.addRequest(request.url.toString(), request.requestHeaders, page)
        }
    }

    private fun look() {
        if (!running) return
        handler.postDelayed(::look, if (scroll) SCROLL_MS else BROWSE_MS)
        val now = SystemClock.elapsedRealtime()
        // una página ocupada tarda en contestar, y al cambiar de página puede no hacerlo
        if (asked > 0 && now - asked < ANSWER_MS) return
        asked = now
        val url = web.url.orEmpty()
        if (url.isNotEmpty()) page = url
        web.evaluateJavascript("$script($scroll)") { answer ->
            if (asked == now) asked = 0
            if (running) read(answer, url)
        }
    }

    private fun read(answer: String?, url: String) {
        // lo escribe la web: puede traer cualquier cosa
        val result = runCatching { JSONObject(answer.orEmpty()) }.getOrNull() ?: return
        try {
            val photos = result.getJSONArray("photos")
            for (i in 0 until photos.length()) {
                val photo = photos.getJSONObject(i)
                Photos.list.add(
                    strings(photo.getJSONArray("urls")), strings(photo.getJSONArray("other")),
                    if (photo.isNull("thumb")) null else photo.getString("thumb"),
                    photo.getInt("w"), photo.getInt("h"), url
                )
            }
            onLook(result.getInt("still"), result.getBoolean("ready"))
        } catch (e: org.json.JSONException) {
            Log.w("PhotoCollector", "respuesta", e)
        }
    }

    private fun strings(list: JSONArray) =
        (0 until list.length()).map(list::getString).filter { it.startsWith("http") || it.startsWith("data:image/") }

    private companion object {
        const val SCROLL_MS = 600L
        const val BROWSE_MS = 1000L
        const val ANSWER_MS = 5000L
    }
}
