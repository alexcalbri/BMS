package com.ideasdeveloper.bms.extensions.cloudbeds

import com.ideasdeveloper.bms.modules.crm.api.CrmActionContext
import com.ideasdeveloper.bms.modules.crm.api.CrmActionProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmActionResult
import com.ideasdeveloper.bms.modules.crm.api.CrmActionSpec
import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionActionResult
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionPermissions
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionSection
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensions
import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.api.CrmIntegrationProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmLeadAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmLeadProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmPermissionIds
import com.ideasdeveloper.bms.modules.crm.api.CrmReservationProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmReservationSettings
import com.ideasdeveloper.bms.modules.crm.api.CrmScreenContext
import com.ideasdeveloper.bms.modules.crm.api.CrmScreenProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.extensions.ExtensionContext
import com.ideasdeveloper.bms.server.extensions.ExtensionManifest
import com.ideasdeveloper.bms.server.extensions.ExtensionPermissions
import com.ideasdeveloper.bms.server.extensions.ExtensionSource
import com.ideasdeveloper.bms.server.extensions.ExtensionSourceType
import com.ideasdeveloper.bms.server.extensions.ExtensionUninstallDefinition
import com.ideasdeveloper.bms.server.extensions.ExtensionUninstallOption
import com.ideasdeveloper.bms.server.extensions.ServerExtension
import com.ideasdeveloper.bms.server.extensions.ServerExtensionProvider
import com.ideasdeveloper.bms.server.extensions.UninstallDefault
import com.ideasdeveloper.bms.server.extensions.UninstallItem
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.ModuleJob
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiTone
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.sql.Connection
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.UUID

/** Id de esta extension (manifiesto, tablas ext_cloudbeds__*, estado en la empresa). */
internal const val CloudbedsExtensionId = "cloudbeds"

/**
 * Extension "cloudbeds": habitaciones libres, reservas y check-in en el PMS, correo de bienvenida y archivo tras el check-out.
 * No tiene rutas publicas: todo lo hacen la pantalla de habitaciones, el bloque de reserva, la tarjeta de Integraciones, las acciones de
 * automatizacion y los trabajos, que comprueban que la extension siga activa.
 */
object CrmCloudbedsExtension : ServerExtension, CrmActionProvider, CrmScreenProvider, CrmIntegrationProvider, CrmLeadProvider, CrmReservationProvider {
    const val ReservationsOption = "reservations"
    const val RoomsOption = "rooms"
    const val CountryOption = "default_country"

    // Debe coincidir con extension.json (el cargador compara id, modulo y version).
    override val manifest = ExtensionManifest(
        id = CloudbedsExtensionId,
        module = "crm",
        displayName = "Cloudbeds",
        description = "Busca habitaciones libres, crea reservas y hace el check-in en Cloudbeds desde el lead; envia la bienvenida y archiva al salir el huesped.",
        version = "2.0.2",
        minModuleVersion = "0.40.0", // the CRM with its crm.api (CRM_EXTENSION_API.md)
        source = ExtensionSource(
            ExtensionSourceType.GitHub,
            "https://github.com/alexcalbri/bms/tree/0000000000000000000000000000000000000000/extensions/cloudbeds",
        ),
        permissions = listOf(
            ExtensionPermissions.NetworkOutboundPrefix + "api.cloudbeds.com",
            ExtensionPermissions.SecretsWrite,
            CrmExtensionPermissions.LeadsUpdate,
            CrmExtensionPermissions.MessagesWrite,
            CrmExtensionPermissions.ItemsWrite,
            CrmExtensionPermissions.ReservationsWrite,
        ),
        // Los ajustes se guardan en ext_cloudbeds__settings y se editan en las pantallas del CRM: ninguno es obligatorio para activarla.
        settings = emptyList(),
        migrations = listOf("migrations/V001__settings.sql"),
        uninstall = ExtensionUninstallDefinition(
            listOf(
                ExtensionUninstallOption(ReservationsOption, "Reservas de Cloudbeds registradas en los leads", UninstallDefault.Keep),
                ExtensionUninstallOption(RoomsOption, "Habitaciones de Cloudbeds asignadas a los leads", UninstallDefault.Keep),
                ExtensionUninstallOption(CountryOption, "Pais por defecto del huesped", UninstallDefault.Ask),
            ),
        ),
    )

    override val migrationPaths = listOf("extensions/cloudbeds/migrations/V001__settings.sql")

    override val runtimeTables = listOf(CloudbedsSettingsStore.Table)

    // ---- Acciones de automatizacion (CrmActionProvider): los ids se guardan en las reglas del CRM y no cambian ----

    const val ReserveAction = "cloudbeds_reserve"
    const val CheckInAction = "cloudbeds_checkin"

    override fun actionSpecs(): List<CrmActionSpec> = listOf(
        CrmActionSpec(ReserveAction, msg("Cloudbeds: crear la reserva")),
        CrmActionSpec(CheckInAction, msg("Cloudbeds: hacer el check-in")),
    )

    /** Comprobacion previa: con un correo generico en el lead, el aviso que el CRM muestra (continuar/cancelar) antes de cambiar la etapa que dispara la reserva. */
    override fun preflight(kind: String, lead: CrmLead): String? = when (kind) {
        ReserveAction -> CloudbedsGuestEmail.genericOf(CrmHost, lead.email)?.let { CloudbedsGuestEmail.warning(it) }
        else -> null
    }

    override fun execute(kind: String, context: CrmActionContext): CrmActionResult {
        val tenant = context.tenant
        val lead = context.lead
        val host = CrmHost
        // Lo que el usuario debe corregir sale como el mensaje de la ejecucion (el CRM lo muestra tal cual).
        return try {
            when (kind) {
                ReserveAction -> {
                    val values = buildMap<String, String> {
                        host.chosenRooms(tenant, lead.id).forEach { room ->
                            put("adults_${room.id}", room.data["adults"].orEmpty().ifEmpty { "1" })
                            put("children_${room.id}", room.data["children"].orEmpty().ifEmpty { "0" })
                        }
                        // Sin pais: reserveForLead usa el pais por defecto de Integraciones > Cloudbeds.
                    }
                    // Una persona confirmo el aviso del correo generico en pantalla (preflight): solo entonces se envia el generico a Cloudbeds.
                    CrmActionResult(CloudbedsItemActions.reserve(host, tenant, context.stages, lead, values, context.actor, context.confirmed).message)
                }
                CheckInAction -> CrmActionResult(checkInForLead(host, tenant, lead.id, context.actor))
                else -> throw CrmValidationException(tr("Accion desconocida: {0}.", kind))
            }
        } catch (failure: CloudbedsNotice) {
            throw CrmValidationException(failure.message.orEmpty())
        } catch (failure: CrmCloudbedsException) {
            throw CrmValidationException(failure.message.orEmpty())
        }
    }

    // ---- Los trabajos periodicos (los ids de siempre) ----

    override val jobs = listOf(
        // Correos de bienvenida antes del check-in y estados de las reservas (archivar tras el check-out).
        ModuleJob("cloudbeds-welcome", Duration.ofMinutes(15)) { context -> CrmCloudbeds.sendWelcomes(CrmHost, context.tenant, LocalDateTime.now()) },
        ModuleJob("cloudbeds-sync", Duration.ofMinutes(30)) { context -> CrmCloudbeds.syncStatuses(CrmHost, context.tenant, LocalDate.now()) },
    )

    // ---- CrmScreenProvider: la pantalla de habitaciones (id antiguo "rooms") y las herramientas MCP ----

    override val extensionId: String get() = CloudbedsExtensionId

    override val sections: List<CrmExtensionSection> get() = listOf(CrmExtensionSection(RoomsScreen, msg("Habitaciones"), CrmPermissionIds.Manage, inMenu = false))

    override val screenAliases: Map<String, String> get() = mapOf("rooms" to RoomsScreen)

    override val mcpTools: List<McpTool> get() = CloudbedsMcpTools.tools

    private const val RoomsScreen = "cloudbeds_rooms"

    private fun visibleLead(context: CrmScreenContext, raw: String?) = raw?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        ?.let { CrmHost.lead(context.tenant, it) }?.takeIf { context.scope.canSee(it.interestId, it.ownerUserIds) }

    override fun screen(context: CrmScreenContext, screen: String, params: Map<String, String>, submitted: Map<String, String>?): List<UiNode> {
        val lead = visibleLead(context, params["lead"]) ?: return emptyList()
        return CrmCloudbedsScreens.rooms(context, lead, params)
    }

    override fun action(context: CrmScreenContext, actor: CrmActor, screen: String, op: String, params: Map<String, String>, values: Map<String, String>): CrmExtensionActionResult {
        if (op != "assign") return CrmExtensionActionResult(screen, UiNotice(tr("Accion desconocida."), UiTone.Danger))
        val lead = visibleLead(context, params["lead"]) ?: return CrmExtensionActionResult("leads", UiNotice(tr("Ese lead ya no esta disponible."), UiTone.Warning), emptyMap())
        val keep = params - setOf("op", "room", "type", "roomName", "typeName", "total", "max")
        return try {
            CrmExtensionActionResult("rooms", UiNotice(CloudbedsItemActions.assignRoom(CrmHost, context.tenant, lead, params, actor, context.today).message, UiTone.Success), keep)
        } catch (notice: CloudbedsNotice) {
            CrmExtensionActionResult("rooms", UiNotice(notice.message.orEmpty(), if (notice.warning) UiTone.Warning else UiTone.Danger), keep)
        }
    }

    // ---- CrmIntegrationProvider: la tarjeta y las operaciones de Configuracion > Integraciones ----

    override val integrationOps: Set<String> get() = setOf("cbSave", "cbTest")

    override fun integrationCards(context: CrmScreenContext, params: Map<String, String>, submitted: Map<String, String>?): List<UiNode> = CrmCloudbedsScreens.settings(context)

    override fun integrationAction(context: CrmScreenContext, actor: CrmActor, op: String, params: Map<String, String>, values: Map<String, String>): CrmExtensionActionResult {
        val tenant = context.tenant
        fun done(notice: UiNotice, targetParams: Map<String, String> = params - "op", submitted: Map<String, String>? = null) =
            CrmExtensionActionResult("integrations", notice, targetParams, submitted)
        return when (op) {
            "cbSave" -> {
                try {
                    CloudbedsSettingsStore.saveForm(CrmHost, tenant, values, CrmHost.templates(tenant), actor.activity)
                } catch (failure: CrmValidationException) {
                    return done(UiNotice(failure.message.orEmpty(), UiTone.Danger), emptyMap())
                }
                done(UiNotice(tr("Cloudbeds guardado."), UiTone.Success), emptyMap())
            }
            "cbTest" -> {
                val notice = try {
                    UiNotice(tr("Conexion correcta con Cloudbeds: {0}.", CrmCloudbeds.test(CrmHost, tenant)), UiTone.Success)
                } catch (failure: CrmCloudbedsException) {
                    UiNotice(failure.message.orEmpty(), UiTone.Danger)
                }
                done(notice, emptyMap())
            }
            else -> done(UiNotice(tr("Accion desconocida."), UiTone.Danger))
        }
    }

    override fun describeIntegration(tenant: Connection, into: JsonObjectBuilder) {
        val cloudbeds = CloudbedsSettingsStore.load(CrmHost, tenant)
        val templates = CrmHost.templates(tenant)
        into.put("cloudbeds", buildJsonObject {
            put("enabled", cloudbeds.enabled)
            put("apiKeyConfigured", !cloudbeds.apiKey.isNullOrBlank())
            put("propertyId", cloudbeds.propertyId?.let(::JsonPrimitive) ?: JsonNull)
            put("paymentMethod", cloudbeds.paymentMethod)
            put("welcomeEnabled", cloudbeds.welcomeEnabled)
            put("welcomeTemplate", templates.firstOrNull { it.id == cloudbeds.welcomeTemplateId }?.name?.let(::JsonPrimitive) ?: JsonNull)
            put("welcomeDaysBefore", cloudbeds.welcomeDaysBefore)
            put("welcomeHour", cloudbeds.welcomeHour)
            put("archiveOnCheckout", cloudbeds.archiveOnCheckout)
            put("defaultCountry", cloudbeds.defaultCountry)
            put("ready", cloudbeds.ready)
            if (cloudbeds.lastError.isNotEmpty()) put("lastError", cloudbeds.lastError)
        })
    }

    // ---- CrmLeadProvider: el bloque de reserva de la ficha del lead y su operacion "reserve" ----

    override val leadBlockSlot: String get() = "reservation"

    override fun leadBlock(context: CrmScreenContext, lead: CrmLead, canEdit: Boolean): UiNode? = CrmCloudbedsScreens.reservation(context, lead, canEdit)

    override val leadOps: Set<String> get() = setOf("reserve")

    override fun leadAction(
        context: CrmScreenContext, actor: CrmActor, lead: CrmLead, op: String, params: Map<String, String>, values: Map<String, String>,
    ): CrmExtensionActionResult? {
        if (op != "reserve") return null
        val back = mapOf("id" to lead.id.toString())
        return try {
            val reservation = CloudbedsItemActions.reserve(CrmHost, context.tenant, context.stages, lead, values, actor, params[CloudbedsGuestEmail.ConfirmParam] == "1")
            CrmExtensionActionResult("lead", UiNotice(reservation.message, if (reservation.warning) UiTone.Warning else UiTone.Success), back)
        } catch (notice: CloudbedsNotice) {
            // Rules (no rooms, mixed dates) reopen the lead; bad input keeps what the user typed.
            if (notice.warning) CrmExtensionActionResult("lead", UiNotice(notice.message.orEmpty(), UiTone.Warning), back)
            else CrmExtensionActionResult("lead", UiNotice(notice.message.orEmpty(), UiTone.Danger), back, values)
        }
    }

    // ---- CrmReservationProvider: lo que el CRM lee para la salida, las automatizaciones y la bienvenida ----

    override val reservationSystemName: String get() = "Cloudbeds"

    override fun reservationSettings(tenant: Connection): CrmReservationSettings? =
        CloudbedsSettingsStore.load(CrmHost, tenant).let { CrmReservationSettings(it.ready, it.archiveOnCheckout, it.defaultCountry.isNotEmpty(), it.welcomeEnabled) }

    override fun setWelcomeEnabled(tenant: Connection, enabled: Boolean, actor: ActivityActor) {
        CloudbedsSettingsStore.setWelcomeEnabled(CrmHost, tenant, enabled, actor)
    }

    /** Check-in de la primera reserva pendiente del lead; devuelve el texto del resultado. */
    fun checkInForLead(host: CrmHost, tenant: Connection, leadId: UUID, actor: CrmActor): String {
        val reservation = host.reservationsForLead(tenant, leadId).firstOrNull { it.status in host.CheckInStatuses }
            ?: throw CrmValidationException(tr("El lead no tiene una reserva de Cloudbeds pendiente de check-in."))
        // The new status and its rows are saved together (the call to Cloudbeds goes first and is the only thing outside).
        CrmCloudbeds.checkIn(host, tenant, reservation) {
            host.addActivity(tenant, leadId, "item", "Check-in hecho en Cloudbeds: reserva ${reservation.reservationId}.", actor, CrmLeadAudit.None)
            CrmAudit.record(
                tenant, actor.activity, "reservation", reservation.id.toString(), "Reserva ${reservation.reservationId}", ActivityActions.StatusChanged,
                "Hizo el check-in de la reserva ${reservation.reservationId} en Cloudbeds.",
                listOf(ActivityChange("status", "Estado", host.reservationStatusLabels[reservation.status] ?: reservation.status, host.reservationStatusLabels["checked_in"])),
            )
        }
        return tr("Check-in hecho en la reserva {0}.", reservation.reservationId)
    }

    override fun uninstallPreview(context: ExtensionContext): List<UninstallItem> {
        val tenant = context.tenant
        return listOf(
            CrmExtensions.item(null, tr("Conexion con Cloudbeds y su API key (se borran)"), CrmExtensions.count(tenant, "SELECT count(*) FROM ext_cloudbeds__settings WHERE enabled OR coalesce(api_key, '') <> ''"), UninstallDefault.Delete),
            CrmExtensions.item(ReservationsOption, tr("Reservas de Cloudbeds registradas en los leads"), CrmExtensions.count(tenant, "SELECT count(*) FROM crm_reservations"), UninstallDefault.Keep),
            CrmExtensions.item(RoomsOption, tr("Habitaciones de Cloudbeds asignadas a los leads"), CrmExtensions.count(tenant, "SELECT count(*) FROM crm_lead_items WHERE source = ?", CrmCloudbedsStore.Source), UninstallDefault.Keep),
            CrmExtensions.item(CountryOption, tr("Pais por defecto del huesped"), CrmExtensions.count(tenant, "SELECT count(*) FROM ext_cloudbeds__settings WHERE default_country <> ''"), UninstallDefault.Ask),
        )
    }

    override fun uninstall(context: ExtensionContext, choices: Map<String, String>) {
        val tenant = context.tenant
        // Los ajustes viven en la tabla de la extension: se borra su fila (la tabla antigua del CRM no se toca).
        CrmExtensions.update(tenant, "DELETE FROM ext_cloudbeds__settings WHERE id = 1")
        if (choices[ReservationsOption] == UninstallDefault.Delete) CrmExtensions.update(tenant, "DELETE FROM crm_reservations")
        if (choices[RoomsOption] == UninstallDefault.Delete) CrmExtensions.update(tenant, "DELETE FROM crm_lead_items WHERE source = ?", CrmCloudbedsStore.Source)
    }
}

/** Punto de entrada que el servidor instancia al cargar el paquete de la extension. */
class CloudbedsServerExtensionProvider : ServerExtensionProvider {
    override fun create(): ServerExtension = CrmCloudbedsExtension
}
