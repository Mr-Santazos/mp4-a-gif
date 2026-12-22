package io.github.mrsantazos.mp4agif

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

/**
 * Busca las fotos de un enlace: lo abre en un navegador que queda tapado por la propia app y baja hasta el final.
 * Usa las mismas sesiones que [BrowserActivity]. Sus métodos se llaman desde el hilo de la interfaz, salvo [prepare] y [state].
 */
class PhotoSearch(private val activity: Activity, private val root: ViewGroup) {
    private var web: WebView? = null
    private var collector: PhotoCollector? = null
    private var started = 0L
    private var failure: String? = null

    @Volatile var state = state("idle")
        private set

    fun prepare() {
        state = state("searching")
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun start(url: String) {
        close()
        Photos.clear()
        failure = null
        started = SystemClock.elapsedRealtime()
        val view = WebView(activity)
        web = view
        view.settings.javaScriptEnabled = true
        view.settings.domStorageEnabled = true
        view.isFocusable = false
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        view.webViewClient = Client()
        // detrás de la app, pero a su tamaño: si no se dibujara, las webs no cargarían las fotos
        root.addView(view, 0, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        collector = PhotoCollector(view, scroll = true, ::looked)
        view.loadUrl(url)
        collector?.start()
    }

    /** Termina con lo que haya encontrado. */
    fun finish(limit: Boolean = false) {
        if (web == null) return
        close()
        Photos.measure()
        val error = if (Photos.list.list().isEmpty()) failure else null
        state = if (error != null) state("error", error) else state(if (limit) "limit" else "done")
    }

    fun close() {
        collector?.stop()
        collector = null
        web?.let {
            root.removeView(it)
            it.destroy()
        }
        web = null
    }

    private fun looked(still: Int, ready: Boolean) {
        val seconds = (SystemClock.elapsedRealtime() - started) / 1000
        // las webs que se montan solas tardan un poco más en enseñar algo
        val enough = if (Photos.list.count() > 0) 5 else 12
        if (seconds >= MAX_SECONDS) finish(limit = true)
        else if (still >= enough && (ready || seconds > 25)) finish()
    }

    private inner class Client : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            collector?.request(request)
            return null
        }

        override fun onPageStarted(view: WebView, url: String, icon: Bitmap?) {
            collector?.pageStarted(url)
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
            request.url.scheme != "https" && request.url.scheme != "http"

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame || view !== web) return
            failure = "No se ha podido abrir esa web. Comprueba el enlace y tu conexión."
            view.post { finish() }
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (!request.isForMainFrame) return
            failure = when (response.statusCode) {
                404, 410 -> "Esa página no existe."
                429 -> "La web está limitando las visitas. Prueba más tarde."
                else -> "La web no deja ver esa página (error ${response.statusCode}). Prueba con «Abrir la página»."
            }
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (view === web) {
                failure = "Esa web ha agotado la memoria. Prueba con «Abrir la página»."
                finish()
            }
            return true
        }
    }

    private companion object {
        const val MAX_SECONDS = 120

        fun state(status: String, error: String? = null) =
            JSONObject().put("status", status).put("error", error ?: JSONObject.NULL)
    }
}
