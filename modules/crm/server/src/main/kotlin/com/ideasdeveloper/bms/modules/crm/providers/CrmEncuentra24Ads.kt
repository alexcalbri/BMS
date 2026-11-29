package com.ideasdeveloper.bms.modules.crm.providers

import java.net.URI

/** Un anuncio de Encuentra24 enlazado en un mensaje. */
data class CrmEncuentra24Ad(val id: String, val url: String)

/**
 * Lo de Encuentra24 que se queda en el CRM aunque la extension no este instalada: el canal/fuente de los anuncios y el reconocimiento
 * del enlace de un anuncio (el origen "Encuentra24 (WhatsApp)" de un lead nuevo no depende de la extension). La extension usa
 * este mismo objeto, por la API, para reconocer el anuncio al guardarlo en los intereses del lead.
 */
object CrmEncuentra24Ads {
    // Canal de los contactos importados y fuente de los anuncios enlazados a un lead.
    const val Source = "encuentra24"

    /** Dominio de los anuncios: sus enlaces no cuentan para el limite de enlaces del filtro de spam. */
    const val Domain = "encuentra24.com"

    // El rotulo de la fuente: "Encuentra24" o "Encuentra24 (<origen>)".
    private const val Label = "Encuentra24"

    private val adLink = Regex("""https?://(?:[a-z0-9-]+\.)*encuentra24\.com/[^\s<>"']*""", RegexOption.IGNORE_CASE)
    private val adId = Regex("""/(\d{5,})(?:[/?#]|$)""")

    /** Origen de un lead nuevo: el que escribe con el enlace de un anuncio viene de Encuentra24, con su origen entre parentesis. */
    fun leadSource(channel: String, source: String, message: String): String {
        val fromListing = channel != Source && !source.startsWith(Label) && fromText(message) != null
        return if (fromListing) "$Label ($source)" else source
    }

    /** El anuncio de Encuentra24 enlazado en un mensaje (su boton de WhatsApp agrega el enlace), o null. */
    fun fromText(text: String): CrmEncuentra24Ad? {
        val url = adLink.find(text)?.value?.trimEnd('.', ',', ';', ':', '!', '?', ')', ']') ?: return null
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        return CrmEncuentra24Ad(adId.find("$path/")?.groupValues?.get(1).orEmpty(), url)
    }
}
