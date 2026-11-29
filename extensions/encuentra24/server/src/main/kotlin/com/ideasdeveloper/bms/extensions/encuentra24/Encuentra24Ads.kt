package com.ideasdeveloper.bms.extensions.encuentra24

import java.net.URI

/** Un anuncio de Encuentra24 enlazado en un mensaje. */
data class Encuentra24Ad(val id: String, val url: String)

/**
 * Lo de Encuentra24 que la extension usa para sus anuncios: la fuente de los items enlazados a un lead y el reconocimiento del enlace de
 * un anuncio en un mensaje. El CRM tiene su propia copia (fuera de crm.api) para el origen de un lead nuevo, que no depende de que la
 * extension este instalada.
 */
object Encuentra24Ads {
    // Canal de los contactos importados y fuente de los anuncios enlazados a un lead (valor guardado: no cambia).
    const val Source = "encuentra24"

    private val adLink = Regex("""https?://(?:[a-z0-9-]+\.)*encuentra24\.com/[^\s<>"']*""", RegexOption.IGNORE_CASE)
    private val adId = Regex("""/(\d{5,})(?:[/?#]|$)""")

    /** El anuncio de Encuentra24 enlazado en un mensaje (su boton de WhatsApp agrega el enlace), o null. */
    fun fromText(text: String): Encuentra24Ad? {
        val url = adLink.find(text)?.value?.trimEnd('.', ',', ';', ':', '!', '?', ')', ']') ?: return null
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        return Encuentra24Ad(adId.find("$path/")?.groupValues?.get(1).orEmpty(), url)
    }
}
