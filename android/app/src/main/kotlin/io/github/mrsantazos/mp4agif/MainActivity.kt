package io.github.mrsantazos.mp4agif

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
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
import android.widget.Toast
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** La app web (index.html) dentro de un WebView, con lo que un navegador no puede hacer: extraer vídeos, convertirlos sin límite de memoria y guardar en la galería. */
class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var extractor: Extractor
    private lateinit var converter: Converter
    private lateinit var gallery: Gallery
    private lateinit var gifs: Gifs
    private lateinit var updater: Updater
    private lateinit var photoSearch: PhotoSearch
    private val sharedLink = AtomicReference<String>()
    private val pickedFiles = AtomicReference("[]")
    private val browsedPage = AtomicReference<String>()
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // convertir puede tardar minutos, y con la pantalla apagada Android frena la app
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        extractor = Extractor(applicationContext)
        converter = Converter(applicationContext, extractor::file)
        gallery = Gallery(contentResolver)
        gifs = Gifs(applicationContext)
        updater = Updater(this)
        web = WebView(this)
        web.setBackgroundColor(getColor(R.color.black)) // sin destello blanco al abrir
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.addJavascriptInterface(Bridge(), "Android")
        web.webViewClient = Client()
        web.webChromeClient = Chrome()

        val root = FrameLayout(this)
        root.addView(web)
        root.keepClearOfBars()
        Photos.init(this)
        Cast.init(this)
        photoSearch = PhotoSearch(this, root)
        setContentView(root)
        if (savedInstanceState == null) readSharedLink(intent)
        web.loadUrl(HOME)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        readSharedLink(intent)
        web.evaluateJavascript("window.takeSharedLink&&takeSharedLink()", null)
    }

    override fun onStart() {
        super.onStart()
        BackgroundWork.appVisible = true
    }

    override fun onStop() {
        BackgroundWork.appVisible = false
        Cast.search(false)
        super.onStop()
    }

    override fun onDestroy() {
        converter.close()
        extractor.close()
        gifs.close()
        updater.close()
        photoSearch.close()
        (web.parent as ViewGroup).removeView(web)
        web.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // sale de la pantalla completa o de «Fotos»; si no hay de dónde salir, deja la app detrás sin perder el vídeo
        web.evaluateJavascript("!!(window.goBack&&goBack())") { if (it != "true") moveTaskToBack(true) }
    }

    private fun readSharedLink(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        Regex("https?://\\S+").find(text)?.let { sharedLink.set(it.value) }
    }

    private inner class Client : WebViewClient() {
        private val assets = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this@MainActivity))
            .addPathHandler("/video/") { id -> extractor.file(id)?.let(::serve) }
            .addPathHandler("/result/") { id -> converter.file(id)?.let(::serve) }
            .addPathHandler("/photo/") { id -> Photos.thumb(id) }
            .addPathHandler("/gif/") { id -> gifs.thumb(id)?.let(::serve) }
            .addPathHandler("/cast/") { id -> Cast.thumb(id) }
            .addPathHandler("/preview/") { id -> converter.previewFile(id)?.let(::serve) }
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
        if (requestCode == BROWSE) {
            browsedPage.set(data?.getStringExtra(BrowserActivity.PAGE) ?: return)
            web.evaluateJavascript("window.takeBrowsedPage&&takeBrowsedPage()", null)
            return
        }
        if (requestCode == BROWSE_PHOTOS) {
            Photos.measure()
            web.evaluateJavascript("window.followPhotos&&followPhotos()", null)
            return
        }
        if (requestCode == PICK_CAST) {
            if (resultCode == RESULT_OK && data != null) Cast.addPicked(urisOf(data))
            return
        }
        if (requestCode == PICK_GIFS) {
            if (resultCode == RESULT_OK && data != null) gifs.add(urisOf(data))
            web.evaluateJavascript("window.followGifs&&followGifs()", null)
            return
        }
        if (requestCode != PICK_VIDEOS) return super.onActivityResult(requestCode, resultCode, data)
        val uris = data?.takeIf { resultCode == RESULT_OK }?.let(::urisOf)?.takeIf { it.isNotEmpty() }?.toTypedArray()
        // antes de avisar a la página, que los pide en cuanto recibe los archivos
        pickedFiles.set(converter.register(uris.orEmpty().toList()))
        fileCallback?.onReceiveValue(uris)
        fileCallback = null
    }

    private fun pickDocuments(type: String, request: Int, more: Intent.() -> Unit = {}) {
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(type)
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true).apply(more)
        try {
            @Suppress("DEPRECATION") startActivityForResult(pick, request)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(applicationContext, R.string.no_picker, Toast.LENGTH_LONG).show()
        }
    }

    private fun urisOf(data: Intent): List<Uri> {
        val clip = data.clipData ?: return listOfNotNull(data.data)
        return (0 until clip.itemCount).map { clip.getItemAt(it).uri }
    }

    /** Lo que index.html ve como window.Android. */
    @Suppress("unused")
    private inner class Bridge {
        /** page: lo que devuelve [takeBrowsedPage], o una cadena vacía si el enlace se ha pegado. */
        @JavascriptInterface fun start(url: String, page: String) = extractor.start(url, page)
        @JavascriptInterface fun takeBrowsedPage(): String? = browsedPage.getAndSet(null)
        @JavascriptInterface fun clearSessions() = Cookies.clear()
        @JavascriptInterface fun browse(url: String) = runOnUiThread {
            val intent = Intent(this@MainActivity, BrowserActivity::class.java).putExtra(BrowserActivity.URL, url)
            @Suppress("DEPRECATION") startActivityForResult(intent, BROWSE)
        }
        @JavascriptInterface fun photosSearch(url: String) {
            // antes de volver a la página, que pregunta el estado enseguida
            photoSearch.prepare()
            runOnUiThread { photoSearch.start(url) }
        }
        @JavascriptInterface fun photosStop() = runOnUiThread { photoSearch.finish() }
        /** Abre la web para navegar. Las fotos se añaden a las que ya hubiera. */
        @JavascriptInterface fun photosBrowse(url: String) = runOnUiThread {
            photoSearch.finish()
            val intent = Intent(this@MainActivity, BrowserActivity::class.java)
                .putExtra(BrowserActivity.URL, url).putExtra(BrowserActivity.PHOTOS, true)
            @Suppress("DEPRECATION") startActivityForResult(intent, BROWSE_PHOTOS)
        }
        @JavascriptInterface fun photosState() = Photos.state(photoSearch.state)
        @JavascriptInterface fun photosList() = Photos.describe()
        @JavascriptInterface fun photosClear() = Photos.clear()
        /** ids: los de las fotos elegidas, en JSON. folder: el nombre de la carpeta, o vacío para usar el de la web. */
        @JavascriptInterface fun photosDownload(ids: String, folder: String) {
            runOnUiThread(::askForNotifications)
            Photos.download(JSONArray(ids).let { list -> (0 until list.length()).map(list::getInt) }, folder)
        }
        @JavascriptInterface fun photosCast(ids: String) =
            Photos.toCast(JSONArray(ids).let { list -> (0 until list.length()).map(list::getInt) })
        @JavascriptInterface fun photosCancel() = Photos.cancelDownload()
        @JavascriptInterface fun state(id: String) = extractor.state(id)
        @JavascriptInterface fun pick(id: String, item: Int, height: Int) = extractor.pick(id, item, height)
        /** items: las posiciones de los vídeos elegidos, en JSON. El avance se sigue con [state]. */
        @JavascriptInterface fun saveAll(id: String, items: String, height: Int) {
            runOnUiThread(::askForNotifications)
            val chosen = JSONArray(items).let { list -> (0 until list.length()).map(list::getInt) }
            extractor.saveAll(id, chosen, height, gallery::copyNow)
        }
        @JavascriptInterface fun cancel(id: String) = extractor.cancel(id)
        /** Busca teles en la red mientras se está viendo la lista. */
        @JavascriptInterface fun castSearch(on: Boolean) = Cast.search(on)
        @JavascriptInterface fun castState() = Cast.state()
        @JavascriptInterface fun castList() = Cast.describe()
        @JavascriptInterface fun castPick() = runOnUiThread {
            // con este selector, el permiso para leer los archivos dura lo que dure la lista
            pickDocuments("*/*", PICK_CAST) { putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*")) }
        }
        /** Elige GIF para «Fusión». Cuando vuelve, la página los pide con [gifsState]. */
        @JavascriptInterface fun gifsPick() = runOnUiThread { pickDocuments("image/gif", PICK_GIFS) }
        @JavascriptInterface fun gifsState() = gifs.state()
        @JavascriptInterface fun gifsRemove(id: String) = gifs.remove(id)
        /** ids: los de los GIF en el orden elegido, en JSON. El resultado se sigue como el de [convert]. */
        @JavascriptInterface fun gifsMerge(ids: String, width: Int, height: Int): String {
            runOnUiThread(::askForNotifications)
            return converter.merge(gifs.get(JSONArray(ids).let { list -> (0 until list.length()).map(list::getString) }), width, height)
        }
        /** Añade el vídeo extraído de un enlace, o el resultado de una conversión. */
        @JavascriptInterface fun castAdd(id: String, name: String) =
            (extractor.file(id) ?: converter.file(id))?.let { Cast.addFile(it, name) } ?: false
        @JavascriptInterface fun castPlay(device: String, item: String): Boolean {
            runOnUiThread(::askForNotifications)
            return Cast.play(device, item)
        }
        /** action: pause, resume, next, previous o stop. */
        @JavascriptInterface fun castControl(action: String) = Cast.control(action)
        @JavascriptInterface fun castSeek(time: Double) = Cast.player.seek(time)
        /** x e y: el centro de lo que se ve, de 0 a 1 en la imagen. */
        @JavascriptInterface fun castZoom(scale: Double, x: Double, y: Double) = Cast.player.zoom(Zoom.of(scale, x, y))
        @JavascriptInterface fun castVolume(level: Double) = Cast.player.setVolume(level)
        @JavascriptInterface fun castSpeed(speed: Double) = Cast.player.speed(speed)
        @JavascriptInterface fun castJump(seconds: Double) = Cast.player.jump(seconds)
        @JavascriptInterface fun castAllowLoud() = Cast.player.allowLoud()
        @JavascriptInterface fun castMove(id: String, by: Int) = Cast.player.move(id, by)
        @JavascriptInterface fun castRemove(id: String) = Cast.remove(id)
        @JavascriptInterface fun castClear() = Cast.clear()
        /** Devuelve el motivo si no se ha podido, o nada. */
        @JavascriptInterface fun castSaveList(name: String) = Cast.saveList(name).orEmpty()
        @JavascriptInterface fun castOpenList(id: String) = Cast.openList(id)
        @JavascriptInterface fun castDeleteList(id: String) = Cast.deleteList(id)
        @JavascriptInterface fun castOptions(seconds: Int, repeat: Boolean) = Cast.options(seconds, repeat)
        @JavascriptInterface fun takeSharedLink(): String? = sharedLink.getAndSet(null)
        @JavascriptInterface fun saveOriginal(id: String, name: String) = copy(extractor.file(id), name)
        @JavascriptInterface fun saveResult(id: String, name: String) = copy(converter.file(id), name)
        @JavascriptInterface fun saveState(copy: String) = gallery.copyState(copy)
        /** Abre en la galería una copia ya guardada. */
        @JavascriptInterface fun openSaved(copy: String) = runOnUiThread {
            val uri = gallery.savedUri(copy) ?: return@runOnUiThread
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, contentResolver.getType(uri))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                startActivity(view)
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(applicationContext, R.string.no_viewer, Toast.LENGTH_LONG).show()
            }
        }
        /** Los últimos vídeos elegidos en el móvil: [{id, size}]. */
        @JavascriptInterface fun pickedFiles() = pickedFiles.get()
        @JavascriptInterface fun forgetFile(id: String) = converter.forget(id)
        @JavascriptInterface fun convert(spec: String): String {
            runOnUiThread(::askForNotifications)
            return converter.start(spec)
        }
        @JavascriptInterface fun convertState(id: String) = converter.state(id)
        @JavascriptInterface fun previewStart(id: String) = converter.startPreview(id)
        @JavascriptInterface fun previewState(id: String) = converter.previewState(id)
        @JavascriptInterface fun convertCancel(id: String) = converter.cancel(id)
        @JavascriptInterface fun fullScreen(on: Boolean) = runOnUiThread { showFullScreen(on) }
        @JavascriptInterface fun version() = updater.current
        @JavascriptInterface fun updateState() = updater.state
        @JavascriptInterface fun updateInstall() = updater.install()
        @JavascriptInterface fun updateCheck() {
            updater.check()
            extractor.update()
        }
        @JavascriptInterface fun saveBegin(name: String, type: String) = gallery.begin(name, type)
        @JavascriptInterface fun saveChunk(id: String, base64: String) = gallery.write(id, base64)
        @JavascriptInterface fun saveEnd(id: String, ok: Boolean) = gallery.end(id, ok).also { if (it) showSaved() }

        private fun copy(file: File?, name: String) = file?.let { gallery.startCopy(it, name, ::showSaved) }.orEmpty()
    }

    private fun showSaved() = runOnUiThread { Toast.makeText(applicationContext, R.string.saved, Toast.LENGTH_LONG).show() }

    private fun showFullScreen(on: Boolean) {
        if (Build.VERSION.SDK_INT < 30) return
        val controller = window.insetsController ?: return
        controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (on) controller.hide(WindowInsets.Type.systemBars()) else controller.show(WindowInsets.Type.systemBars())
    }

    /** Para enseñar el avance al cambiar de aplicación. Sin ese permiso, la conversión sigue igual. */
    private fun askForNotifications() {
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(permission), NOTIFICATIONS)
        }
    }

    private companion object {
        const val HOME = "https://${WebViewAssetLoader.DEFAULT_DOMAIN}/assets/index.html"
        const val PICK_VIDEOS = 1
        const val BROWSE = 2
        const val NOTIFICATIONS = 3
        const val BROWSE_PHOTOS = 4
        const val PICK_CAST = 5
        const val PICK_GIFS = 6
    }
}
