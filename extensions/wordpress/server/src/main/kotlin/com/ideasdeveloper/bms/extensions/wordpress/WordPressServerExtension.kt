package com.ideasdeveloper.bms.extensions.wordpress

import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionActionResult
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionPermissions
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionSection
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensions
import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.api.CrmImportSource
import com.ideasdeveloper.bms.modules.crm.api.CrmIntegrationProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmItem
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmLeadProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmPermissionIds
import com.ideasdeveloper.bms.modules.crm.api.CrmScreenContext
import com.ideasdeveloper.bms.modules.crm.api.CrmScreenProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.modules.crm.api.CrmListing
import com.ideasdeveloper.bms.modules.crm.api.CrmListingProvider
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiTone
import com.ideasdeveloper.bms.server.i18n.msg
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import com.ideasdeveloper.bms.server.extensions.ExtensionAccess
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
import com.ideasdeveloper.bms.server.i18n.tr
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import java.math.BigDecimal
import java.sql.Connection
import java.time.LocalDate
import java.util.UUID

/** Id de esta extension (manifiesto, tablas ext_wordpress__*, estado en la empresa). */
internal const val WordPressExtensionId = "wordpress"

/**
 * Extension "wordpress": sitio con Real Estate 7 y el plugin BMS Connector. El plugin envia los eventos a
 * /modules/crm/extensions/wordpress/{empresa}/hook y se descarga de /modules/crm/extensions/wordpress/bms-connector.zip.
 * Tambien es la fuente de importacion "leadspro" (CT Leads Pro, que se lee por el mismo plugin y el mismo secreto): ver [WordPressImport].
 */
object CrmWordPressExtension :
    ServerExtension, CrmScreenProvider, CrmIntegrationProvider, CrmLeadProvider, CrmListingProvider, CrmImportSource by WordPressImport {
    const val ExtensionPath = "/modules/crm/extensions/wordpress"
    const val PluginPath = "$ExtensionPath/bms-connector.zip"

    /** Direccion que el plugin llama para una empresa. */
    fun hookPath(company: String) = "$ExtensionPath/$company/hook"

    const val LinkedPropertiesOption = "linked_properties"

    // Debe coincidir con extension.json (el cargador compara id, modulo y version).
    override val manifest = ExtensionManifest(
        id = WordPressExtensionId,
        module = "crm",
        displayName = "WordPress (Real Estate 7)",
        description = "Conecta el sitio WordPress (Real Estate 7) con el plugin BMS Connector: formularios y consultas crean leads, y las propiedades se buscan y se vinculan a ellos.",
        version = "2.0.1",
        minModuleVersion = "0.40.0", // the CRM with its crm.api (CRM_EXTENSION_API.md)
        source = ExtensionSource(
            ExtensionSourceType.GitHub,
            "https://github.com/alexcalbri/bms/tree/0000000000000000000000000000000000000000/extensions/wordpress",
        ),
        // El sitio de la empresa tiene un host propio, que una lista cerrada de permisos no puede nombrar.
        permissions = listOf(
            ExtensionPermissions.SecretsWrite,
            ExtensionPermissions.WebhookPublic,
            CrmExtensionPermissions.LeadsCreate,
            CrmExtensionPermissions.LeadsUpdate,
            CrmExtensionPermissions.ItemsWrite,
        ),
        // Los ajustes se guardan en ext_wordpress__settings y se editan en las pantallas del CRM: ninguno es obligatorio para activarla.
        settings = emptyList(),
        migrations = listOf("migrations/V001__settings.sql"),
        uninstall = ExtensionUninstallDefinition(
            listOf(
                ExtensionUninstallOption(LinkedPropertiesOption, "Propiedades del sitio vinculadas a los leads", UninstallDefault.Keep),
            ),
        ),
    )

    override val migrationPaths = listOf("extensions/wordpress/migrations/V001__settings.sql")

    override val runtimeTables = listOf(WordPressSettingsStore.SettingsTable, WordPressSettingsStore.AgentsTable)

    override fun routes(route: Route, access: ExtensionAccess) {
        // El plugin de WordPress, armado con los recursos del paquete (no lleva secretos).
        route.get("/bms-connector.zip") {
            val zip = CrmPlugin.zip(CrmWordPressExtension::class.java.classLoader)
            call.response.header(HttpHeaders.ContentDisposition, ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, "bms-connector.zip").toString())
            call.respondBytes(zip, ContentType.Application.Zip)
        }
        // La empresa va en la URL y cada llamada se autentica con el secreto compartido (firma y fecha).
        route.post("/{company}/hook") {
            val company = call.parameters["company"].orEmpty()
            val body = CrmExtensions.readBody(call) ?: return@post
            val timestamp = call.request.headers["X-BMS-Timestamp"]
            val signature = call.request.headers["X-BMS-Signature"]
            val answer = CrmExtensions.withEnabledTenant(call, access, company, HttpStatusCode.Forbidden) { tenant ->
                val settings = CrmWordPress.load(tenant)
                if (!settings.enabled || !CrmWordPress.validSignature(settings.secret, timestamp, signature, body)) return@withEnabledTenant "no"
                // Una peticion firmada que ya se acepto no se acepta otra vez dentro de la ventana de cinco minutos.
                if (!CrmWordPress.firstUse(company, signature.orEmpty())) return@withEnabledTenant "no"
                try {
                    CrmWordPress.handle(tenant, body.decodeToString()) { leadId -> CrmHost.notifyNewLead(tenant, leadId) }
                } catch (failure: Exception) {
                    CrmWordPress.forget(company, signature.orEmpty())
                    CrmWordPress.recordError(tenant, failure.message ?: failure.javaClass.simpleName)
                    return@withEnabledTenant "error"
                }
                "yes"
            } ?: return@post
            when (answer) {
                "yes" -> call.respond(HttpStatusCode.OK)
                "no" -> call.respond(HttpStatusCode.Forbidden)
                // El plugin guarda el evento y lo reintenta.
                else -> call.respond(HttpStatusCode.ServiceUnavailable)
            }
        }
    }

    override val extensionId: String get() = WordPressExtensionId

    // Las herramientas de la fuente de importacion (import_leadspro) y las de los ajustes y las propiedades; el CRM coloca cada una donde estaba.
    override val mcpTools: List<McpTool> get() = WordPressImport.mcpTools + WordPressMcpTools.tools

    // ---- CrmScreenProvider: la busqueda de propiedades (pantalla "properties" de siempre, con su alias) ----

    private const val PropertiesScreen = "wordpress_properties"

    override val sections = listOf(CrmExtensionSection(PropertiesScreen, msg("Propiedades"), CrmPermissionIds.Manage, inMenu = false))

    override val screenAliases = mapOf("properties" to PropertiesScreen)

    private fun visibleLead(context: CrmScreenContext, raw: String?): CrmLead? = raw?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        ?.let { CrmHost.lead(context.tenant, it) }?.takeIf { context.scope.canSee(it.interestId, it.ownerUserIds) }

    override fun screen(context: CrmScreenContext, screen: String, params: Map<String, String>, submitted: Map<String, String>?): List<UiNode> {
        val lead = visibleLead(context, params["lead"]) ?: return emptyList()
        return WordPressScreens.properties(context, lead, params)
    }

    override fun action(context: CrmScreenContext, actor: CrmActor, screen: String, op: String, params: Map<String, String>, values: Map<String, String>): CrmExtensionActionResult {
        if (op != "link") return CrmExtensionActionResult(screen, UiNotice(tr("Accion desconocida."), UiTone.Danger))
        val tenant = context.tenant
        val lead = visibleLead(context, params["lead"]) ?: return CrmExtensionActionResult("leads", UiNotice(tr("Ese lead ya no esta disponible."), UiTone.Warning), emptyMap())
        val back = params - setOf("op", "listing")
        val listingId = params["listing"]?.toLongOrNull() ?: return CrmExtensionActionResult("properties", UiNotice(tr("Propiedad invalida."), UiTone.Danger), back)
        val notice = try {
            val listing = CrmWordPress.listing(tenant, listingId)
            CrmWordPress.linkListing(tenant, lead.id, listing, "Propiedad vinculada por ${actor.name}: ${listing.title}.", actor)
            UiNotice(tr("{0} vinculada a {1}.", listing.title, lead.name), UiTone.Success)
        } catch (failure: CrmWordPressException) {
            UiNotice(failure.message.orEmpty(), UiTone.Danger)
        }
        return CrmExtensionActionResult("properties", notice, back)
    }

    // ---- CrmIntegrationProvider: la tarjeta y las operaciones de Configuracion > Integraciones ----

    override val integrationOps: Set<String> get() = setOf("wpSave", "wpSecret", "wpPing", "wpAgentsSync", "wpAgentsSave")

    override fun integrationCards(context: CrmScreenContext, params: Map<String, String>, submitted: Map<String, String>?): List<UiNode> =
        WordPressScreens.settings(context, params["secret"])

    override fun integrationAction(context: CrmScreenContext, actor: CrmActor, op: String, params: Map<String, String>, values: Map<String, String>): CrmExtensionActionResult {
        val tenant = context.tenant
        fun done(notice: UiNotice, targetParams: Map<String, String> = params - "op", submitted: Map<String, String>? = null) =
            CrmExtensionActionResult("integrations", notice, targetParams, submitted)
        return when (op) {
            "wpSave" -> {
                try {
                    WordPressSettingsStore.saveForm(CrmHost, tenant, values, actor.activity)
                } catch (failure: CrmValidationException) {
                    return done(UiNotice(failure.message.orEmpty(), UiTone.Danger), emptyMap())
                }
                done(UiNotice(tr("WordPress guardado."), UiTone.Success), emptyMap())
            }
            "wpSecret" -> {
                val secret = try {
                    WordPressSettingsStore.newSecret(CrmHost, tenant, actor.activity)
                } catch (failure: CrmValidationException) {
                    return done(UiNotice(failure.message.orEmpty(), UiTone.Danger), emptyMap())
                }
                done(UiNotice(tr("Secreto nuevo generado; pegalo en el plugin."), UiTone.Success), mapOf("secret" to secret))
            }
            "wpPing" -> {
                val notice = try {
                    UiNotice(tr("Conexion correcta: {0}.", CrmWordPress.ping(tenant)), UiTone.Success)
                } catch (failure: CrmWordPressException) {
                    WordPressSettingsStore.recordError(tenant, failure.message.orEmpty())
                    UiNotice(failure.message.orEmpty(), UiTone.Danger)
                }
                done(notice, emptyMap())
            }
            "wpAgentsSync" -> {
                val notice = try {
                    UiNotice(tr("{0} agente(s) del sitio sincronizados.", CrmWordPress.syncAgents(tenant, context.users, CrmHost.userNotifyEmails(tenant), actor.activity)), UiTone.Success)
                } catch (failure: CrmWordPressException) {
                    UiNotice(failure.message.orEmpty(), UiTone.Danger)
                }
                done(notice, emptyMap())
            }
            "wpAgentsSave" -> {
                WordPressSettingsStore.agents(tenant).forEach { agent ->
                    val chosen = values["agent_${agent.wpUserId}"] ?: return@forEach
                    WordPressSettingsStore.mapAgent(tenant, agent.wpUserId, context.users.firstOrNull { it.name == chosen }?.id, actor.activity)
                }
                done(UiNotice(tr("Agentes guardados."), UiTone.Success), emptyMap())
            }
            else -> done(UiNotice(tr("Accion desconocida."), UiTone.Danger))
        }
    }

    override fun describeIntegration(tenant: Connection, into: JsonObjectBuilder) {
        val wordPress = WordPressSettingsStore.load(CrmHost, tenant)
        val users = CrmHost.users(tenant)
        into.put("wordpress", buildJsonObject {
            put("enabled", wordPress.enabled)
            put("siteUrl", wordPress.siteUrl?.let(::JsonPrimitive) ?: JsonNull)
            put("secretConfigured", !wordPress.secret.isNullOrBlank())
            put("siteName", wordPress.siteName)
            put("ready", wordPress.ready)
            put("lastEventAt", wordPress.lastEventAt?.toString()?.let(::JsonPrimitive) ?: JsonNull)
            if (wordPress.lastError.isNotEmpty()) put("lastError", wordPress.lastError)
            putJsonArray("agents") {
                WordPressSettingsStore.agents(tenant).forEach { agent ->
                    add(buildJsonObject {
                        put("wpUserId", agent.wpUserId)
                        put("name", agent.name)
                        put("email", agent.email)
                        put("user", agent.userId?.let { id -> users.firstOrNull { it.id == id }?.name ?: "Usuario sin acceso al CRM" }?.let(::JsonPrimitive) ?: JsonNull)
                    })
                }
            }
        })
    }

    // ---- CrmLeadProvider: el bloque de intereses de la ficha, la venta y las propiedades de una importacion ----

    override val leadBlockSlot: String get() = "items"

    override fun leadBlock(context: CrmScreenContext, lead: CrmLead, canEdit: Boolean): UiNode? = WordPressScreens.items(context, lead, canEdit)

    override val itemSource: String get() = WordPressPluginInfo.Source

    override fun itemSold(tenant: Connection, item: CrmItem, price: BigDecimal?, date: LocalDate, actor: CrmActor) {
        CrmWordPress.markSold(tenant, item.externalId.toLong(), price, date, actor.activity)
    }

    override fun importListing(tenant: Connection, leadId: UUID, element: JsonElement, actor: CrmActor) {
        WpListings.parse(element)?.let { CrmWordPress.linkListing(tenant, leadId, it, null, actor) }
    }

    // ---- CrmListingProvider: el catalogo de propiedades del sitio, para quien lo consuma (inmobiliaria) ----

    override fun listingsActive(tenant: Connection): Boolean = WordPressSettingsStore.load(CrmHost, tenant).ready && CrmHost.extensionEnabled(tenant, WordPressExtensionId)

    override fun listing(tenant: Connection, id: Long): CrmListing = CrmWordPress.listing(tenant, id)

    override fun markListingSold(tenant: Connection, id: Long, price: BigDecimal?, date: LocalDate, actor: com.ideasdeveloper.bms.server.activity.ActivityActor) =
        CrmWordPress.markSold(tenant, id, price, date, actor)

    // ---- Desinstalación ----

    override fun uninstallPreview(context: ExtensionContext): List<UninstallItem> {
        val tenant = context.tenant
        val properties = CrmExtensions.count(tenant, "SELECT count(*) FROM crm_lead_items WHERE source = ?", CrmWordPress.Source)
        return listOf(
            CrmExtensions.item(null, tr("Conexion con el sitio y secreto del plugin (se borran)"), CrmExtensions.count(tenant, "SELECT count(*) FROM ${WordPressSettingsStore.SettingsTable} WHERE enabled OR coalesce(secret, '') <> '' OR coalesce(site_url, '') <> ''"), "delete"),
            CrmExtensions.item(null, tr("Agentes del sitio y su vinculo con usuarios"), CrmExtensions.count(tenant, "SELECT count(*) FROM ${WordPressSettingsStore.AgentsTable}"), "delete"),
            CrmExtensions.item(LinkedPropertiesOption, tr("Propiedades del sitio vinculadas a los leads"), properties, UninstallDefault.Keep),
        )
    }

    override fun uninstall(context: ExtensionContext, choices: Map<String, String>) {
        val tenant = context.tenant
        // Los ajustes y los agentes viven en las tablas de la extension: se borran sus filas.
        CrmExtensions.update(tenant, "DELETE FROM ${WordPressSettingsStore.SettingsTable} WHERE id = 1")
        CrmExtensions.update(tenant, "DELETE FROM ${WordPressSettingsStore.AgentsTable}")
        if (choices[LinkedPropertiesOption] == UninstallDefault.Delete) {
            CrmExtensions.update(tenant, "DELETE FROM crm_lead_items WHERE source = ?", CrmWordPress.Source)
        }
    }
}

/** Punto de entrada que el servidor instancia al cargar el paquete de la extension. */
class WordpressServerExtensionProvider : ServerExtensionProvider {
    override fun create(): ServerExtension = CrmWordPressExtension
}
