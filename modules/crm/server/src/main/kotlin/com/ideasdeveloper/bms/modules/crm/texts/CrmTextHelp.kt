package com.ideasdeveloper.bms.modules.crm.texts

import com.ideasdeveloper.bms.server.i18n.TextOriginal
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiField

/**
 * Lo que la ficha del lead dice del texto libre que se guardo en espanol (TRADUCCION_DATOS_DISENO.md, fase 4): el estado va en la ayuda
 * del campo y el original en un campo aparte de solo lectura. `ya_es` y `dudoso` no muestran nada (seria ruido en "Gracias!", "OK").
 * El campo de solo lectura no se guarda: el formulario lee solo las claves que conoce, asi que enviarlo nunca cambia el texto.
 */
object CrmTextHelp {
    /** Claves de los campos con el original; el punto evita choque con las claves propias. */
    const val MessageOriginal = "message.original"
    const val DetailsOriginal = "details.original"

    /** Valor del campo del original para el formulario: el texto original, o null si no se muestra. */
    fun originalValue(entry: TextOriginal?): String? = entry?.takeIf { shows(it) }?.o

    private fun shows(entry: TextOriginal): Boolean = entry.s in ShownWithOriginal && !entry.o.isNullOrBlank()

    /** Ayuda del campo segun el estado de [entry], seguida de [base] (la ayuda propia del campo). */
    fun help(entry: TextOriginal?, base: String = ""): String {
        val state = status(entry)
        return listOf(state, base).filter { it.isNotEmpty() }.joinToString(" ")
    }

    private fun status(entry: TextOriginal?): String {
        entry ?: return ""
        return when (entry.s) {
            "traducido" -> tr("Traducido automaticamente del {0}. El original esta debajo.", languageName(entry.l))
            "corregido" -> tr("Corregido por una persona despues de traducirlo del {0}. El original esta debajo.", languageName(entry.l))
            "sin_traductor" -> tr("Escrito en {0}: se traducira al espanol cuando haya un traductor en Integraciones > Traduccion.", languageName(entry.l))
            "fallido" -> tr("No se pudo traducir automaticamente; se dejo como se escribio.")
            else -> ""
        }
    }

    /** Campo de solo lectura [key] con el original, solo para `traducido` y `corregido` con un original no vacio. */
    fun originalField(key: String, label: String, entry: TextOriginal?, section: String): UiField? {
        if (entry == null || !shows(entry)) return null
        return UiField(key, label, type = "textarea", readOnly = true, section = section)
    }

    /** Nombre del idioma de origen en el idioma del lector; otro idioma se muestra con su codigo. */
    private fun languageName(code: String?): String = when (code) {
        "en" -> tr("ingles")
        "pt" -> tr("portugues")
        "fr" -> tr("frances")
        "de" -> tr("aleman")
        "it" -> tr("italiano")
        "es" -> tr("espanol")
        null, "" -> tr("otro idioma")
        else -> code
    }

    private val ShownWithOriginal = setOf("traducido", "corregido")
}
