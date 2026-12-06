package com.ideasdeveloper.bms.extensions.encuentra24

import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionActionResult
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionPermissions
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionSection
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensions
import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.api.CrmInbound
import com.ideasdeveloper.bms.modules.crm.api.CrmIntegrationProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmLeadProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmScreenContext
import com.ideasdeveloper.bms.modules.crm.api.CrmScreenProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.server.activity.ActivityActor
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
import java.time.Duration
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
import java.sql.Connection
import java.time.LocalDate
import java.util.UUID

/** Id de esta extension (manifiesto, tablas ext_encuentra24__*, estado en la empresa). */
internal const val Encuentra24ExtensionId = "encuentra24"

/** Extension "encuentra24": importa cada 5 minutos los contactos de los anuncios de la empresa como leads. No tiene rutas publicas. */
object Encuentra24ServerExtension : ServerExtension, CrmScreenProvider, CrmIntegrationProvider, CrmLeadProvider {
    const val AdsOption = "ads"

    // Debe coincidir con extension.json (el cargador compara id, modulo y version).
    override val manifest = ExtensionManifest(
        id = Encuentra24ExtensionId,
        module = "crm",
        displayName = "Encuentra24",
        description = "Importa como leads los mensajes, chats y llamadas de los anuncios de Encuentra24 y deja el anuncio en los intereses del lead.",
        version = "2.0.1",
        minModuleVersion = "0.40.0", // the CRM with its crm.api (CRM_EXTENSION_API.md)
        source = ExtensionSource(
            ExtensionSourceType.GitHub,
            "https://github.com/alexcalbri/bms/tree/0000000000000000000000000000000000000000/extensions/encuentra24",
        ),
        permissions = listOf(
            ExtensionPermissions.NetworkOutboundPrefix + "www.encuentra24.com",
            ExtensionPermissions.SecretsWrite,
            CrmExtensionPermissions.LeadsCreate,
            CrmExtensionPermissions.LeadsUpdate,
            CrmExtensionPermissions.MessagesWrite,
            CrmExtensionPermissions.ItemsWrite,
        ),
        // Los ajustes se guardan en ext_encuentra24__settings y se editan en las pantallas del CRM: ninguno es obligatorio para activarla.
        settings = emptyList(),
        migrations = listOf("migrations/V001__settings.sql"),
        uninstall = ExtensionUninstallDefinition(
            listOf(
                ExtensionUninstallOption(AdsOption, "Anuncios de Encuentra24 vinculados a los leads", UninstallDefault.Keep),
            ),
        ),
    )

    override val migrationPaths = listOf("extensions/encuentra24/migrations/V001__settings.sql")

    override val runtimeTables = listOf(Encuentra24SettingsStore.Table)

    // ---- El trabajo periodico: importa los contactos cada 5 minutos en las empresas donde la extension esta activa y lista ----

    override val jobs = listOf(
        ModuleJob("encuentra24", Duration.ofMinutes(5)) { context ->
            val tenant = context.tenant
            if (active(tenant)) runCatching { CrmEncuentra24.syncAndNotify(tenant, null, ActivityActor.integration("Encuentra24")) }
        },
    )

    /** Encuentra24 activo en la empresa y con API key y slug: lo que decide si el trabajo periodico importa. */
    fun active(tenant: Connection): Boolean = CrmHost.extensionEnabled(tenant, Encuentra24ExtensionId) && Encuentra24SettingsStore.load(CrmHost, tenant).ready

    // ---- CrmScreenProvider: solo para aportar las herramientas MCP; no tiene pantallas propias ----

    override val extensionId: String get() = Encuentra24ExtensionId

    override val sections: List<CrmExtensionSection> get() = emptyList()

    override val mcpTools: List<McpTool> get() = Encuentra24McpTools.tools

    override fun screen(context: CrmScreenContext, screen: String, params: Map<String, String>, submitted: Map<String, String>?): List<UiNode> = emptyList()

    override fun action(context: CrmScreenContext, actor: CrmActor, screen: String, op: String, params: Map<String, String>, values: Map<String, String>) =
        CrmExtensionActionResult("integrations", UiNotice(tr("Accion desconocida."), UiTone.Danger))

    // ---- CrmIntegrationProvider: la tarjeta y las operaciones de Configuracion > Integraciones ----

    override val integrationOps: Set<String> get() = setOf("e24Save", "e24Sync")

    override fun integrationCards(context: CrmScreenContext, params: Map<String, String>, submitted: Map<String, String>?): List<UiNode> = Encuentra24Screens.card(context)

    override fun integrationAction(context: CrmScreenContext, actor: CrmActor, op: String, params: Map<String, String>, values: Map<String, String>): CrmExtensionActionResult {
        val tenant = context.tenant
        fun done(notice: UiNotice, targetParams: Map<String, String> = params - "op", submitted: Map<String, String>? = null) =
            CrmExtensionActionResult("integrations", notice, targetParams, submitted)
        return when (op) {
            "e24Save" -> {
                try {
                    Encuentra24SettingsStore.saveForm(CrmHost, tenant, values, actor.activity)
                } catch (failure: CrmValidationException) {
                    return done(UiNotice(failure.message.orEmpty(), UiTone.Danger), emptyMap(), values)
                }
                done(UiNotice(tr("Encuentra24 guardado."), UiTone.Success), emptyMap())
            }
            "e24Sync" -> {
                val from = values["fromDate"].orEmpty().trim().ifEmpty { null }?.let {
                    runCatching { LocalDate.parse(it) }.getOrNull()
                        ?: return done(UiNotice(tr("La fecha debe tener el formato AAAA-MM-DD."), UiTone.Danger), emptyMap())
                }
                val notice = try {
                    val result = CrmEncuentra24.syncAndNotify(tenant, from, ActivityActor.import(actor.activity))
                    UiNotice(tr("Encuentra24: {0}.", result), UiTone.Success)
                } catch (failure: CrmEncuentra24Exception) {
                    UiNotice(failure.message.orEmpty(), UiTone.Danger)
                }
                done(notice, emptyMap())
            }
            else -> done(UiNotice(tr("Accion desconocida."), UiTone.Danger))
        }
    }

    override fun describeIntegration(tenant: Connection, into: JsonObjectBuilder) {
        val e24 = Encuentra24SettingsStore.load(CrmHost, tenant)
        into.put("encuentra24", buildJsonObject {
            put("enabled", e24.enabled)
            put("apiKeyConfigured", !e24.apiKey.isNullOrBlank())
            put("slug", e24.slug?.let(::JsonPrimitive) ?: JsonNull)
            put("ready", e24.ready)
            put("lastSync", e24.lastSync?.toString()?.let(::JsonPrimitive) ?: JsonNull)
            if (e24.lastResult.isNotEmpty()) put("lastResult", e24.lastResult)
            if (e24.lastError.isNotEmpty()) put("lastError", e24.lastError)
        })
    }

    // ---- CrmLeadProvider: un mensaje entrante con el enlace de un anuncio lo agrega a los intereses del lead ----

    override fun onInbound(tenant: Connection, leadId: UUID, inbound: CrmInbound) {
        if (inbound.channel == Encuentra24Ads.Source) return
        if (!CrmHost.extensionEnabled(tenant, Encuentra24ExtensionId)) return
        Encuentra24Ads.fromText(inbound.message)?.let { ad -> CrmEncuentra24.rememberAd(CrmHost, tenant, leadId, ad.id, ad.url, "") }
    }

    override fun uninstallPreview(context: ExtensionContext): List<UninstallItem> {
        val tenant = context.tenant
        return listOf(
            CrmExtensions.item(null, tr("Conexion con Encuentra24 y su API key (se borran)"), CrmExtensions.count(tenant, "SELECT count(*) FROM ${Encuentra24SettingsStore.Table} WHERE enabled OR coalesce(api_key, '') <> ''"), "delete"),
            CrmExtensions.item(AdsOption, tr("Anuncios de Encuentra24 vinculados a los leads"), CrmExtensions.count(tenant, "SELECT count(*) FROM crm_lead_items WHERE source = ?", Encuentra24Ads.Source), UninstallDefault.Keep),
            CrmExtensions.item(null, tr("Leads y mensajes importados (se conservan)"), CrmExtensions.count(tenant, "SELECT count(*) FROM crm_messages WHERE channel = ?", Encuentra24Ads.Source), "keep"),
        )
    }

    override fun uninstall(context: ExtensionContext, choices: Map<String, String>) {
        val tenant = context.tenant
        // Los ajustes viven en la tabla de la extension: se borra su fila.
        CrmExtensions.update(tenant, "DELETE FROM ${Encuentra24SettingsStore.Table} WHERE id = 1")
        if (choices[AdsOption] == UninstallDefault.Delete) {
            CrmExtensions.update(tenant, "DELETE FROM crm_lead_items WHERE source = ?", Encuentra24Ads.Source)
        }
    }
}

/** Punto de entrada que el servidor instancia al cargar el paquete de la extension. */
class Encuentra24ServerExtensionProvider : ServerExtensionProvider {
    override fun create(): ServerExtension = Encuentra24ServerExtension
}
