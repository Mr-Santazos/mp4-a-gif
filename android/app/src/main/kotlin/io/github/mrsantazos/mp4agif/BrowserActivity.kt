package io.github.mrsantazos.mp4agif

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Message
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

/**
 * Navegador para las webs que piden iniciar sesión o que solo cargan el vídeo al pulsar «play».
 * Apunta los vídeos que pide la página y los devuelve a [MainActivity]. Con [PHOTOS], en vez de eso recopila en [Photos]
 * las fotos de todas las páginas por las que se pase. Las webs no tienen acceso a nada de la app.
 */
class BrowserActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var address: TextView
    private lateinit var button: Button
    private val media = MediaRequests()
    private var photos: PhotoCollector? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.setSupportMultipleWindows(true) // para poder bloquear las ventanas emergentes
        web.webViewClient = Client()
        web.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView, dialog: Boolean, gesture: Boolean, result: Message): Boolean {
                // muchas galerías abren cada foto en otra ventana: aquí se abre en esta
                if (photos != null && gesture) view.requestFocusNodeHref(Handler(mainLooper) {
                    it.data.getString("url")?.takeIf { url -> url.startsWith("http") }?.let(view::loadUrl)
                    true
                }.obtainMessage())
                return false
            }
        }
        if (intent.getBooleanExtra(PHOTOS, false)) photos = PhotoCollector(web, scroll = false) { _, _ -> showCount() }

        val padding = (12 * resources.displayMetrics.density).toInt()
        address = TextView(this).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(padding, 0, padding, 0)
            setTextColor(Color.LTGRAY)
        }
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(address, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(Button(this@BrowserActivity).apply {
                text = getString(R.string.close)
                isAllCaps = false
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { finish() }
            })
        }
        val hint = TextView(this).apply {
            text = getString(if (photos != null) R.string.photos_hint else R.string.browser_hint)
            setPadding(padding, padding / 2, padding, 0)
        }
        button = Button(this).apply {
            background = GradientDrawable().apply {
                setColor(getColor(R.color.ivory))
                cornerRadius = padding * 1.2f
            }
            setTextColor(getColor(R.color.black))
            textSize = 17f
            isAllCaps = false
            setOnClickListener { if (photos != null) finish() else useThisPage() }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar)
            addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(hint)
            addView(button, LinearLayout.LayoutParams(MATCH_PARENT, padding * 14 / 3).apply {
                setMargins(padding, padding, padding, padding)
            })
            keepClearOfBars()
        })
        showCount()
        web.loadUrl(intent.getStringExtra(URL)!!)
        photos?.start()
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onDestroy() {
        photos?.stop()
        (web.parent as LinearLayout).removeView(web)
        web.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else finish()
    }

    private fun showCount() {
        if (photos != null) {
            val n = Photos.list.count()
            button.text = if (n == 0) getString(R.string.photos_back) else resources.getQuantityString(R.plurals.use_photos, n, n)
            return
        }
        val n = media.list().size
        button.text = if (n == 0) getString(R.string.use_page) else resources.getQuantityString(R.plurals.use_videos, n, n)
    }

    private fun useThisPage() {
        val found = JSONArray(media.list().map { JSONObject().put("url", it.url).put("referer", it.referer) })
        val page = JSONObject().put("url", web.url ?: intent.getStringExtra(URL)).put("title", web.title)
            .put("agent", web.settings.userAgentString).put("media", found)
        setResult(RESULT_OK, Intent().putExtra(PAGE, page.toString()))
        finish()
    }

    private inner class Client : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            photos?.request(request)
            if (photos == null && request.method == "GET" && media.add(request.url.toString(), request.requestHeaders)) {
                runOnUiThread(::showCount)
            }
            return null
        }

        override fun onPageStarted(view: WebView, url: String, icon: Bitmap?) {
            media.clear()
            photos?.pageStarted(url)
            showCount()
            address.text = url
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            address.text = url
        }

        // las webs intentan abrir su propia app (instagram://, intent://): se quedan aquí
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
            request.url.scheme != "https" && request.url.scheme != "http"

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            finish()
            return true
        }
    }

    companion object {
        const val URL = "url"
        const val PAGE = "page"
        const val PHOTOS = "photos"
    }
}
