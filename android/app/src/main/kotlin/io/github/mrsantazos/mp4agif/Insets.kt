package io.github.mrsantazos.mp4agif

import android.os.Build
import android.view.View
import android.view.WindowInsets

/** Deja libres las barras del sistema, la cámara y el teclado. */
fun View.keepClearOfBars() = setOnApplyWindowInsetsListener { view, insets ->
    if (Build.VERSION.SDK_INT >= 30) {
        val i = insets.getInsets(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
        )
        view.setPadding(i.left, i.top, i.right, i.bottom)
        WindowInsets.CONSUMED
    } else {
        view.onApplyWindowInsets(insets)
    }
}
