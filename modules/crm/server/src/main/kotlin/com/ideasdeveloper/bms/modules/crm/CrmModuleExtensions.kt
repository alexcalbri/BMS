package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.modules.crm.providers.CrmProviderGuard
import com.ideasdeveloper.bms.modules.crm.providers.CrmLegacyIds
import com.ideasdeveloper.bms.server.extensions.ServerExtension
import com.ideasdeveloper.bms.server.outbound.OutboundSink
import java.sql.Connection
import java.time.LocalDate
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.api.CrmActionProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionPermissions
import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.api.CrmImportSource
import com.ideasdeveloper.bms.modules.crm.api.CrmImportTarget
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmScreenProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmTemplate
import com.ideasdeveloper.bms.modules.crm.api.CrmUser
import com.ideasdeveloper.bms.modules.crm.api.CrmChannelProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensions
import com.ideasdeveloper.bms.modules.crm.api.CrmIntegrationProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmLeadProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmReservationProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmReservationSettings
import com.ideasdeveloper.bms.modules.crm.api.CrmListingProvider
import com.ideasdeveloper.bms.modules.crm.importing.CrmImportSources

/** Registro de los proveedores de acciones entre las extensiones del CRM (las entrega el Core al arrancar).
 *
 * Interno del CRM: ninguna extension lo usa en su codigo (solo reciben los ganchos de crm.api). Sigue siendo publico porque las pruebas se
 * compilan en otro modulo de Kotlin y un `internal` las dejaria sin acceso.
 */
object CrmModuleExtensions {
    @Volatile
    private var providers: List<CrmActionProvider> = emptyList()

    @Volatile
    private var linked: List<ServerExtension> = emptyList()

    // Se recalcula solo en link(): la referencia cambia con cada enlace y asi se invalida la cache de CrmScreenProviders.
    @Volatile
    private var screens: List<CrmScreenProvider> = emptyList()

    @Volatile
    private var targets: List<CrmImportTarget> = emptyList()

    @Volatile
    private var sinks: List<OutboundSink> = emptyList()

    // Los ganchos de la API que aportan las extensiones. Se recalculan en link().
    @Volatile
    private var integrations: List<CrmIntegrationProvider> = emptyList()

    @Volatile
    private var leads: List<CrmLeadProvider> = emptyList()

    @Volatile
    private var channelProviders: List<CrmChannelProvider> = emptyList()

    @Volatile
    private var reservations: List<CrmReservationProvider> = emptyList()

    @Volatile
    private var listings: List<CrmListingProvider> = emptyList()

    init {
        link(emptyList())
    }

    /** Solo las extensiones del CRM que declaran el permiso de exportar leads (crm.leads.export). */
    fun exportSinks(extensions: List<ServerExtension>): List<OutboundSink> = extensions
        .filter { it is OutboundSink && it.moduleId == CrmModule.id && CrmExtensionPermissions.LeadsExport in it.manifest.permissions }
        .filterIsInstance<OutboundSink>()

    fun link(extensions: List<ServerExtension>) {
        linked = extensions
        providers = extensions.filterIsInstance<CrmActionProvider>()
        screens = extensions.filterIsInstance<CrmScreenProvider>()
        targets = extensions.filterIsInstance<CrmImportTarget>()
        sinks = exportSinks(extensions)
        integrations = extensions.filterIsInstance<CrmIntegrationProvider>()
        leads = extensions.filterIsInstance<CrmLeadProvider>()
        channelProviders = extensions.filterIsInstance<CrmChannelProvider>()
        reservations = extensions.filterIsInstance<CrmReservationProvider>()
        listings = extensions.filterIsInstance<CrmListingProvider>()
    }

    /** Las extensiones enlazadas en este momento (las que entrego el Core al arrancar). */
    fun linkedExtensions(): List<ServerExtension> = linked

    /** Extensiones que reciben los avisos de salida del CRM (ver [CrmOutbound]). */
    fun outboundSinks(): List<OutboundSink> = sinks

    /** Extensiones que reciben datos importados por otras extensiones (ver [CrmImportTarget]). */
    fun importTargets(): List<CrmImportTarget> = targets

    fun providerFor(kind: String): CrmActionProvider? = providers.firstOrNull { p -> p.actionSpecs().any { it.id == kind } }

    fun hasAction(kind: String): Boolean = providerFor(kind) != null

    /** Quien da el catalogo de listados externos (ver [CrmListingProvider]), o null si ninguna extension lo da. */
    fun listingProvider(): CrmListingProvider? = listings.firstOrNull()

    /** Fuentes externas de importacion que traen las extensiones instaladas (ver [CrmImportSources]). */
    fun importSources(): List<CrmImportSource> = linked.filterIsInstance<CrmImportSource>()

    /** Extensiones que aportan pantallas, acciones, herramientas MCP y un bloque en la ficha del lead (ver [CrmScreenProvider]). */
    fun screenProviders(): List<CrmScreenProvider> = screens

    /** Los proveedores de la pestana Integraciones, en el orden de sus tarjetas. */
    fun integrationProviders(): List<CrmIntegrationProvider> = CrmLegacyIds.sorted(integrations, CrmLegacyIds.integrationCardOrder) { it.extensionId }

    /** Los proveedores de bloques y operaciones de la ficha del lead. */
    fun leadProviders(): List<CrmLeadProvider> = leads

    /** Los canales de respuesta que aportan las extensiones, en el orden de sus proveedores. */
    fun channelProviders(): List<CrmChannelProvider> = channelProviders

    /** Quien gestiona las reservas (una extension), o null si nadie. */
    fun reservationProvider(): CrmReservationProvider? = reservations.firstOrNull()

    /** Los ajustes de reservas de la empresa; sin proveedor, como una integracion apagada: no lista y con archivo al salir (el valor por defecto de siempre). */
    fun reservationSettings(tenant: Connection): CrmReservationSettings {
        val provider = reservationProvider() ?: return NoReservations
        return CrmProviderGuard.call(provider.extensionId, "reservationSettings", NoReservations) { provider.reservationSettings(tenant) } ?: NoReservations
    }

    /** Reservas configuradas y con su extension activa en la empresa (antes cloudbedsActive); false sin proveedor. */
    fun reservationsActive(tenant: Connection): Boolean {
        val provider = reservationProvider() ?: return false
        return reservationSettings(tenant).ready && CrmExtensions.isEnabled(tenant, provider.extensionId)
    }

    private val NoReservations = CrmReservationSettings(ready = false, archiveOnCheckout = true, guestCountryKnown = false, welcomeEnabled = false)
}
