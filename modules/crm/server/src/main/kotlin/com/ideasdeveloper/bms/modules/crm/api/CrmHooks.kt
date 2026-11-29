package com.ideasdeveloper.bms.modules.crm.api

import com.ideasdeveloper.bms.server.activity.ActivityActor
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObjectBuilder
import java.math.BigDecimal
import java.sql.Connection
import java.time.LocalDate
import java.util.UUID
import com.ideasdeveloper.bms.ui.UiNode

/*
 * Ganchos nuevos de la API de extension del CRM (CRM_EXTENSION_API.md 2.2). Cada llamada del CRM a uno de ellos pasa por
 * CrmProviderGuard: un proveedor que falla (una excepcion o un LinkageError) se omite solo a el y el resto del CRM sigue.
 * Reglas binarias de la API (2.5): un miembro nuevo en estas interfaces lleva siempre cuerpo por defecto.
 */

/** Tarjeta y operaciones de la pestana "Integraciones" (pantalla "integrations"). */
interface CrmIntegrationProvider {
    val extensionId: String

    /** Ops exactas que atiende, sin "integrations:", p. ej. setOf("cbSave", "cbTest"). Unicas entre proveedores. */
    val integrationOps: Set<String>

    fun integrationCards(context: CrmScreenContext, params: Map<String, String>, submitted: Map<String, String>?): List<UiNode>

    /** Se llama solo con la extension activa en la empresa y el permiso crm.settings ya comprobado por el CRM. */
    fun integrationAction(context: CrmScreenContext, actor: CrmActor, op: String, params: Map<String, String>, values: Map<String, String>): CrmExtensionActionResult

    /**
     * Su bloque en get_integrations, con las MISMAS claves JSON de hoy. Nunca secretos. Se llama distinto de CrmImportSource.describe
     * para que una extension que es a la vez fuente de importacion pueda dar los dos bloques.
     */
    fun describeIntegration(tenant: Connection, into: JsonObjectBuilder) {}
}

/** Bloques y operaciones de la ficha del lead (pantalla "lead"). */
interface CrmLeadProvider {
    val extensionId: String

    /** Hueco fijo donde va el bloque: "items" (los intereses del lead) o "reservation" (su reserva); null = ninguno. */
    val leadBlockSlot: String? get() = null

    fun leadBlock(context: CrmScreenContext, lead: CrmLead, canEdit: Boolean): UiNode? = null

    /** Ops exactas de "lead:<op>" que atiende, p. ej. setOf("reserve"). */
    val leadOps: Set<String> get() = emptySet()

    /** Resultado de la op, o null si no la atiende. El CRM ya resolvio el lead dentro del alcance del usuario. */
    fun leadAction(
        context: CrmScreenContext,
        actor: CrmActor,
        lead: CrmLead,
        op: String,
        params: Map<String, String>,
        values: Map<String, String>,
    ): CrmExtensionActionResult? = null

    /** Fuente de items que gestiona (crm_lead_items.source); null = ninguna. */
    val itemSource: String? get() = null

    /** Al marcar como vendido un item de su fuente. Si lanza, el CRM avisa de que la venta no se cerro. */
    fun itemSold(tenant: Connection, item: CrmItem, price: BigDecimal?, date: LocalDate, actor: CrmActor) {}

    /** Un elemento de la columna "__listings" de una importacion. */
    fun importListing(tenant: Connection, leadId: UUID, element: JsonElement, actor: CrmActor) {}

    /** Tras recibir un mensaje entrante. No debe lanzar. */
    fun onInbound(tenant: Connection, leadId: UUID, inbound: CrmInbound) {}
}

/** Canales de respuesta que aporta una extension (hoy WhatsApp, Messenger e Instagram de la extension de canales). */
interface CrmChannelProvider {
    val extensionId: String

    /** Ids guardados en crm_messages.channel: "whatsapp", "messenger" e "instagram" no cambian. */
    val channels: List<CrmChannel>
}

/** Lo que el CRM necesita de quien gestiona reservas (hoy una extension) para la salida, las automatizaciones y la bienvenida. */
interface CrmReservationProvider {
    val extensionId: String

    /**
     * Como llama a su sistema de reservas la gente ("Cloudbeds"): lo que el CRM pone en sus textos (automatizaciones, salida, estadia,
     * descripciones de herramientas). Vacio: el CRM dice "el sistema de reservas".
     */
    val reservationSystemName: String get() = ""

    /** null = sin integracion de reservas lista en la empresa. */
    fun reservationSettings(tenant: Connection): CrmReservationSettings?

    fun setWelcomeEnabled(tenant: Connection, enabled: Boolean, actor: ActivityActor) {}
}

/** [ready]: configurada; [guestCountryKnown]: tiene un pais por defecto para el huesped. */
data class CrmReservationSettings(val ready: Boolean, val archiveOnCheckout: Boolean, val guestCountryKnown: Boolean, val welcomeEnabled: Boolean)
