package com.ideasdeveloper.bms.modules.crm.api

import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.i18n.tr
import java.math.BigDecimal
import java.sql.Connection
import java.time.LocalDate

/*
 * Gancho generico de "listados": un catalogo externo de propiedades o anuncios que una extension conecta al CRM y que otra consume
 * (la que lo da, la que vincula propiedades con el y cierra ventas). El CRM solo los enlaza: no sabe quien da el catalogo ni de donde
 * sale. Un miembro nuevo lleva siempre cuerpo por defecto (CRM_EXTENSION_API.md 2.5).
 */

/** Una propiedad (o anuncio) de un catalogo externo tal como lo da su extension (campos resumidos). Quien la lee del origen es la extension. */
data class CrmListing(
    val id: Long,
    val title: String,
    val url: String,
    val price: String,
    val priceText: String,
    val propertyTypes: List<String>,
    val statuses: List<String>,
    val beds: String,
    val baths: String,
    val city: String,
    val sqft: String,
    val mls: String,
    val agentId: Long?,
    val agentName: String,
    val agentEmail: String,
) {
    // One line for lists: type, status, beds, baths, size, city and MLS.
    val summary: String
        get() = listOfNotNull(
            propertyTypes.joinToString().ifEmpty { null },
            statuses.joinToString().ifEmpty { null },
            beds.ifEmpty { null }?.let { tr("{0} hab.", it) },
            baths.ifEmpty { null }?.let { tr("{0} banos", it) },
            sqft.ifEmpty { null }?.let { "$it m2" },
            city.ifEmpty { null },
            mls.ifEmpty { null }?.let { tr("MLS {0}", it) },
        ).joinToString(" - ")

    val priceValue: BigDecimal? get() = price.filter { it.isDigit() || it == '.' }.toBigDecimalOrNull()
}

/** Error de un [CrmListingProvider] (catalogo inaccesible, listado inexistente...): su mensaje se muestra tal cual al usuario. */
open class CrmListingException(message: String) : Exception(message)

/** Un catalogo externo de listados. Sin proveedor enlazado el CRM no ofrece nada ([CrmHost.listingsActive] es false). */
interface CrmListingProvider {
    val extensionId: String

    /** El catalogo esta listo (conectado, con su secreto) y su extension activa en la empresa. */
    fun listingsActive(tenant: Connection): Boolean

    /** El listado [id] del catalogo; lanza [CrmListingException]. */
    fun listing(tenant: Connection, id: Long): CrmListing

    /** Marca el listado [id] como vendido en el catalogo; lanza [CrmListingException]. */
    fun markListingSold(tenant: Connection, id: Long, price: BigDecimal?, date: LocalDate, actor: ActivityActor)
}
