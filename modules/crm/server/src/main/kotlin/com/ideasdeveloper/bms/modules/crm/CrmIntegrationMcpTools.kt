package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.modules.crm.providers.CrmProviderGuard
import com.ideasdeveloper.bms.modules.crm.providers.CrmLegacyIds
import com.ideasdeveloper.bms.server.modules.McpSchema
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.McpToolCall
import com.ideasdeveloper.bms.server.modules.McpToolException
import kotlinx.serialization.json.*
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.api.*
import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.api.CrmItem
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.leads.CrmReservations
/**
 * Agent tools of the CRM about the integrations and the lead items: get_integrations (each extension adds its own block) and the shared
 * ones of the lead items (list, add, change and remove). Every integration (an extension) brings its own tools.
 *
 * Credentials never pass through an agent: API keys, tokens and secrets are typed (or generated) only in the app.
 */
object CrmIntegrationMcpTools {
    private val leadId = "lead" to McpSchema.uuid("Id del lead.")
    private val itemId = "item" to McpSchema.uuid("Id del elemento del lead (get_lead_items).")

    val tools = listOf(
        // ---- Integration settings (crm.settings) ----
        McpTool(
            name = "get_integrations",
            title = "Integraciones del CRM",
            description = "Estado de las integraciones instaladas sin credenciales: " +
                "solo si estan configuradas, mas sus ultimos errores. Cada integracion es una extension de la empresa: " +
                "las demas herramientas de integraciones responden que la extension no esta activa si no esta instalada y activa en Empresa > Extensiones.",
            permission = CrmScreens.Settings,
            readOnly = true,
        ) { call -> integrations(call) },
        // ---- Lead items (crm.leads.manage, like the property and room screens) ----
        McpTool(
            name = "get_lead_items",
            title = "Propiedades, habitaciones y reservas de un lead",
            description = "Lista los elementos de interes de un lead visible (propiedades, habitaciones, otros) y sus reservas.",
            permission = CrmScreens.View,
            readOnly = true,
            inputSchema = McpSchema.obj(mapOf(leadId), required = listOf("lead")),
        ) { call -> leadItems(call) },
        McpTool(
            name = "add_lead_item",
            title = "Agregar interes manual",
            description = "Agrega a un lead visible un elemento de interes escrito a mano (algo que no viene de una integracion).",
            permission = CrmScreens.Manage,
            inputSchema = McpSchema.obj(
                mapOf(leadId, "title" to McpSchema.string("Nombre, hasta 300 caracteres."), "subtitle" to McpSchema.string("Detalle opcional.")),
                required = listOf("lead", "title"),
            ),
        ) { call -> addItem(call) },
        McpTool(
            name = "set_lead_item_status",
            title = "Cambiar estado de un interes",
            description = "Marca un elemento de un lead como interesado, ofrecido, elegido o descartado.",
            permission = CrmScreens.Manage,
            inputSchema = McpSchema.obj(
                mapOf(leadId, itemId, "status" to McpSchema.string("Estado.", listOf("interested", "offered", "chosen", "discarded"))),
                required = listOf("lead", "item", "status"),
            ),
        ) { call -> setItemStatus(call) },
        McpTool(
            name = "remove_lead_item",
            title = "Quitar interes de un lead",
            description = "Quita un elemento de los intereses de un lead visible.",
            permission = CrmScreens.Manage,
            inputSchema = McpSchema.obj(mapOf(leadId, itemId), required = listOf("lead", "item")),
        ) { call -> removeItem(call) },
    )

    /** Las herramientas de esta zona: las del CRM y las que aportan las extensiones con un nombre de siempre, en el orden de siempre. */
    fun withProviders(): List<McpTool> = CrmLegacyIds.sorted(tools + CrmScreenProviders.integrationMcpTools, CrmLegacyIds.integrationToolOrder) { it.name }

    private fun context(call: McpToolCall) = CrmScreens.Context.load(call.tenant, call.permissions, call.access.serverMail)

    private fun actor(call: McpToolCall): CrmActor {
        val actor = CrmRepository.actor(call.tenant, call.permissions, call.access.userIdentity(call.tenant, call.permissions))
        return actor.copy(name = "${actor.name} (agente ${call.agentName})", activity = call.activityActor)
    }

    private fun visibleLead(call: McpToolCall, context: CrmScreens.Context): CrmLead =
        CrmRepository.lead(call.tenant, call.requiredUuid("lead"))?.takeIf { context.scope.canSee(it.interestId, it.ownerUserIds) }
            ?: throw McpToolException("Lead no encontrado o no visible para el usuario.")

    private fun item(call: McpToolCall, lead: CrmLead): CrmItem =
        CrmItems.find(call.tenant, lead.id, call.requiredUuid("item")) ?: throw McpToolException("Ese elemento no existe en el lead; revisa get_lead_items.")

    private fun result(message: String) = buildJsonObject { put("result", message) }

    private fun text(value: String?) = value?.let(::JsonPrimitive) ?: JsonNull


    // ---- Settings ----

    // Each provider adds its own block (the keys it always had) in the fixed order of CrmLegacyIds.describeOrder.
    private fun integrations(call: McpToolCall): JsonElement {
        val tenant = call.tenant
        val blocks = CrmLegacyIds.sorted(CrmModuleExtensions.integrationProviders(), CrmLegacyIds.describeOrder) { it.extensionId }
        return buildJsonObject {
            blocks.forEach { provider ->
                // A provider that fails leaves its block out; a half-written block is never added.
                val block = CrmProviderGuard.call(provider.extensionId, "describe", JsonObject(emptyMap())) { buildJsonObject { provider.describeIntegration(tenant, this) } }
                block.forEach { (key, value) -> put(key, value) }
            }
        }
    }

    // ---- Lead items ----

    private fun leadItems(call: McpToolCall): JsonElement {
        val context = context(call)
        val lead = visibleLead(call, context)
        return buildJsonObject {
            put("lead", lead.id.toString())
            putJsonArray("items") {
                CrmItems.list(call.tenant, lead.id).forEach { item ->
                    add(buildJsonObject {
                        put("id", item.id.toString())
                        put("source", item.source)
                        put("title", item.title)
                        if (item.subtitle.isNotEmpty()) put("subtitle", item.subtitle)
                        if (item.url.isNotEmpty()) put("url", item.url)
                        put("price", text(item.price?.toPlainString()))
                        put("status", item.status)
                        put("statusLabel", CrmItems.statusLabels[item.status] ?: item.status)
                        item.startsOn?.let { put("startsOn", it.toString()) }
                        item.endsOn?.let { put("endsOn", it.toString()) }
                        listOf("adults", "children", "max", "reservation").forEach { key -> item.data[key]?.takeIf { it.isNotEmpty() }?.let { put(key, it) } }
                    })
                }
            }
            putJsonArray("reservations") {
                CrmHost.reservationsForLead(call.tenant, lead.id).forEach { reservation ->
                    add(buildJsonObject {
                        put("reservationId", reservation.reservationId)
                        put("status", CrmReservations.statusLabels[reservation.status] ?: reservation.status)
                        put("start", reservation.startDate.toString())
                        put("end", reservation.endDate.toString())
                        put("rooms", reservation.rooms)
                        put("total", text(reservation.total?.toPlainString()))
                        put("welcomeSent", reservation.welcomeSent)
                    })
                }
            }
        }
    }

    private fun addItem(call: McpToolCall): JsonElement {
        val context = context(call)
        val lead = visibleLead(call, context)
        val title = call.string("title", 301)
        if (title.isEmpty() || title.length > 300) throw McpToolException("Escribe el nombre del interes (hasta 300 caracteres).")
        CrmAudit.atomically(call.tenant) {
            CrmItems.link(call.tenant, lead.id, "manual", UUID.randomUUID().toString(), title, call.string("subtitle", 500))
            CrmRepository.addActivity(call.tenant, lead.id, "item", "Interes agregado: $title.", actor(call))
        }
        return result("$title agregado.")
    }

    private fun setItemStatus(call: McpToolCall): JsonElement {
        val context = context(call)
        val lead = visibleLead(call, context)
        val item = item(call, lead)
        val status = call.requiredString("status", 20).takeIf { it in setOf("offered", "chosen", "discarded", "interested") }
            ?: throw McpToolException("Estado invalido: interested, offered, chosen o discarded.")
        CrmAudit.atomically(call.tenant) {
            CrmItems.setStatus(call.tenant, item, status)
            CrmRepository.addActivity(call.tenant, lead.id, "item", "${item.title}: ${CrmItems.statusLabels[status]}.", actor(call))
        }
        return result("${item.title}: ${CrmItems.statusLabels[status]}.")
    }

    private fun removeItem(call: McpToolCall): JsonElement {
        val context = context(call)
        val lead = visibleLead(call, context)
        val item = item(call, lead)
        CrmAudit.atomically(call.tenant) {
            CrmItems.remove(call.tenant, item)
            CrmRepository.addActivity(call.tenant, lead.id, "item", "Quitado: ${item.title}.", actor(call))
        }
        return result("${item.title} quitado.")
    }

}
