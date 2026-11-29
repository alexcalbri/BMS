package com.ideasdeveloper.bms.extensions.encuentra24

import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.api.CrmPermissionIds
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.modules.McpPreviewRow
import com.ideasdeveloper.bms.server.modules.McpSchema
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.McpToolCall
import com.ideasdeveloper.bms.server.modules.McpToolException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Herramientas MCP de Encuentra24 (crm.settings). Conservan los nombres y textos que tenian dentro del CRM (CRM_EXTENSION_API.md 2.4).
 * La API key solo se escribe en la app: las herramientas usan la guardada, en el servidor, y nunca la reciben ni la devuelven.
 */
object Encuentra24McpTools {
    private const val Confirm = " Confirma con el usuario antes."
    private const val NoCredentials = " Las credenciales (API keys, tokens, secretos) se configuran solo en la app."

    val tools = listOf(
        McpTool(
            name = "update_encuentra24",
            title = "Cambiar integracion Encuentra24",
            description = "Activa o desactiva la importacion de contactos de Encuentra24 y cambia el slug de la empresa. Solo cambia lo enviado.$NoCredentials$Confirm",
            permission = CrmPermissionIds.Settings,
            inputSchema = McpSchema.obj(
                mapOf(
                    "enabled" to McpSchema.boolean("Activar Encuentra24."),
                    "slug" to McpSchema.string("Slug de la empresa (como en su URL de Encuentra24)."),
                ),
            ),
        ) { call -> gated(call) { updateEncuentra24(call) } },
        McpTool(
            name = "encuentra24_sync",
            title = "Importar contactos de Encuentra24",
            description = "Importa ahora los contactos de los anuncios de Encuentra24 como leads, desde una fecha o desde la ultima importacion.",
            permission = CrmPermissionIds.Settings,
            // Sends something out of the company or changes where it goes (the assistant's confirmation card says so).
            outbound = true,
            preview = { call -> encuentra24SyncPreview(call) },
            inputSchema = McpSchema.obj(mapOf("fromDate" to McpSchema.date("Importar desde este dia (opcional)."))),
        ) { call -> gated(call) { encuentra24Sync(call) } },
    )

    private fun result(message: String) = buildJsonObject { put("result", message) }

    private fun shown(value: String?) = value?.takeIf { it.isNotBlank() } ?: "(vacio)"

    // Every error of the integration becomes a message the agent can act on.
    private fun <T> checked(block: () -> T): T = try {
        CrmHost.checked(block)
    } catch (failure: CrmEncuentra24Exception) {
        throw McpToolException(failure.message.orEmpty())
    }

    // The tool fails with a clear message when the extension is not active in the company.
    private inline fun gated(call: McpToolCall, block: () -> JsonElement): JsonElement {
        CrmHost.extensionInactiveReason(call.tenant, Encuentra24ExtensionId)?.let { throw McpToolException(it) }
        return block()
    }

    private fun updateEncuentra24(call: McpToolCall): JsonElement {
        if (!call.has("enabled") && !call.has("slug")) throw McpToolException("Envia al menos un campo a cambiar.")
        val current = Encuentra24SettingsStore.load(CrmHost, call.tenant)
        // Without "apiKey" the stored key is kept.
        val values = mapOf(
            "enabled" to (if (call.has("enabled")) call.boolean("enabled") else current.enabled).toString(),
            "slug" to if (call.has("slug")) call.string("slug", 100) else current.slug.orEmpty(),
        )
        checked { Encuentra24SettingsStore.saveForm(CrmHost, call.tenant, values, call.activityActor) }
        return result("Encuentra24 guardado.")
    }

    private fun encuentra24Sync(call: McpToolCall): JsonElement {
        val from = call.date("fromDate")
        val outcome = checked { CrmEncuentra24.syncAndNotify(call.tenant, from, ActivityActor.import(call.activityActor)) }
        return result("Encuentra24: $outcome.")
    }

    private fun encuentra24SyncPreview(call: McpToolCall): List<McpPreviewRow> {
        val settings = Encuentra24SettingsStore.load(CrmHost, call.tenant)
        return listOf(
            McpPreviewRow("Empresa en Encuentra24 (slug)", shown(settings.slug)),
            McpPreviewRow("Desde", call.date("fromDate")?.toString() ?: settings.lastSync?.toString() ?: "la ultima importacion"),
            McpPreviewRow("Que se envia y a donde", "Solicitudes a Encuentra24 con la API key guardada y el slug de arriba; los contactos que devuelve se crean como leads (y avisan a los usuarios del CRM)."),
        )
    }
}
