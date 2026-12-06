package com.ideasdeveloper.bms.server.texts

import com.ideasdeveloper.bms.server.i18n.I18n
import com.ideasdeveloper.bms.server.i18n.TextOriginal
import com.ideasdeveloper.bms.server.i18n.TextOriginals
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiField

/**
 * What a form says of the free text that was saved in Spanish (TRADUCCION_DATOS_DISENO.md, fase 4): the state goes in the help of the field and the
 * original in a read-only field of its own. `ya_es` and `dudoso` show nothing (it would be noise in "Gracias!", "OK"). The read-only field is not
 * saved: the form reads only the keys it knows, so sending it never changes the text.
 */
object RecordTextHelp {
    /** Key of the read-only field with the saved Spanish of [field], when the field shows something else to the reader (the original or its translation). */
    fun savedKey(field: String): String = "$field.saved"

    /** Key of the read-only field with the original of the client of [field]; the dot avoids a clash with the keys of the module. */
    fun originalKey(field: String): String = "$field.original"

    /**
     * Help of a field according to what it shows to the reader ([shown], null: the saved text): the original of the client or the Spanish translated
     * (the saved Spanish goes below, in [savedField]); while it is translated, a note; if it shows the saved text, the usual one ([help]).
     */
    fun helpFor(entry: TextOriginal?, shown: ShownField?, base: String = ""): String = when (shown?.kind) {
        ShownKind.Original -> join(tr("Escrito por el cliente en {0}. Se guarda en espanol: la version en espanol esta debajo.", languageName(entry?.l)), base)
        ShownKind.Translated -> join(tr("Traducido automaticamente a tu idioma. Se guarda en espanol: la version en espanol esta debajo."), base)
        ShownKind.Pending ->
            join(if (shown?.forReader == true) tr("Traduciendo a tu idioma; vuelve a abrir la ficha en un momento.") else tr("Traduciendo al español; vuelve a abrir la ficha en un minuto para verlo."), base)
        ShownKind.Stored, null -> help(entry, base)
    }

    /**
     * What goes after a text of a thread (a note, a message, an entry of a history): "(escrito en ingles)" when it shows the original of the client, the notice
     * that the translation to the reader is on its way ([pending]), "(traducido del espanol)" when it shows the reader's translation ([translated]) or, for a
     * Spanish reader, where the saved Spanish was translated from. Null when the saved text is shown as it is.
     */
    fun caption(entry: TextOriginal?, saved: String, reader: String, translated: Boolean, pending: Boolean): String? {
        val language = reader.substringBefore('-').lowercase()
        val from = entry?.takeIf { it.s == "traducido" || it.s == "corregido" }?.l
        return when {
            TextOriginals.forReader(entry, saved, reader).original -> tr("(escrito en {0})", languageName(entry?.l))
            pending -> helpFor(entry, ShownField(saved, ShownKind.Pending, forReader = true))
            translated -> tr("(traducido del {0})", languageName("es"))
            from != null && language == I18n.Source -> tr("(traducido del {0})", languageName(from))
            else -> null
        }
    }

    private fun join(vararg parts: String) = parts.filter { it.isNotEmpty() }.joinToString(" ")

    /** Read-only field [key] with the saved Spanish, for the field that shows the original or its translation. */
    fun savedField(key: String, label: String, section: String): UiField = UiField(key, label, type = "textarea", readOnly = true, section = section)

    /** Value of the field of the original for the form: the original text, or null if it is not shown. */
    fun originalValue(entry: TextOriginal?): String? = entry?.takeIf { shows(it) }?.o

    /** Whether the original of [entry] is shown: it was translated or corrected and the original is not empty. */
    private fun shows(entry: TextOriginal): Boolean = entry.s in ShownWithOriginal && !entry.o.isNullOrBlank()

    /** Help of the field according to the state of [entry], followed by [base] (the help of the field itself). */
    fun help(entry: TextOriginal?, base: String = ""): String = join(status(entry), base)

    private fun status(entry: TextOriginal?): String {
        entry ?: return ""
        return when (entry.s) {
            "traducido" -> tr("Traducido automaticamente del {0}. El original esta debajo.", languageName(entry.l))
            "corregido" -> tr("Corregido por una persona despues de traducirlo del {0}. El original esta debajo.", languageName(entry.l))
            "sin_traductor" -> tr("Escrito en {0}: se traducira al espanol cuando el traductor este disponible.", languageName(entry.l))
            "fallido" -> tr("No se pudo traducir automaticamente; se dejo como se escribio.")
            else -> ""
        }
    }

    /** Read-only field [key] with the original, only for `traducido` and `corregido` with a non-empty original. */
    fun originalField(key: String, label: String, entry: TextOriginal?, section: String): UiField? {
        if (entry == null || !shows(entry)) return null
        return UiField(key, label, type = "textarea", readOnly = true, section = section)
    }

    /** Name of the language of the origin in the language of the reader; another language is shown by its code. */
    fun languageName(code: String?): String = when (code) {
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
