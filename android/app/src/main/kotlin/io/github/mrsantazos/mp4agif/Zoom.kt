package io.github.mrsantazos.mp4agif

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * El trozo que se enseña de algo, como si se acercara la pantalla de la tele. scale: cuántas veces más grande.
 * x e y: el centro, de 0 a 1 en la imagen; cerca de un borde, se mueve lo justo para no salirse.
 */
data class Zoom(val scale: Double, val x: Double, val y: Double) {
    data class Area(val left: Int, val top: Int, val width: Int, val height: Int)

    val on get() = scale > 1.01

    /** Para distinguir en un nombre de archivo lo que se ha preparado con cada zoom. */
    val key get() = "z${(scale * 100).roundToInt()}-${(x * 1000).roundToInt()}-${(y * 1000).roundToInt()}"

    /** Lo que se ve de una imagen de ese tamaño. Con bandas negras, el zoom se las come antes de recortar por ese lado. */
    fun area(width: Int, height: Int): Area {
        val fit = minOf(SCREEN_W / width, SCREEN_H / height) * scale
        val w = minOf(width.toDouble(), SCREEN_W / fit).roundToInt().coerceIn(1, width)
        val h = minOf(height.toDouble(), SCREEN_H / fit).roundToInt().coerceIn(1, height)
        return Area((width * x - w / 2.0).roundToInt().coerceIn(0, width - w), (height * y - h / 2.0).roundToInt().coerceIn(0, height - h), w, h)
    }

    /** Lo mismo que [area], como filtro de ffmpeg: ahí el tamaño se sabe después de enderezar el vídeo. */
    fun filter(): String {
        val fit = "(min($SCREEN_W/iw\\,$SCREEN_H/ih)*${n(scale)})"
        return "crop=w='max(2\\,min(iw\\,$SCREEN_W/$fit))':h='max(2\\,min(ih\\,$SCREEN_H/$fit))'" +
            ":x='clip(iw*${n(x)}-ow/2\\,0\\,iw-ow)':y='clip(ih*${n(y)}-oh/2\\,0\\,ih-oh)'"
    }

    private fun n(value: Double) = String.format(Locale.ROOT, "%.4f", value)

    companion object {
        val NONE = Zoom(1.0, 0.5, 0.5)
        private const val SCREEN_W = 1920.0
        private const val SCREEN_H = 1080.0
        private const val MAX = 5.0

        fun of(scale: Double, x: Double, y: Double) =
            Zoom(scale.coerceIn(1.0, MAX), x.coerceIn(0.0, 1.0), y.coerceIn(0.0, 1.0)).takeIf { it.on } ?: NONE
    }
}

/** Cómo se enseña algo: con qué zoom, y a qué velocidad si se mueve. */
data class Look(val zoom: Zoom, val speed: Double) {
    val on get() = zoom.on || fast
    /** No va a la velocidad normal. */
    val fast get() = abs(speed - 1) > 0.001
    val key get() = "${zoom.key}-s${(speed * 100).roundToInt()}"

    companion object {
        val PLAIN = Look(Zoom.NONE, 1.0)
        /** Los mismos límites que en el conversor. */
        fun speed(value: Double) = value.coerceIn(0.1, 10.0)
    }
}
