package com.ideasdeveloper.bms.app.core.platform

// Solo la web tiene el diálogo del navegador.
actual fun printHtml(html: String): Boolean = false

actual val supportsBrowserPrint: Boolean = false
