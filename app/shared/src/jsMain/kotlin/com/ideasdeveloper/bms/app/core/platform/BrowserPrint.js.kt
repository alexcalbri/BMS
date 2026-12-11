package com.ideasdeveloper.bms.app.core.platform

import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.HTMLIFrameElement

// Imprime en un iframe oculto para que la página de la app no cambie; el iframe se quita después.
actual fun printHtml(html: String): Boolean {
    val body = document.body ?: return false
    val frame = document.createElement("iframe") as HTMLIFrameElement
    frame.style.position = "fixed"
    frame.style.width = "0"
    frame.style.height = "0"
    frame.style.border = "0"
    frame.style.visibility = "hidden"
    frame.setAttribute("aria-hidden", "true")
    frame.onload = {
        val target = frame.contentWindow
        if (target != null) {
            target.focus()
            target.print()
        }
        // Margen amplio: el diálogo puede seguir abierto cuando el navegador vuelve de print().
        window.setTimeout({ frame.remove() }, 120_000)
        null
    }
    frame.srcdoc = html
    body.appendChild(frame)
    return true
}

actual val supportsBrowserPrint: Boolean = true
