package io.github.mrsantazos.mp4agif

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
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
 * Apunta los vídeos que pide la página y los devuelve a [MainActivity]. Las webs no tienen acceso a nada de la app.
 */
class BrowserActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var address: TextView
    private lateinit var button: Button
    private val media = MediaRequests()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.setSupportMultipleWindows(true) // para poder bloquear las ventanas emergentes
        web.webViewClient = Client()
        web.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView, dialog: Boolean, gesture: Boolean, result: Message) = false
        }

        val padding = (12 * resources.displayMetrics.density).toInt()
        address = TextView(this).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(padding, 0, padding, 0)
        }
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(address, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(Button(this@BrowserActivity).apply {
                text = getString(R.string.close)
                setOnClickListener { finish() }
            })
        }
        val hint = TextView(this).apply {
            text = getString(R.string.browser_hint)
            setPadding(padding, padding / 2, padding, 0)
        }
        button = Button(this).apply {
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.red))
            setTextColor(Color.WHITE)
            isAllCaps = false
            setOnClickListener { useThisPage() }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar)
            addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(hint)
            addView(button, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            keepClearOfBars()
        })
        showCount()
        web.loadUrl(intent.getStringExtra(URL)!!)
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onDestroy() {
        (web.parent as LinearLayout).removeView(web)
        web.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else finish()
    }

    private fun showCount() {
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
            if (request.method == "GET" && media.add(request.url.toString(), request.requestHeaders)) {
                runOnUiThread(::showCount)
            }
            return null
        }

        override fun onPageStarted(view: WebView, url: String, icon: Bitmap?) {
            media.clear()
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
    }
}
