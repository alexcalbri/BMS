package com.ideasdeveloper.bms.modules.hotspot

import com.ideasdeveloper.bms.modules.hotspot.api.ConnectedGuest
import com.ideasdeveloper.bms.modules.hotspot.api.ControllerScreenContext
import com.ideasdeveloper.bms.modules.hotspot.api.ControllerSettingField
import com.ideasdeveloper.bms.modules.hotspot.api.ControllerStepResult
import com.ideasdeveloper.bms.modules.hotspot.api.GuestAuthorization
import com.ideasdeveloper.bms.modules.hotspot.api.HotspotControllerHost
import com.ideasdeveloper.bms.modules.hotspot.api.NetworkController
import com.ideasdeveloper.bms.modules.hotspot.api.NetworkControllerException
import com.ideasdeveloper.bms.modules.hotspot.api.NetworkControllerProvider
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.extensions.ServerExtension
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiStatus
import com.ideasdeveloper.bms.ui.UiTone
import java.sql.Connection

// Columna de hotspot_accesses con el mensaje del controlador al autorizar: nombre historico del esquema (las migraciones son inmutables).
internal const val ControllerMessageColumn = "unifi_message"

/** Las columnas de hotspot_settings que son del hotspot (las de un controlador de red, "<id>_...", no estan). */
val HotspotOwnSettingsColumns = setOf(
        "id", "network_name", "portal_title", "portal_subtitle", "logo_url", "primary_color", "text_color", "consent_text", "terms_url",
        "privacy_url", "footer_text", "success_url", "access_minutes", "data_limit_mb", "rx_kbps", "tx_kbps", "reconnect_minutes",
        "code_ttl_minutes", "smtp_port", "smtp_security", "email_subject", "updated_at", "crm_access_enabled", "crm_stage_id",
        "crm_schedule_mode", "crm_check_interval_minutes", "crm_check_time", "portal_primary_color", "portal_secondary_color",
        "portal_text_color", "new_customers_per_hour",
)

/**
 * Columnas de hotspot_settings que NO son de un controlador: las propias del hotspot, el dominio y las `smtp_*` en desuso (con `smtp_password`).
 * Ningun controlador puede declararlas como suyas: ni leerlas, ni escribirlas, ni repetirlas en el UPDATE.
 */
val ReservedSettingsColumns: Set<String> = HotspotOwnSettingsColumns +
    setOf("domain", "smtp_mode", "smtp_host", "smtp_username", "smtp_password", "smtp_from")

/**
 * Un controlador de red que aporta una extension ya enlazado: el hotspot nunca llama a la extension sin pasar por [HotspotProviderGuard].
 * Con los ajustes del hotspot ([HotspotSettings]) por fuera y los del controlador ([com.ideasdeveloper.bms.modules.hotspot.api.ControllerSettings])
 * por dentro, para que el portal, los trabajos y las pantallas no sepan que hay una extension detras.
 */
class LinkedController internal constructor(
    val extensionId: String,
    val id: String,
    private val provider: NetworkControllerProvider,
    private val delegate: NetworkController,
    val fields: List<ControllerSettingField>,
    /** Version del manifiesto con la que se enlazo (la que debe tener el esquema de la empresa para que corra). */
    val extensionVersion: String = "",
    /** Sin migraciones ni tablas propias: no hay esquema que pueda quedar atrasado, asi que la version de la fila de la empresa no importa. */
    val schemaFree: Boolean = false,
) {
    private val unavailable get() = tr("La extension del controlador de red no responde.")

    /** Catalogo que traduce primero los textos del controlador: el de su extension. */
    val namespace: String get() = com.ideasdeveloper.bms.server.i18n.I18n.namespaceOf(delegate.javaClass)

    val name: String get() = HotspotProviderGuard.call(extensionId, "name", id) { delegate.name }

    val description: String get() = HotspotProviderGuard.call(extensionId, "description", "") { delegate.description }

    fun isConfigured(settings: HotspotSettings): Boolean =
        HotspotProviderGuard.call(extensionId, "isConfigured", false) { delegate.isConfigured(settings.forController(this)) }

    fun authorizeGuest(settings: HotspotSettings, mac: String, ssid: String): GuestAuthorization =
        HotspotProviderGuard.call(extensionId, "authorizeGuest", GuestAuthorization(false, "El controlador de red no respondio.")) {
            delegate.authorizeGuest(settings.forController(this), mac, ssid)
        }

    fun disconnectGuest(settings: HotspotSettings, mac: String): GuestAuthorization =
        HotspotProviderGuard.call(extensionId, "disconnectGuest", GuestAuthorization(false, "El controlador de red no respondio.")) {
            delegate.disconnectGuest(settings.forController(this), mac)
        }

    fun wifiNetworks(settings: HotspotSettings): List<String> =
        HotspotProviderGuard.callOr(extensionId, "wifiNetworks", { throw NetworkControllerException(unavailable) }) {
            delegate.wifiNetworks(settings.forController(this))
        }

    fun connectedGuests(settings: HotspotSettings): List<ConnectedGuest> =
        HotspotProviderGuard.callOr(extensionId, "connectedGuests", { throw NetworkControllerException(unavailable) }) {
            delegate.connectedGuests(settings.forController(this))
        }

    /** Mensaje de error de los valores ya mezclados del controlador, o null. */
    fun validate(values: Map<String, String?>): String? =
        HotspotProviderGuard.call<String?>(extensionId, "validate", unavailable) { provider.validate(values) }

    /** Las tarjetas del controlador en la pantalla de ajustes; si la extension falla, una tarjeta de aviso en su lugar. */
    fun settingsCards(context: ControllerScreenContext, panels: List<UiNode>): List<UiNode> =
        HotspotProviderGuard.callOr(
            extensionId, "settingsCards",
            { listOf(UiCard(title = tr("Controlador de red"), children = listOf(UiStatus(unavailable, UiTone.Warning)))) },
        ) { provider.settingsCards(context, panels) }

    fun setupStep(context: ControllerScreenContext, actor: ActivityActor, step: String, id: String?, posted: Map<String, String>): ControllerStepResult? =
        HotspotProviderGuard.callOr(extensionId, "setupStep", { ControllerStepResult(unavailable, UiTone.Warning) }) {
            provider.setupStep(context, actor, step, id, posted)
        }

    /** Las herramientas del controlador cuyo nombre empieza por "<id>_"; las demas se omiten y se avisa. */
    fun mcpTools(host: HotspotControllerHost): List<McpTool> =
        HotspotProviderGuard.call(extensionId, "mcpTools", emptyList()) { provider.mcpTools(host) }.filter { tool ->
            tool.name.startsWith("${id}_").also { valid ->
                if (!valid) HotspotProviderGuard.report(extensionId, "mcpTools", IllegalArgumentException("tool name without the controller prefix"))
            }
        }

    fun mcpInstructions(): String = HotspotProviderGuard.call(extensionId, "mcpInstructions", "") { provider.mcpInstructions }

    fun recordConfiguration(connection: Connection, actor: ActivityActor, before: HotspotSettings, after: HotspotSettings) {
        HotspotProviderGuard.callIn(connection, extensionId, "recordConfiguration") {
            provider.recordConfiguration(connection, actor, before.forController(this), after.forController(this))
        }
    }
}

/** Registro de los controladores de red que aportan las extensiones del hotspot (las entrega el Core al arrancar). */
object HotspotModuleExtensions {
    private val log = org.slf4j.LoggerFactory.getLogger(HotspotModuleExtensions::class.java)
    private val idPattern = Regex("^[a-z][a-z0-9_]{0,31}$")
    private val columnPattern = Regex("^[a-z][a-z0-9_]{0,62}$")

    // Nombres que el hotspot ya usa en la ruta de ajustes (?network=, ?id=...) o como integracion propia: ningun controlador puede llamarse asi.
    // Tambien lo es el primer segmento de cada columna propia de hotspot_settings (smtp, crm, portal, access, code, email, new, rx, tx...): el prefijo
    // "<id>_" de las columnas de un controlador nunca puede coincidir con una columna del hotspot.
    private val reservedIds = setOf("usuarios", "hotspot", "network", "id", "integration", "enabled", "usercode", "grant", "view", "example", "networkid", "from", "to") +
        ReservedSettingsColumns.map { it.substringBefore('_') }

    @Volatile
    private var linked: List<LinkedController> = emptyList()

    @Volatile
    private var extensions: List<ServerExtension> = emptyList()

    /** Las extensiones de la ultima llamada a [link] (para que una prueba devuelva el estado como estaba). */
    fun linkedExtensions(): List<ServerExtension> = extensions

    /** Enlaza los controladores de [extensions]; omite (con un aviso y `ExtensionProblems`) al que no cumpla lo declarado (BOUNDARY_CLEANUP.md 2.1.1). */
    fun link(extensions: List<ServerExtension>) {
        val accepted = mutableListOf<LinkedController>()
        this.extensions = extensions
        extensions.forEach { extension ->
            val provider = extension as? NetworkControllerProvider ?: return@forEach
            val extensionId = extension.manifest.id
            accept(extensionId, extension.manifest.version, extension.migrationPaths.isEmpty() && extension.runtimeTables.isEmpty(), provider, accepted)?.let { accepted += it }
        }
        linked = accepted
    }

    private fun accept(extensionId: String, version: String, schemaFree: Boolean, provider: NetworkControllerProvider, accepted: List<LinkedController>): LinkedController? {
        fun refuse(reason: String): LinkedController? {
            HotspotProviderGuard.report(extensionId, "link", IllegalArgumentException(reason))
            log.warn("Extension {}: no se enlaza como controlador de red ({})", extensionId, reason)
            return null
        }
        val controller = HotspotProviderGuard.call<NetworkController?>(extensionId, "controller", null) { provider.controller() } ?: return null
        val id = HotspotProviderGuard.call<String?>(extensionId, "controller", null) { controller.id } ?: return null
        if (!idPattern.matches(id) || id in reservedIds) return refuse("invalid controller id")
        if (accepted.any { it.id == id }) return refuse("duplicated controller id")
        // Un id que es prefijo (con "_") de otro mezclaria las herramientas "<id>_" y las columnas "<id>_" de los dos.
        if (accepted.any { id.startsWith("${it.id}_") || it.id.startsWith("${id}_") }) return refuse("controller id overlaps another one")
        val fields = HotspotProviderGuard.call<List<ControllerSettingField>?>(extensionId, "settingFields", null) { provider.settingFields } ?: return null
        val taken = accepted.flatMap { it.fields }
        val valid = fields.all { field ->
            Regex("^${Regex.escape(id)}[A-Z][A-Za-z0-9]{0,62}$").matches(field.key) && field.column.startsWith("${id}_") &&
                columnPattern.matches(field.column) && field.column !in ReservedSettingsColumns &&
                taken.none { it.key == field.key || it.column == field.column }
        } && fields.map { it.key }.toSet().size == fields.size && fields.map { it.column }.toSet().size == fields.size
        if (!valid) return refuse("invalid setting fields")
        return LinkedController(extensionId, id, provider, controller, fields, version, schemaFree)
    }

    /** Los controladores de red enlazados, en el orden de sus extensiones. */
    fun controllers(): List<LinkedController> = linked

    /** El controlador [id], o null si su extension no esta instalada (o no se pudo enlazar). */
    fun providerFor(id: String): LinkedController? = linked.firstOrNull { it.id == id }

    /** Los campos de ajustes de todos los controladores enlazados. */
    fun fields(): List<ControllerSettingField> = linked.flatMap { it.fields }

    /** El gancho del hotspot para [controllerId] (ver [HotspotControllerHost]). */
    fun hostFor(controllerId: String): HotspotControllerHost = HotspotHost(controllerId)
}
