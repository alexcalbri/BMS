package com.ideasdeveloper.bms.extensions.meta

import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import com.ideasdeveloper.bms.modules.crm.api.CrmChannel
import com.ideasdeveloper.bms.modules.crm.api.CrmChannelProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionActionResult
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionSection
import com.ideasdeveloper.bms.modules.crm.api.CrmIntegrationProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmScreenContext
import com.ideasdeveloper.bms.modules.crm.api.CrmScreenProvider
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiTone
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionPermissions
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensions
import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.server.extensions.ExtensionAccess
import com.ideasdeveloper.bms.server.extensions.ExtensionContext
import com.ideasdeveloper.bms.server.extensions.ExtensionManifest
import com.ideasdeveloper.bms.server.extensions.ExtensionPermissions
import com.ideasdeveloper.bms.server.extensions.ExtensionSource
import com.ideasdeveloper.bms.server.extensions.ExtensionSourceType
import com.ideasdeveloper.bms.server.extensions.ExtensionUninstallDefinition
import com.ideasdeveloper.bms.server.extensions.ServerExtension
import com.ideasdeveloper.bms.server.extensions.ServerExtensionProvider
import com.ideasdeveloper.bms.server.extensions.UninstallItem
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiJson
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.sql.Connection
import java.sql.SQLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Id de esta extension (manifiesto, tablas ext_meta__*, estado en la empresa). */
internal const val MetaExtensionId = "meta"

/**
 * Extension "meta": WhatsApp, Messenger e Instagram (app propia de la empresa o app del servidor). Sus rutas cuelgan de
 * /modules/crm/extensions/meta: el webhook de la app del servidor (una sola URL para todas las empresas, que reparte cada evento
 * a la empresa que conecto la pagina o el numero), el webhook de la app propia de una empresa y la pagina de conexion.
 * Sus datos viven en las tablas ext_meta__* de cada empresa.
 */
object CrmMetaExtension : ServerExtension, CrmScreenProvider, CrmIntegrationProvider, CrmChannelProvider {
    // Debe coincidir con extension.json (el cargador compara id, modulo y version).
    override val manifest = ExtensionManifest(
        id = MetaExtensionId,
        module = "crm",
        displayName = "Meta (WhatsApp, Messenger e Instagram)",
        description = "Recibe y responde mensajes de WhatsApp, Messenger e Instagram en el CRM, con la app de Meta de la empresa o la del servidor.",
        version = "2.0.0",
        minModuleVersion = "0.40.0", // the CRM with its crm.api (CRM_EXTENSION_API.md)
        source = ExtensionSource(
            ExtensionSourceType.GitHub,
            "https://github.com/alexcalbri/bms/tree/0000000000000000000000000000000000000000/extensions/meta",
        ),
        permissions = listOf(
            ExtensionPermissions.NetworkOutboundPrefix + "graph.facebook.com",
            ExtensionPermissions.SecretsWrite,
            ExtensionPermissions.WebhookPublic,
            CrmExtensionPermissions.LeadsCreate,
            CrmExtensionPermissions.LeadsUpdate,
            CrmExtensionPermissions.MessagesWrite,
        ),
        // Las conexiones se guardan en ext_meta__settings y se editan en las pantallas del CRM: ninguno es obligatorio para activarla.
        settings = emptyList(),
        migrations = listOf("migrations/V001__settings.sql"),
        // Las conexiones se borran siempre y las conversaciones se conservan siempre: no hay nada que preguntar.
        uninstall = ExtensionUninstallDefinition(emptyList()),
    )

    override val migrationPaths = listOf("extensions/meta/migrations/V001__settings.sql")

    override val runtimeTables = listOf(
        CrmMeta.SettingsTable, CrmMeta.LogTable, CrmMetaServer.ServerAppTable, CrmMetaServer.RoutesTable, CrmMetaServer.TicketsTable,
    )

    override fun routes(route: Route, access: ExtensionAccess) {
        // El espacio y las rutas del servidor se abren con el servicio de modulos del Core (antes lo ponia el modulo CRM).
        CrmMetaServer.access = access.modules
        // ---- App de Meta del servidor: una URL para todas las empresas ----
        route.get("/webhook") {
            val query = call.request.queryParameters
            val challenge = withContext(Dispatchers.IO) {
                runCatching {
                    CrmMetaServer.withServerWorkspace { server ->
                        CrmMetaServer.verify(CrmMetaServer.loadApp(server), query["hub.mode"], query["hub.verify_token"], query["hub.challenge"]).also {
                            CrmMeta.log(server, if (it != null) "verificacion_ok" else "verificacion_rechazada", "app del servidor")
                        }
                    }
                }.getOrNull()
            } ?: return@get call.respond(HttpStatusCode.Forbidden)
            call.respondText(challenge, ContentType.Text.Plain)
        }
        route.post("/webhook") {
            val body = CrmExtensions.readBody(call) ?: return@post
            val signature = call.request.headers["X-Hub-Signature-256"]
            // Cada evento llega solo a la empresa de su pagina o numero, y solo si tiene la extension activa.
            val status = withContext(Dispatchers.IO) { runCatching { CrmMetaServer.dispatch(body, signature) { company -> access.enabledTenant(company) } }.getOrDefault(500) }
            call.respond(HttpStatusCode.fromValue(status))
        }
        // Meta llama a estas dos con un signed_request cuando alguien quita la app o pide borrar sus datos.
        route.post("/deauthorize") {
            val signed = (MetaBodies.readForm(call) ?: return@post)["signed_request"]
            val forgotten = withContext(Dispatchers.IO) { runCatching { CrmMetaServer.forgetUser(signed) }.getOrNull() }
            call.respond(if (forgotten == null) HttpStatusCode.BadRequest else HttpStatusCode.OK)
        }
        route.post("/data-deletion") {
            val signed = (MetaBodies.readForm(call) ?: return@post)["signed_request"]
            withContext(Dispatchers.IO) { runCatching { CrmMetaServer.forgetUser(signed) }.getOrNull() }
                ?: return@post call.respond(HttpStatusCode.BadRequest)
            val code = CrmMetaServer.confirmationCode()
            val answer = buildJsonObject {
                put("url", "${CrmExtensions.publicBase(call)}${CrmMetaServer.DeletionStatusPath}?id=$code")
                put("confirmation_code", code)
            }
            call.respondText(answer.toString(), ContentType.Application.Json)
        }
        route.get("/deletion") {
            call.respondText(
                tr("Los tokens y la conexion con Meta de esta persona se eliminaron del CRM. Codigo: {0}", call.request.queryParameters["id"].orEmpty().filter { it.isLetterOrDigit() }.take(40)),
                ContentType.Text.Plain,
            )
        }

        // ---- Pagina de conexion de la empresa con la app del servidor ----
        route.route("/connect/{company}") {
            get {
                val company = call.parameters["company"].orEmpty()
                val ticket = call.request.queryParameters["t"].orEmpty()
                val page = call.connectTenant(access, company, ticket) { _, app -> CrmMetaServer.connectPage(app, company, ticket) } ?: return@get
                call.response.header("Cache-Control", "no-store")
                call.respondText(page, ContentType.Text.Html)
            }
            post("/{step}") {
                val company = call.parameters["company"].orEmpty()
                val values = runCatching { UiJson.parseToJsonElement(MetaBodies.readText(call) ?: return@post).jsonObject.mapValues { it.value.jsonPrimitive.contentOrNull.orEmpty() } }
                    .getOrNull().orEmpty()
                val outcome = call.connectTenant(access, company, values["t"]) { tenant, app ->
                    val step = call.parameters["step"]
                    val result = try {
                        when (step) {
                            "pages" -> if (app.pagesConfigId == null) CrmMetaServer.Outcome(false, tr("Messenger e Instagram no estan habilitados en la app del servidor."))
                            else CrmMetaServer.connectLogin(tenant, company, app, values["code"].orEmpty())
                            "page" -> CrmMetaServer.choosePage(tenant, company, values["pageId"].orEmpty())
                            "whatsapp" -> if (app.whatsAppConfigId == null) CrmMetaServer.Outcome(false, tr("WhatsApp no esta habilitado en la app del servidor."))
                            else CrmMetaServer.connectWhatsApp(
                                tenant, company, app, values["code"].orEmpty(), values["wabaId"].orEmpty(),
                                values["phoneNumberId"].orEmpty(), values["pin"],
                            )
                            else -> CrmMetaServer.Outcome(false, tr("Paso desconocido."))
                        }
                    } catch (failure: CrmMetaException) {
                        CrmMeta.log(tenant, "conexion_error", failure.message.orEmpty())
                        CrmMetaServer.Outcome(false, failure.message.orEmpty())
                    } catch (failure: CrmValidationException) {
                        // Por ejemplo, no se pueden guardar secretos sin la llave maestra del servidor.
                        CrmMetaServer.Outcome(false, failure.message.orEmpty())
                    }
                    // El enlace es de una sola conexion: se gasta cuando un paso conecta (si solo devolvio paginas para elegir, sigue valido).
                    if (result.ok && result.pages.isEmpty() && step in setOf("pages", "page", "whatsapp")) CrmMetaServer.consumeTicket(tenant, values["t"])
                    result
                } ?: return@post
                val answer = buildJsonObject {
                    put("ok", outcome.ok)
                    put("message", outcome.message)
                    put("pages", JsonArray(outcome.pages.map { page ->
                        buildJsonObject {
                            put("id", page.id)
                            put("name", page.name)
                            put("instagram", page.instagram)
                        }
                    }))
                }
                call.respondText(answer.toString(), ContentType.Application.Json)
            }
        }

        // ---- App de Meta propia de una empresa: la empresa va en la URL y cada llamada se autentica con su App Secret ----
        route.get("/{company}/webhook") {
            val company = call.parameters["company"].orEmpty()
            val query = call.request.queryParameters
            val challenge = CrmExtensions.withEnabledTenant(call, access, company, HttpStatusCode.Forbidden) { tenant ->
                val settings = CrmMeta.load(tenant)
                CrmMeta.verify(settings, query["hub.mode"], query["hub.verify_token"], query["hub.challenge"]).also {
                    CrmMeta.log(tenant, if (it != null) "verificacion_ok" else "verificacion_rechazada")
                }
            } ?: return@get
            if (challenge.isEmpty()) return@get call.respond(HttpStatusCode.Forbidden)
            call.respondText(challenge, ContentType.Text.Plain)
        }
        route.post("/{company}/webhook") {
            val company = call.parameters["company"].orEmpty()
            val body = CrmExtensions.readBody(call) ?: return@post
            val signature = call.request.headers["X-Hub-Signature-256"]
            val accepted = CrmExtensions.withEnabledTenant(call, access, company, HttpStatusCode.Forbidden) { tenant ->
                val settings = CrmMeta.load(tenant)
                if (!settings.enabled || !CrmMeta.validSignature(settings.appSecret, signature, body)) {
                    CrmMeta.log(tenant, "firma_rechazada", if (settings.appSecret.isNullOrBlank()) "App Secret vacio" else "firma invalida o ausente")
                    return@withEnabledTenant false
                }
                // Meta disables subscriptions that keep failing: errors of one message are logged, the answer stays 200.
                try {
                    val stored = CrmMeta.handle(tenant, settings, CrmMeta.parse(body.decodeToString(), settings.instagramAccountId)) { leadId -> CrmHost.notifyNewLead(tenant, leadId) }
                    CrmMeta.log(tenant, "evento", "guardados=$stored")
                } catch (failure: Exception) {
                    CrmMeta.log(tenant, "error", failure.message ?: failure.javaClass.simpleName)
                }
                true
            } ?: return@post
            if (accepted) call.respond(HttpStatusCode.OK) else call.respond(HttpStatusCode.Forbidden)
        }
    }

    // ---- CrmScreenProvider: solo para aportar las herramientas MCP; no tiene pantallas propias ----

    override val extensionId: String get() = MetaExtensionId

    override val sections: List<CrmExtensionSection> get() = emptyList()

    override val mcpTools: List<McpTool> get() = MetaMcpTools.tools

    override fun screen(context: CrmScreenContext, screen: String, params: Map<String, String>, submitted: Map<String, String>?): List<UiNode> = emptyList()

    override fun action(context: CrmScreenContext, actor: CrmActor, screen: String, op: String, params: Map<String, String>, values: Map<String, String>) =
        CrmExtensionActionResult("integrations", UiNotice(tr("Accion desconocida."), UiTone.Danger))

    // ---- CrmChannelProvider: WhatsApp, Messenger e Instagram ----

    override val channels: List<CrmChannel> get() = listOf(CrmWhatsAppChannel, CrmPageChannel("messenger", "Messenger"), CrmPageChannel("instagram", "Instagram"))

    // ---- CrmIntegrationProvider: la tarjeta y las operaciones de Configuracion > Integraciones ----

    private fun cardData(context: CrmScreenContext) = MetaCardData(
        settings = CrmMeta.loadIfInstalled(context.tenant),
        serverApp = CrmMetaServer.app(),
        isServerWorkspace = context.permissions.serverOwner && CrmMetaServer.serverWorkspace() == context.permissions.companyCode,
        publicBase = context.publicBase,
        companyCode = context.permissions.companyCode,
        recent = CrmMeta.recentIfInstalled(context.tenant),
        formValues = CrmMeta::toFormValues,
        appFormValues = CrmMetaServer::appFormValues,
    )

    override val integrationOps: Set<String> get() = setOf("metaSave", "metaServerApp", "metaMode", "metaLink", "metaDisconnect", "metaServerOptions", "metaNumber")

    override fun integrationCards(context: CrmScreenContext, params: Map<String, String>, submitted: Map<String, String>?): List<UiNode> =
        MetaScreens.card(cardData(context), submitted, pickers = params["numbers"], link = params["link"])

    // Numbers of the WhatsApp account for the screen (id|number|name|platform;...), so the CRM number can be chosen.
    private fun metaNumbers(setup: MetaSetup): Map<String, String> =
        if (setup.numbers.isEmpty()) emptyMap()
        else mapOf("numbers" to setup.numbers.joinToString(";") { listOf(it.id, it.number, it.name, it.platform).joinToString("|") { part -> part.replace(";", ",").replace("|", "/") } })

    override fun integrationAction(context: CrmScreenContext, actor: CrmActor, op: String, params: Map<String, String>, values: Map<String, String>): CrmExtensionActionResult {
        val tenant = context.tenant
        val permissions = context.permissions
        val publicBase = context.publicBase
        fun done(notice: UiNotice, targetParams: Map<String, String> = params - "op", submitted: Map<String, String>? = null) =
            CrmExtensionActionResult("integrations", notice, targetParams, submitted)
        return when (op) {
            "metaSave" -> {
                val merged = try {
                    CrmMeta.merge(CrmMeta.loadIfInstalled(tenant), values)
                } catch (failure: CrmValidationException) {
                    return done(UiNotice(failure.message.orEmpty(), UiTone.Danger), emptyMap(), values)
                }
                CrmMeta.save(tenant, merged, actor.activity)
                // Saving connects everything at once: page token and Instagram, and the WhatsApp account.
                if (!merged.enabled || merged.systemToken == null) return done(UiNotice(tr("Meta guardado."), UiTone.Success), emptyMap())
                val setup = CrmMeta.setup(tenant, merged, actor.activity)
                done(UiNotice(tr("Meta guardado. {0}", setup.notice).trim(), if (setup.problems.isEmpty()) UiTone.Success else UiTone.Warning),
                    metaNumbers(setup),
                )
            }
            "metaServerApp" -> {
                // Only the server owner, from the server workspace, configures the server app.
                if (!permissions.serverOwner || CrmMetaServer.serverWorkspace() != permissions.companyCode) {
                    return done(UiNotice(tr("Solo el dueno del servidor configura la app de Meta del servidor, desde el espacio del servidor."), UiTone.Danger), emptyMap())
                }
                val app = try {
                    CrmMetaServer.mergeApp(CrmMetaServer.loadApp(tenant), values)
                } catch (failure: CrmValidationException) {
                    return done(UiNotice(failure.message.orEmpty(), UiTone.Danger), emptyMap(), values)
                }
                CrmMetaServer.saveApp(tenant, app, actor.activity)
                done(UiNotice(if (app.enabled) tr("App de Meta del servidor guardada: las empresas ya pueden conectarse.") else tr("App de Meta del servidor guardada (desactivada)."), UiTone.Success), emptyMap())
            }
            "metaMode" -> {
                val mode = params["mode"].takeIf { it == OwnMode || it == ServerMode }
                    ?: return done(UiNotice(tr("Modo invalido."), UiTone.Danger), emptyMap())
                val current = CrmMeta.loadIfInstalled(tenant)
                if (mode == ServerMode && CrmMetaServer.app()?.ready != true) {
                    return done(UiNotice(tr("El servidor no tiene una app de Meta activa."), UiTone.Warning), emptyMap())
                }
                if (mode != current.connectionMode) {
                    // Tokens of one mode are useless in the other: the company connects again.
                    if (current.serverMode) CrmMetaServer.disconnect(tenant, permissions.companyCode, actor.activity)
                    CrmMeta.save(
                        tenant,
                        CrmMeta.loadIfInstalled(tenant).copy(
                            connectionMode = mode, enabled = false, appSecret = null, verifyToken = null, systemToken = null,
                            pageId = null, pageName = null, pageToken = null, instagramAccountId = null, instagramUsername = null,
                            wabaId = null, phoneNumberId = null, messengerToken = null, instagramToken = null, sharedTokens = true,
                            oauthToken = null, metaUserId = null,
                        ),
                        actor.activity,
                    )
                    CrmMeta.log(tenant, "modo", if (mode == ServerMode) "app del servidor" else "app propia")
                }
                done(UiNotice(if (mode == ServerMode) tr("Ahora conecta la empresa con Meta.") else tr("Configura la app propia de la empresa."), UiTone.Success), emptyMap())
            }
            "metaLink" -> {
                if (CrmMetaServer.app()?.ready != true) return done(UiNotice(tr("El servidor no tiene una app de Meta activa."), UiTone.Warning), emptyMap())
                val ticket = CrmMetaServer.newTicket(tenant, actor.name)
                done(UiNotice(tr("Abre la ventana de Meta, inicia sesion y elige la pagina y el numero. El enlace vence en 30 minutos."), UiTone.Info),
                    mapOf("link" to MetaPaths.connectUrl(publicBase, permissions.companyCode, ticket)),
                )
            }
            "metaDisconnect" -> {
                CrmMetaServer.disconnect(tenant, permissions.companyCode, actor.activity)
                done(UiNotice(tr("Meta desconectado: ya no se reciben ni se envian mensajes por WhatsApp, Messenger ni Instagram."), UiTone.Success), emptyMap())
            }
            "metaServerOptions" -> {
                CrmMeta.save(tenant, CrmMeta.loadIfInstalled(tenant).copy(recordEchoes = values["recordEchoes"] == "true"), actor.activity)
                done(UiNotice(tr("Opciones de Meta guardadas."), UiTone.Success), emptyMap())
            }
            "metaNumber" -> {
                val id = params["id"].orEmpty().takeIf { it.matches(Regex("^[0-9]{1,64}$")) }
                    ?: return done(UiNotice(tr("Numero invalido."), UiTone.Danger), emptyMap())
                CrmMeta.save(tenant, CrmMeta.loadIfInstalled(tenant).copy(phoneNumberId = id), actor.activity)
                done(UiNotice(tr("Numero de WhatsApp guardado."), UiTone.Success), emptyMap())
            }
            else -> done(UiNotice(tr("Accion desconocida."), UiTone.Danger))
        }
    }

    override fun describeIntegration(tenant: Connection, into: JsonObjectBuilder) {
        val meta = CrmMeta.loadIfInstalled(tenant)
        into.put("meta", buildJsonObject {
            put("enabled", meta.enabled)
            put("appSecretConfigured", !meta.appSecret.isNullOrBlank())
            put("verifyTokenConfigured", !meta.verifyToken.isNullOrBlank())
            put("systemTokenConfigured", !meta.systemToken.isNullOrBlank())
            put("pageId", meta.pageId?.let(::JsonPrimitive) ?: JsonNull)
            put("pageName", meta.pageName?.let(::JsonPrimitive) ?: JsonNull)
            put("sharedPageAccess", meta.sharedTokens)
            if (!meta.sharedTokens) {
                put("messengerTokenConfigured", !meta.messengerToken.isNullOrBlank())
                put("instagramTokenConfigured", !meta.instagramToken.isNullOrBlank())
            }
            put("pageConnected", meta.sharedTokens && meta.pageToken != null)
            put("messengerReady", meta.ready("messenger"))
            put("instagramAccountId", meta.instagramAccountId?.let(::JsonPrimitive) ?: JsonNull)
            put("instagramUsername", meta.instagramUsername?.let(::JsonPrimitive) ?: JsonNull)
            put("instagramReady", meta.ready("instagram") && meta.instagramAccountId != null)
            put("wabaId", meta.wabaId?.let(::JsonPrimitive) ?: JsonNull)
            put("phoneNumberId", meta.phoneNumberId?.let(::JsonPrimitive) ?: JsonNull)
            put("whatsAppReady", meta.whatsAppReady)
            put("recordEchoes", meta.recordEchoes)
        })
    }

    // Tenant de una empresa para la pagina de conexion, tras revisar su enlace y la app del servidor.
    private suspend fun <T> ApplicationCall.connectTenant(
        access: ExtensionAccess,
        company: String,
        ticket: String?,
        block: (Connection, CrmMetaServerApp) -> T,
    ): T? {
        val app = withContext(Dispatchers.IO) { CrmMetaServer.app() }?.takeIf { it.ready }
        if (app == null) {
            respondText(tr("La app de Meta del servidor no esta activa."), ContentType.Text.Plain, HttpStatusCode.NotFound)
            return null
        }
        val connection = withContext(Dispatchers.IO) { access.enabledTenant(company) }
        if (connection == null) {
            respond(HttpStatusCode.NotFound)
            return null
        }
        return try {
            connection.use { tenant ->
                withContext(Dispatchers.IO) {
                    if (!CrmMetaServer.validTicket(tenant, ticket)) null else block(tenant, app)
                }
            } ?: run {
                respondText(tr("El enlace vencio o no es valido: abre otra vez la conexion desde Integraciones."), ContentType.Text.Plain, HttpStatusCode.Forbidden)
                null
            }
        } catch (failure: SQLException) {
            respond(HttpStatusCode.InternalServerError)
            null
        }
    }

    // ---- Desinstalar ----

    private val messageChannels = "('whatsapp', 'messenger', 'instagram')"

    override fun uninstallPreview(context: ExtensionContext): List<UninstallItem> {
        val tenant = context.tenant
        val connections = CrmExtensions.count(
            tenant,
            "SELECT (CASE WHEN coalesce(page_id, '') <> '' THEN 1 ELSE 0 END) + (CASE WHEN coalesce(instagram_account_id, '') <> '' THEN 1 ELSE 0 END) + " +
                "(CASE WHEN coalesce(phone_number_id, '') <> '' THEN 1 ELSE 0 END) FROM ${CrmMeta.SettingsTable} WHERE id = 1",
        )
        return listOf(
            CrmExtensions.item(null, tr("Conexiones de pagina, Instagram y numero de WhatsApp (se borran con sus tokens y secretos)"), connections, "delete"),
            CrmExtensions.item(null, tr("Registro de eventos de Meta"), CrmExtensions.count(tenant, "SELECT count(*) FROM ${CrmMeta.LogTable}"), "delete"),
            CrmExtensions.item(null, tr("Mensajes de WhatsApp, Messenger e Instagram de los leads (se conservan)"), CrmExtensions.count(tenant, "SELECT count(*) FROM crm_messages WHERE channel IN $messageChannels"), "keep"),
        )
    }

    override fun uninstall(context: ExtensionContext, choices: Map<String, String>) {
        val tenant = context.tenant
        // Las conexiones y sus secretos se borran: la fila de ajustes se elimina (sin fila, Meta se ve apagado).
        CrmExtensions.update(tenant, "DELETE FROM ${CrmMeta.SettingsTable} WHERE id = 1")
        // Por lotes, para no tener una transaccion larga ni bloqueos grandes.
        do {
            val deleted = CrmExtensions.update(tenant, "DELETE FROM ${CrmMeta.LogTable} WHERE ctid IN (SELECT ctid FROM ${CrmMeta.LogTable} LIMIT 5000)")
        } while (deleted >= 5000)
        CrmExtensions.update(tenant, "DELETE FROM ${CrmMetaServer.TicketsTable}")
    }

    // Despues del commit y fuera de la transaccion de la empresa: la pagina y el numero dejan de llegar a ella (rutas del espacio del
    // servidor). Si falla, el webhook los ignora igual porque la extension ya no esta activa aqui.
    override fun afterUninstall(companyCode: String) {
        try {
            CrmMetaServer.withServerWorkspace { server -> CrmMetaServer.release(server, companyCode) }
        } catch (failure: Exception) {
            org.slf4j.LoggerFactory.getLogger("MetaServerExtension").warn("No se liberaron las rutas de Meta de {}: {}", companyCode, failure.message)
        }
    }
}

/** Punto de entrada que el servidor instancia al cargar el paquete de la extension. */
class MetaServerExtensionProvider : ServerExtensionProvider {
    override fun create(): ServerExtension = CrmMetaExtension
}
