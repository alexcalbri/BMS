package com.ideasdeveloper.bms.extensions.wordpress

import com.ideasdeveloper.bms.modules.crm.api.CrmListing
import com.ideasdeveloper.bms.modules.crm.api.CrmListingException
import com.ideasdeveloper.bms.server.i18n.tr
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.Instant
import java.util.UUID

/** Datos fijos del plugin BMS Connector y de la extension de WordPress. */
object WordPressPluginInfo {
    /** Fuente de los items del lead que vienen del sitio (crm_lead_items.source). */
    const val Source = "wordpress"

    /** Version del plugin BMS Connector que arma la extension (debe coincidir con la cabecera del PHP). */
    const val Version = "0.3.0"

    /** Descarga del plugin: la sirve la extension de WordPress. */
    const val Path = "/modules/crm/extensions/wordpress/bms-connector.zip"
}

data class CrmWordPressSettings(
    val enabled: Boolean,
    val siteUrl: String?,
    val secret: String?,
    val siteName: String,
    val lastEventAt: Instant?,
    val lastError: String,
) {
    val ready get() = enabled && !siteUrl.isNullOrBlank() && !secret.isNullOrBlank()

    // Never prints the shared secret of the site.
    override fun toString() = "CrmWordPressSettings(enabled=$enabled, siteUrl=$siteUrl, siteName=$siteName)"
}

data class WpAgent(val wpUserId: Long, val name: String, val email: String, val userId: UUID?)

/** Resultado de una busqueda de propiedades en el sitio. */
data class WpSearchResult(val total: Int, val items: List<WpListing>)

/** Una propiedad del sitio web tal como la envia el plugin BMS Connector: el modelo generico de listados del CRM. */
typealias WpListing = CrmListing

/** Error de la comunicacion con el sitio de WordPress; para el CRM es un error de listados ([CrmListingException]). */
class CrmWordPressException(message: String) : CrmListingException(message)

/** Lee del JSON del plugin BMS Connector (campos resumidos de Real Estate 7). */
object WpListings {
    private fun JsonElement?.obj() = this as? JsonObject
    private fun JsonElement?.arr() = (this as? JsonArray).orEmpty()
    private fun JsonElement?.str() = (this as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    /** La propiedad tal como la envia el plugin, o null si no es un objeto con id. */
    fun parse(element: JsonElement?): CrmListing? {
        val item = element.obj() ?: return null
        val id = item["id"].str().toLongOrNull() ?: return null
        val taxonomies = item["taxonomies"].obj()
        fun terms(name: String) = taxonomies?.get(name).arr().mapNotNull { it.str().ifEmpty { null } }
        val agent = item["agent"].obj()
        val price = item["price"].str()
        val priceText = if (price.isEmpty()) "" else listOf(item["price_prefix"].str(), price, item["price_postfix"].str()).filter { it.isNotEmpty() }.joinToString(" ")
        return CrmListing(
            id = id,
            title = item["title"].str().ifEmpty { tr("Propiedad {0}", id) },
            url = item["url"].str(),
            price = price,
            priceText = priceText,
            propertyTypes = terms("property_type"),
            statuses = terms("ct_status"),
            beds = terms("beds").firstOrNull().orEmpty(),
            baths = terms("baths").firstOrNull().orEmpty(),
            city = terms("city").firstOrNull().orEmpty(),
            sqft = item["sqft"].str(),
            mls = item["mls"].str(),
            agentId = agent?.get("id").str().toLongOrNull(),
            agentName = agent?.get("name").str(),
            agentEmail = agent?.get("email").str(),
        )
    }
}
