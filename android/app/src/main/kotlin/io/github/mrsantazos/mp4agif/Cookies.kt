package io.github.mrsantazos.mp4agif

import android.net.Uri
import android.webkit.CookieManager

/** Las sesiones que la persona ha abierto en [BrowserActivity], en el formato de archivo que lee yt-dlp. */
object Cookies {
    /** El contenido del archivo, solo con las cookies de esas direcciones, o null si no hay ninguna. */
    fun forUrls(urls: List<String>): String? {
        val lines = urls.mapNotNull { Uri.parse(it).host?.lowercase() }
            .flatMap { if (it.endsWith("twitter.com")) listOf(it, "x.com") else listOf(it) }
            // con la sesión iniciada, YouTube pone más trabas que sin ella
            .filterNot { it == "youtu.be" || it.endsWith("youtube.com") }
            .distinct()
            .flatMap { host -> lines(host, CookieManager.getInstance().getCookie("https://$host/")) }
        return if (lines.isEmpty()) null else "# Netscape HTTP Cookie File\n" + lines.joinToString("\n") + "\n"
    }

    fun lines(host: String, cookies: String?): List<String> {
        // Android no dice de qué dominio es cada cookie: se usa el de la web sin el prefijo habitual
        val domain = "." + host.removePrefix("www.").removePrefix("mobile.").removePrefix("m.")
        return cookies.orEmpty().split(";").map { it.trim() }
            .filter { '=' in it && '\t' !in it && !it.startsWith("=") }
            .map { "$domain\tTRUE\t/\tTRUE\t0\t${it.substringBefore('=')}\t${it.substringAfter('=')}" }
    }

    fun clear() {
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
    }
}
