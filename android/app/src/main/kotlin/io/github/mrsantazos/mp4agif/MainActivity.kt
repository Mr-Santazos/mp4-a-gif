package io.github.mrsantazos.mp4agif

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.WebViewAssetLoader
import java.util.concurrent.atomic.AtomicReference

/** La app web (index.html) dentro de un WebView, con lo que un navegador no puede hacer: extraer vídeos y guardar en la galería. */
class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var extractor: Extractor
    private lateinit var gallery: Gallery
    private lateinit var updater: Updater
    private val sharedLink = AtomicReference<String>()
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // convertir puede tardar minutos, y con la pantalla apagada Android frena la app
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        extractor = Extractor(applicationContext)
        gallery = Gallery(contentResolver)
        updater = Updater(this)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.addJavascriptInterface(Bridge(), "Android")
        web.webViewClient = Client()
        web.webChromeClient = Chrome()

        val root = FrameLayout(this)
        root.addView(web)
        root.setOnApplyWindowInsetsListener(::keepClearOfBars)
        setContentView(root)
        if (savedInstanceState == null) readSharedLink(intent)
        web.loadUrl(HOME)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        readSharedLink(intent)
        web.evaluateJavascript("window.takeSharedLink&&takeSharedLink()", null)
    }

    override fun onDestroy() {
        extractor.close()
        updater.close()
        (web.parent as ViewGroup).removeView(web)
        web.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // sale de la pantalla completa de la página; si no la hay, deja la app detrás sin perder el vídeo
        web.evaluateJavascript(
            "(()=>{const b=document.querySelector('.fsw.fs .fsx');if(b)b.click();return !!b})()"
        ) { if (it != "true") moveTaskToBack(true) }
    }

    private fun readSharedLink(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        Regex("https?://\\S+").find(text)?.let { sharedLink.set(it.value) }
    }

    private fun keepClearOfBars(view: View, insets: WindowInsets): WindowInsets {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val i = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
            )
            view.setPadding(i.left, i.top, i.right, i.bottom)
            return WindowInsets.CONSUMED
        }
        return view.onApplyWindowInsets(insets)
    }

    private inner class Client : WebViewClient() {
        private val assets = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this@MainActivity))
            .addPathHandler("/video/") { id -> extractor.open(id) }
            .build()

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            assets.shouldInterceptRequest(request.url)

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            // solo la propia app se abre aquí dentro: así ninguna web llega a Bridge
            if (request.url.host == WebViewAssetLoader.DEFAULT_DOMAIN) return false
            try {
                startActivity(Intent(Intent.ACTION_VIEW, request.url))
            } catch (_: ActivityNotFoundException) {
            }
            return true
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            // se ha quedado sin memoria: vuelve a empezar en vez de cerrarse
            recreate()
            return true
        }
    }

    private inner class Chrome : WebChromeClient() {
        override fun onShowFileChooser(
            view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams
        ): Boolean {
            fileCallback?.onReceiveValue(null)
            fileCallback = callback
            val pick = Intent(Intent.ACTION_GET_CONTENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("video/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
            try {
                startActivityForResult(pick, PICK_VIDEOS)
            } catch (_: ActivityNotFoundException) {
                fileCallback = null
                return false
            }
            return true
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != PICK_VIDEOS) return super.onActivityResult(requestCode, resultCode, data)
        val clip = data?.clipData
        val uris = when {
            resultCode != RESULT_OK || data == null -> null
            clip != null -> Array(clip.itemCount) { clip.getItemAt(it).uri }
            else -> data.data?.let { arrayOf(it) }
        }
        fileCallback?.onReceiveValue(uris)
        fileCallback = null
    }

    /** Lo que index.html ve como window.Android. */
    @Suppress("unused")
    private inner class Bridge {
        @JavascriptInterface fun start(url: String) = extractor.start(url)
        @JavascriptInterface fun state(id: String) = extractor.state(id)
        @JavascriptInterface fun pick(id: String, item: Int, height: Int) = extractor.pick(id, item, height)
        @JavascriptInterface fun cancel(id: String) = extractor.cancel(id)
        @JavascriptInterface fun takeSharedLink(): String? = sharedLink.getAndSet(null)
        @JavascriptInterface fun saveOriginal(id: String, name: String) =
            extractor.file(id)?.let { gallery.save(it, name, Extractor.typeOf(it)) } ?: false
        @JavascriptInterface fun version() = updater.current
        @JavascriptInterface fun updateState() = updater.state
        @JavascriptInterface fun updateInstall() = updater.install()
        @JavascriptInterface fun updateCheck() {
            updater.check()
            extractor.update()
        }
        @JavascriptInterface fun saveBegin(name: String, type: String) = gallery.begin(name, type)
        @JavascriptInterface fun saveChunk(id: String, base64: String) = gallery.write(id, base64)
        @JavascriptInterface fun saveEnd(id: String, ok: Boolean) = gallery.end(id, ok)
    }

    private companion object {
        const val HOME = "https://${WebViewAssetLoader.DEFAULT_DOMAIN}/assets/index.html"
        const val PICK_VIDEOS = 1
    }
}
