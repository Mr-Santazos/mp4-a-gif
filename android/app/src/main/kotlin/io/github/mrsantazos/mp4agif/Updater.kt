package io.github.mrsantazos.mp4agif

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** Busca versiones nuevas en GitHub Releases, las descarga y abre el instalador de Android. */
class Updater(private val activity: Activity) {
    private class Release(val version: String, val url: String, val size: Long)

    val current: String = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName ?: "0"

    @Volatile var state = state("idle")
        private set
    @Volatile private var release: Release? = null
    private val worker = Executors.newSingleThreadExecutor()
    private val folder = File(activity.cacheDir, "update")

    fun check() {
        state = state("checking")
        worker.execute {
            state = try {
                release = latest()
                release?.let { state("available", it) } ?: state("latest")
            } catch (e: Exception) {
                Log.w(TAG, "buscar", e)
                failed("No se ha podido buscar. Comprueba tu conexión.")
            }
        }
    }

    fun install() {
        val r = release ?: return
        state = state("downloading", r)
        worker.execute {
            state = try {
                val apk = File(folder, "mp4-a-gif-${r.version}.apk")
                if (apk.length() != r.size) download(r, apk)
                open(apk)
                state("ready", r)
            } catch (e: Exception) {
                Log.e(TAG, "instalar", e)
                failed("No se ha podido descargar la actualización. Vuelve a intentarlo.")
            }
        }
    }

    fun close() = worker.shutdownNow()

    /** La última versión publicada, o null si ya está instalada. */
    private fun latest(): Release? {
        val connection = connect(RELEASES)
        // 404: todavía no se ha publicado ninguna
        if (connection.responseCode == HttpURLConnection.HTTP_NOT_FOUND) return null
        val json = JSONObject(connection.inputStream.use { it.reader().readText() })
        val version = json.getString("tag_name").removePrefix("v")
        if (!isNewer(version, current)) return null
        val assets = json.getJSONArray("assets")
        val files = (0 until assets.length()).map(assets::getJSONObject)
        // SUPPORTED_ABIS va de la más a la menos adecuada para este móvil
        return Build.SUPPORTED_ABIS.firstNotNullOfOrNull { abi ->
            files.firstOrNull { it.getString("name").endsWith("-$abi.apk") }
        }?.let { Release(version, it.getString("browser_download_url"), it.getLong("size")) }
    }

    private fun download(r: Release, apk: File) {
        folder.deleteRecursively()
        folder.mkdirs()
        val part = File(folder, "part")
        connect(r.url).inputStream.use { input ->
            part.outputStream().use { output ->
                val buffer = ByteArray(1 shl 16)
                var done = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    output.write(buffer, 0, n)
                    done += n
                    state = state("downloading", r, (done * 100 / r.size).toInt())
                }
            }
        }
        if (part.length() != r.size || !part.renameTo(apk)) throw IOException("descarga incompleta")
    }

    /** Android comprueba que la firma es la misma que la de la app instalada antes de actualizar. */
    private fun open(apk: File) {
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.files", apk)
        activity.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        )
    }

    private fun connect(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 30_000
    }

    companion object {
        private const val TAG = "Updater"
        private const val RELEASES = "https://api.github.com/repos/mr-santazos/mp4-a-gif/releases/latest"

        fun isNewer(version: String, current: String): Boolean {
            val (a, b) = listOf(version, current).map { v -> v.split(".").map { it.toIntOrNull() ?: 0 } }
            for (i in 0 until maxOf(a.size, b.size)) {
                val difference = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
                if (difference != 0) return difference > 0
            }
            return false
        }

        private fun state(status: String, release: Release? = null, progress: Int = 0) = JSONObject()
            .put("status", status).put("version", release?.version).put("progress", progress).toString()

        private fun failed(message: String) = JSONObject().put("status", "error").put("error", message).toString()
    }
}
