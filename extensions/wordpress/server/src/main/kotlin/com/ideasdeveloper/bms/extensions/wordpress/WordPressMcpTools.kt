package com.ideasdeveloper.bms.extensions.wordpress

import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmPermissionIds
import com.ideasdeveloper.bms.modules.crm.api.CrmUser
import com.ideasdeveloper.bms.server.modules.McpPreviewRow
import com.ideasdeveloper.bms.server.modules.McpSchema
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.McpToolCall
import com.ideasdeveloper.bms.server.modules.McpToolException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Herramientas MCP de WordPress: ajustes del sitio (crm.settings) y busqueda, vinculo y venta de propiedades (crm.leads.manage).
 * Conservan los nombres y textos que tenian dentro del CRM (CRM_EXTENSION_API.md 2.4). El secreto del plugin solo se genera en la app.
 */
object WordPressMcpTools {
    private const val Confirm = " Confirma con el usuario antes."

    private val leadId = "lead" to McpSchema.uuid("Id del lead.")
    private val itemId = "item" to McpSchema.uuid("Id del elemento del lead (get_lead_items).")

    val tools = listOf(
        McpTool(
            name = "update_wordpress",
            title = "Cambiar integracion WordPress",
            description = "Activa o desactiva el sitio WordPress (plugin BMS Connector) y cambia su direccion. Solo cambia lo enviado. El secreto del plugin " +
                "se genera en la app.$Confirm",
            permission = CrmPermissionIds.Settings,
            // Sends something out of the company or changes where it goes (the assistant's confirmation card says so).
            outbound = true,
            preview = { call -> updateWordPressPreview(call) },
            inputSchema = McpSchema.obj(
                mapOf(
                    "enabled" to McpSchema.boolean("Activar WordPress."),
                    "siteUrl" to McpSchema.string("Direccion del sitio con https://; vacio la quita."),
                ),
            ),
        ) { call -> gated(call) { updateWordPress(call) } },
        McpTool(
            name = "wordpress_test",
            title = "Probar conexion con WordPress",
            description = "Comprueba la conexion con el plugin del sitio y devuelve su nombre y versiones.",
            permission = CrmPermissionIds.Settings,
            preview = { call -> wordPressTestPreview(call) },
            // Sends something out of the company (the assistant's confirmation card says so).
            outbound = true,
        ) { call -> gated(call) { wordPressTest(call) } },
        McpTool(
            name = "wordpress_sync_agents",
            title = "Sincronizar agentes del sitio",
            description = "Lee los agentes del sitio WordPress; los nuevos se vinculan al usuario del CRM con el mismo correo de avisos.",
            permission = CrmPermissionIds.Settings,
            preview = { call -> wordPressSyncPreview(call) },
            // Sends something out of the company (the assistant's confirmation card says so).
            outbound = true,
        ) { call -> gated(call) { wordPressSyncAgents(call) } },
        McpTool(
            name = "wordpress_map_agent",
            title = "Vincular agente del sitio",
            description = "Vincula un agente del sitio (wpUserId de get_integrations) a un usuario del CRM, que sera el usuario sugerido para asignar en sus leads (al aprobarlo se anade a los asignados).",
            permission = CrmPermissionIds.Settings,
            inputSchema = McpSchema.obj(
                mapOf(
                    "wpUserId" to McpSchema.integer("Id del agente en el sitio.", 1),
                    "user" to McpSchema.string("Nombre o id del usuario del CRM; vacio quita el vinculo."),
                ),
                required = listOf("wpUserId", "user"),
            ),
        ) { call -> gated(call) { wordPressMapAgent(call) } },
        McpTool(
            name = "search_properties",
            title = "Buscar propiedades del sitio",
            description = "Busca propiedades en el sitio WordPress por texto y rango de precio, 20 por pagina.",
            permission = CrmPermissionIds.Manage,
            readOnly = true,
            inputSchema = McpSchema.obj(
                mapOf(
                    "query" to McpSchema.string("Texto a buscar: zona, tipo, MLS..."),
                    "minPrice" to McpSchema.number("Precio minimo."),
                    "maxPrice" to McpSchema.number("Precio maximo."),
                    "page" to McpSchema.integer("Pagina.", 1, 100),
                ),
            ),
        ) { call -> gated(call) { searchProperties(call) } },
        McpTool(
            name = "link_property",
            title = "Vincular propiedad a un lead",
            description = "Agrega una propiedad del sitio (id de search_properties) a los intereses de un lead visible.",
            permission = CrmPermissionIds.Manage,
            inputSchema = McpSchema.obj(mapOf(leadId, "listing" to McpSchema.integer("Id de la propiedad en el sitio.", 1)), required = listOf("lead", "listing")),
        ) { call -> gated(call) { linkProperty(call) } },
        McpTool(
            name = "close_property_sale",
            title = "Cerrar venta de propiedad",
            description = "Cierra la venta de una propiedad del sitio vinculada a un lead: la marca vendida en el sitio web y en el lead, y gana el lead.$Confirm",
            permission = CrmPermissionIds.Manage,
            // Sends something out of the company or changes where it goes (the assistant's confirmation card says so).
            outbound = true,
            preview = { call -> closeSalePreview(call) },
            inputSchema = McpSchema.obj(
                mapOf(leadId, itemId, "price" to McpSchema.number("Precio de venta (opcional)."), "date" to McpSchema.date("Fecha de venta; por defecto hoy.")),
                required = listOf("lead", "item"),
            ),
        ) { call -> closeSale(call) },
    )

    private fun result(message: String) = buildJsonObject { put("result", message) }

    // Every error of the integration and the shared actions becomes a message the agent can act on.
    private fun <T> checked(block: () -> T): T = try {
        CrmHost.checked(block)
    } catch (failure: CrmWordPressException) {
        throw McpToolException(failure.message.orEmpty())
    }

    // The tool fails with a clear message when the extension is not active in the company.
    private inline fun gated(call: McpToolCall, block: () -> JsonElement): JsonElement {
        CrmHost.extensionInactiveReason(call.tenant, WordPressExtensionId)?.let { throw McpToolException(it) }
        return block()
    }

    private fun visibleLead(call: McpToolCall): CrmLead =
        CrmHost.lead(call.tenant, call.requiredUuid("lead"))
            ?.takeIf { CrmHost.scope(call.tenant, call.permissions).canSee(it.interestId, it.ownerUserIds) }
            ?: throw McpToolException("Lead no encontrado o no visible para el usuario.")

    private fun user(users: List<CrmUser>, wanted: String): CrmUser =
        users.firstOrNull { it.id.toString() == wanted || it.name.equals(wanted, ignoreCase = true) }
            ?: throw McpToolException("'$wanted' no es un usuario con acceso al CRM. Usuarios: ${users.joinToString { it.name }}.")

    // ---- Previews: what each call would send out or change, in plain words (read only, no request of any kind) ----

    private fun shown(value: String?) = value?.takeIf { it.isNotBlank() } ?: "(vacio)"

    private fun change(label: String, before: String?, after: String?) = McpPreviewRow(label, "${shown(before)} -> ${shown(after)}")

    private fun yesNo(value: Boolean) = if (value) "Si" else "No"

    private fun hostOf(url: String?): String = url?.takeIf { it.isNotBlank() }?.let { runCatching { java.net.URI(it).host }.getOrNull() ?: it } ?: "(sin direccion)"

    private fun updateWordPressPreview(call: McpToolCall): List<McpPreviewRow> {
        if (!call.has("enabled") && !call.has("siteUrl")) throw McpToolException("Envia al menos un campo a cambiar.")
        val current = WordPressSettingsStore.load(CrmHost, call.tenant)
        val rows = mutableListOf<McpPreviewRow>()
        if (call.has("enabled")) rows += change("WordPress activo", yesNo(current.enabled), yesNo(call.boolean("enabled")))
        val site = if (call.has("siteUrl")) call.string("siteUrl", 500) else current.siteUrl
        if (call.has("siteUrl")) rows += change("Direccion del sitio", current.siteUrl, site)
        rows += McpPreviewRow(
            "Que se envia y a donde",
            "El CRM envia a ${hostOf(site)} solicitudes firmadas con el secreto guardado (busqueda de propiedades, agentes, cierre de ventas) y acepta sus avisos. " +
                "Una direccion que no sea el sitio de la empresa le entrega esas solicitudes a un tercero.",
        )
        return rows
    }

    private fun wordPressTestPreview(call: McpToolCall): List<McpPreviewRow> = listOf(
        McpPreviewRow("Sitio", hostOf(WordPressSettingsStore.load(CrmHost, call.tenant).siteUrl)),
        McpPreviewRow("Que se envia y a donde", "Una solicitud de prueba firmada con el secreto guardado a ese sitio. No envia datos de leads."),
    )

    private fun wordPressSyncPreview(call: McpToolCall): List<McpPreviewRow> = listOf(
        McpPreviewRow("Sitio", hostOf(WordPressSettingsStore.load(CrmHost, call.tenant).siteUrl)),
        McpPreviewRow("Que se envia y a donde", "Pide al sitio la lista de sus agentes (solicitud firmada con el secreto guardado) y vincula los nuevos al usuario del CRM con el mismo correo de avisos. No envia datos de leads."),
    )

    private fun closeSalePreview(call: McpToolCall): List<McpPreviewRow> {
        val lead = visibleLead(call)
        val item = item(call, lead)
        val site = hostOf(WordPressSettingsStore.load(CrmHost, call.tenant).siteUrl)
        return listOf(
            McpPreviewRow("Lead que gana", lead.name),
            McpPreviewRow("Propiedad que se marca vendida", item.title),
            McpPreviewRow("Precio de venta", call.decimal("price")?.toPlainString() ?: "(sin precio)"),
            McpPreviewRow("Fecha de venta", call.date("date")?.toString() ?: "hoy"),
            McpPreviewRow("Que se envia y a donde", "El sitio $site recibe una solicitud firmada que marca la propiedad como vendida (se ve en la pagina publica)."),
        )
    }

    // ---- Settings ----

    private fun updateWordPress(call: McpToolCall): JsonElement {
        if (!call.has("enabled") && !call.has("siteUrl")) throw McpToolException("Envia al menos un campo a cambiar.")
        val current = WordPressSettingsStore.load(CrmHost, call.tenant)
        val values = mapOf(
            "enabled" to (if (call.has("enabled")) call.boolean("enabled") else current.enabled).toString(),
            "siteUrl" to if (call.has("siteUrl")) call.string("siteUrl", 500) else current.siteUrl.orEmpty(),
        )
        checked { WordPressSettingsStore.saveForm(CrmHost, call.tenant, values, call.activityActor) }
        return result("WordPress guardado.")
    }

    private fun wordPressTest(call: McpToolCall): JsonElement = try {
        result("Conexion correcta: ${CrmWordPress.ping(call.tenant)}.")
    } catch (failure: CrmWordPressException) {
        WordPressSettingsStore.recordError(call.tenant, failure.message.orEmpty())
        throw McpToolException(failure.message.orEmpty())
    }

    private fun wordPressSyncAgents(call: McpToolCall): JsonElement {
        val users = CrmHost.users(call.tenant)
        val emails = CrmHost.userNotifyEmails(call.tenant)
        val count = checked { CrmWordPress.syncAgents(call.tenant, users, emails, call.activityActor) }
        return result("$count agente(s) del sitio sincronizados.")
    }

    private fun wordPressMapAgent(call: McpToolCall): JsonElement {
        val users = CrmHost.users(call.tenant)
        val wpUserId = call.int("wpUserId", 0, 0..Int.MAX_VALUE).toLong()
        val agent = WordPressSettingsStore.agents(call.tenant).firstOrNull { it.wpUserId == wpUserId }
            ?: throw McpToolException("No existe ese agente del sitio; usa wordpress_sync_agents y get_integrations.")
        val wanted = call.string("user", 200)
        val target = wanted.takeIf { it.isNotEmpty() }?.let { user(users, it) }
        WordPressSettingsStore.mapAgent(call.tenant, agent.wpUserId, target?.id, call.activityActor)
        return result(target?.let { "${agent.name} vinculado a ${it.name}." } ?: "${agent.name} sin usuario vinculado.")
    }

    // ---- Properties of the site and their sale ----

    private fun item(call: McpToolCall, lead: CrmLead) =
        CrmHost.findItem(call.tenant, lead.id, call.requiredUuid("item")) ?: throw McpToolException("Ese elemento no existe en el lead; revisa get_lead_items.")

    private fun searchProperties(call: McpToolCall): JsonElement {
        val found = checked {
            CrmWordPress.search(
                call.tenant, call.string("query", 100), emptyMap(),
                call.decimal("minPrice")?.toPlainString().orEmpty(), call.decimal("maxPrice")?.toPlainString().orEmpty(), call.int("page", 1, 1..100),
            )
        }
        return buildJsonObject {
            put("total", found.total)
            putJsonArray("properties") {
                found.items.forEach { listing ->
                    add(buildJsonObject {
                        put("id", listing.id)
                        put("title", listing.title)
                        put("price", listing.priceText.ifEmpty { listing.price })
                        put("summary", listing.summary)
                        put("url", listing.url)
                        if (listing.agentName.isNotEmpty()) put("agent", listing.agentName)
                    })
                }
            }
        }
    }

    private fun linkProperty(call: McpToolCall): JsonElement {
        val lead = visibleLead(call)
        val actor = CrmHost.actorFor(call)
        val listingId = call.int("listing", 0, 0..Int.MAX_VALUE).toLong().takeIf { it > 0 } ?: throw McpToolException("Propiedad invalida.")
        val listing = checked { CrmWordPress.listing(call.tenant, listingId) }
        CrmWordPress.linkListing(call.tenant, lead.id, listing, "Propiedad vinculada por ${actor.name}: ${listing.title}.", actor)
        return result("${listing.title} vinculada a ${lead.name}.")
    }

    private fun closeSale(call: McpToolCall): JsonElement {
        val lead = visibleLead(call)
        val item = item(call, lead)
        val values = mapOf("price" to call.decimal("price")?.toPlainString().orEmpty(), "date" to call.date("date")?.toString().orEmpty())
        return result(checked { CrmHost.closeItemSale(call, lead, item, values, CrmHost.actorFor(call)) })
    }
}
