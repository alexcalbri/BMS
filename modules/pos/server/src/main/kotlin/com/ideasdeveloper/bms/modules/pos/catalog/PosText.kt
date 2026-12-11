// Texto de una sola linea del Punto de venta: nombres, nombre corto, SKU y estaciones no admiten caracteres de control (saltos de linea, tabuladores, etc.).

package com.ideasdeveloper.bms.modules.pos.catalog

import com.ideasdeveloper.bms.modules.pos.api.PosValidationException
import com.ideasdeveloper.bms.server.i18n.tr

internal object PosText {
    private val Control = Regex("\\p{Cntrl}")

    /** [text] ya recortado; rechaza si trae algun caracter de control. */
    fun singleLine(text: String): String {
        if (Control.containsMatchIn(text)) throw PosValidationException(tr("El texto no admite saltos de linea ni caracteres de control."))
        return text
    }
}
