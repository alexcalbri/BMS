package com.ideasdeveloper.bms.extensions.meta

import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.api.CrmPermissionIds
import com.ideasdeveloper.bms.server.modules.McpPreviewRow
import com.ideasdeveloper.bms.server.modules.McpSchema
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.McpToolCall
import com.ideasdeveloper.bms.server.modules.McpToolException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Herramientas MCP de Meta (crm.settings). Conservan los nombres y textos que tenian dentro del CRM (CRM_EXTENSION_API.md 2.4).
 * Las credenciales (App Secret, tokens) solo se escriben en la app: las herramientas usan las guardadas, en el servidor.
 */
object MetaMcpTools {
    private const val Confirm = " Confirma con el usuario antes."
    private const val NoCredentials = " Las credenciales (API keys, tokens, secretos) se configuran solo en la app."
    private const val ServerAppNotice = "La empresa usa la app de Meta del servidor: se conecta desde Configuracion > Integraciones con Conectar con Meta."

    val tools = listOf(
        McpTool(
            name = "update_meta",
            title = "Cambiar integracion Meta",
            description = "Activa o desactiva Meta y cambia la pagina, si Messenger e Instagram comparten el token de Meta Business, la cuenta de WhatsApp Business, el numero y si se guardan los mensajes enviados desde la app de WhatsApp. " +
                "Solo cambia lo enviado. Al guardar con Meta activo conecta la pagina e Instagram y suscribe la cuenta de WhatsApp.$NoCredentials$Confirm",
            permission = CrmPermissionIds.Settings,
            // Sends something out of the company or changes where it goes (the assistant's confirmation card says so).
            outbound = true,
            preview = { call -> updateMetaPreview(call) },
            inputSchema = McpSchema.obj(
                mapOf(
                    "enabled" to McpSchema.boolean("Activar Meta."),
                    "sharedPageAccess" to McpSchema.boolean("Messenger e Instagram usan el token de la pagina obtenido del token de Meta Business; false: cada uno usa su propio token, que se escribe en la app."),
                    "pageId" to McpSchema.string("ID numerico de la pagina de Facebook; vacio la quita."),
                    "wabaId" to McpSchema.string("WhatsApp Business Account ID numerico; vacio lo quita."),
                    "phoneNumberId" to McpSchema.string("Phone Number ID numerico de WhatsApp; vacio lo quita."),
                    "recordEchoes" to McpSchema.boolean("Guardar en el CRM los mensajes enviados desde la app de WhatsApp Business."),
                ),
            ),
        ) { call -> gated(call) { updateMeta(call) } },
        McpTool(
            name = "meta_connect_page",
            title = "Conectar pagina de Meta",
            description = "Conecta la pagina de Facebook configurada y su cuenta de Instagram con el token guardado y suscribe Instagram a los mensajes " +
                "(con tokens propios, lee la cuenta de Instagram de la pagina del token de Instagram), para recibir y enviar mensajes.",
            permission = CrmPermissionIds.Settings,
            // Sends something out of the company or changes where it goes (the assistant's confirmation card says so).
            outbound = true,
            preview = { call -> metaPagePreview(call) },
        ) { call -> gated(call) { metaConnectPage(call) } },
        McpTool(
            name = "meta_fill_names",
            title = "Completar nombres desde Meta",
            description = "Pide a Meta el nombre de los contactos de Messenger e Instagram que llegaron sin nombre (hasta 100 por canal) y lo guarda. " +
                "Nunca cambia un nombre existente.",
            permission = CrmPermissionIds.Settings,
            preview = { call -> metaNamesPreview(call) },
            // Sends something out of the company (the assistant's confirmation card says so).
            outbound = true,
        ) { call -> gated(call) { metaFillNames(call) } },
        McpTool(
            name = "meta_connect_whatsapp",
            title = "Conectar WhatsApp",
            description = "Suscribe la app a la cuenta de WhatsApp Business y lista sus numeros. Con un solo numero y ninguno elegido, lo elige.",
            permission = CrmPermissionIds.Settings,
            // Sends something out of the company or changes where it goes (the assistant's confirmation card says so).
            outbound = true,
            preview = { call -> metaWhatsAppPreview(call) },
        ) { call -> gated(call) { metaConnectWhatsApp(call) } },
    )

    private fun result(message: String) = buildJsonObject { put("result", message) }

    private fun text(value: String?) = value?.let(::JsonPrimitive) ?: JsonNull

    // Every error of the integration becomes a message the agent can act on.
    private fun <T> checked(block: () -> T): T = try {
        CrmHost.checked(block)
    } catch (failure: CrmMetaException) {
        throw McpToolException(failure.message.orEmpty())
    }

    // The tool fails with a clear message when the extension is not active in the company.
    private inline fun gated(call: McpToolCall, block: () -> JsonElement): JsonElement {
        CrmHost.extensionInactiveReason(call.tenant, MetaExtensionId)?.let { throw McpToolException(it) }
        return block()
    }

    // ---- Previews: what each call would send out or change, in plain words (read only, no request of any kind) ----

    private fun shown(value: String?) = value?.takeIf { it.isNotBlank() } ?: "(vacio)"

    private fun change(label: String, before: String?, after: String?) = McpPreviewRow(label, "${shown(before)} -> ${shown(after)}")

    private fun yesNo(value: Boolean) = if (value) "Si" else "No"

    private fun updateMetaPreview(call: McpToolCall): List<McpPreviewRow> {
        val keys = listOf("enabled", "pageId", "wabaId", "phoneNumberId", "recordEchoes", "sharedPageAccess")
        if (keys.none(call::has)) throw McpToolException("Envia al menos un campo a cambiar.")
        val current = CrmMeta.loadIfInstalled(call.tenant)
        if (current.serverMode) throw McpToolException(ServerAppNotice)
        val rows = mutableListOf<McpPreviewRow>()
        if (call.has("enabled")) rows += change("Meta activo", yesNo(current.enabled), yesNo(call.boolean("enabled")))
        if (call.has("pageId")) rows += change("Pagina de Facebook (id)", current.pageId, call.string("pageId", 64))
        if (call.has("wabaId")) rows += change("Cuenta de WhatsApp Business (id)", current.wabaId, call.string("wabaId", 64))
        if (call.has("phoneNumberId")) rows += change("Numero de WhatsApp (id)", current.phoneNumberId, call.string("phoneNumberId", 64))
        if (call.has("sharedPageAccess")) rows += change("Messenger e Instagram comparten el token", yesNo(current.sharedTokens), yesNo(call.boolean("sharedPageAccess")))
        if (call.has("recordEchoes")) rows += change("Guardar mensajes enviados desde la app de WhatsApp", yesNo(current.recordEchoes), yesNo(call.boolean("recordEchoes")))
        rows += McpPreviewRow(
            "Que se envia y a donde",
            "Al guardar con Meta activo, el servidor envia solicitudes a Meta (graph.facebook.com) con el token guardado para conectar la pagina, su Instagram y la cuenta de WhatsApp. " +
                "Desde entonces los mensajes a los leads salen por esa pagina y ese numero.",
        )
        return rows
    }

    private fun metaPagePreview(call: McpToolCall): List<McpPreviewRow> {
        val meta = CrmMeta.loadIfInstalled(call.tenant)
        if (meta.serverMode) throw McpToolException(ServerAppNotice)
        return listOf(
            McpPreviewRow("Pagina de Facebook", "${shown(meta.pageName)} (id ${shown(meta.pageId)})"),
            McpPreviewRow("Que se envia y a donde", "Solicitudes a Meta (graph.facebook.com) con el token guardado: conecta la pagina y su Instagram y suscribe Instagram a los mensajes. No envia datos de leads."),
        )
    }

    private fun metaNamesPreview(call: McpToolCall): List<McpPreviewRow> {
        val meta = CrmMeta.loadIfInstalled(call.tenant)
        if (!meta.ready("messenger") && !meta.ready("instagram")) throw McpToolException("Conecta Messenger o Instagram antes de completar los nombres.")
        return listOf(
            McpPreviewRow("Canales", listOfNotNull("Messenger".takeIf { meta.ready("messenger") }, "Instagram".takeIf { meta.ready("instagram") }).joinToString()),
            McpPreviewRow("Que se envia y a donde", "Pide a Meta (graph.facebook.com) con el token guardado el nombre de hasta 100 contactos por canal que llegaron sin nombre, enviando el id de cada contacto. Solo completa nombres vacios."),
        )
    }

    private fun metaWhatsAppPreview(call: McpToolCall): List<McpPreviewRow> {
        val meta = CrmMeta.loadIfInstalled(call.tenant)
        if (meta.wabaId == null) throw McpToolException("Guarda primero el WhatsApp Business Account ID con update_meta (wabaId).")
        return listOf(
            McpPreviewRow("Cuenta de WhatsApp Business (id)", meta.wabaId.orEmpty()),
            McpPreviewRow("Numero elegido (id)", shown(meta.phoneNumberId)),
            McpPreviewRow("Que se envia y a donde", "Solicitudes a Meta (graph.facebook.com) con el token guardado: suscribe esta aplicacion a la cuenta de WhatsApp y lista sus numeros. No envia datos de leads."),
        )
    }

    // ---- Settings ----

    private fun updateMeta(call: McpToolCall): JsonElement {
        val keys = listOf("enabled", "pageId", "wabaId", "phoneNumberId", "recordEchoes", "sharedPageAccess")
        if (keys.none(call::has)) throw McpToolException("Envia al menos un campo a cambiar.")
        val tenant = call.tenant
        val current = CrmMeta.loadIfInstalled(tenant)
        if (current.serverMode) throw McpToolException(ServerAppNotice)
        // CrmMeta.merge reads the whole form: blank secrets keep the stored ones, the verify token is sent back as stored.
        val values = mutableMapOf(
            "enabled" to current.enabled.toString(),
            "verifyToken" to current.verifyToken.orEmpty(),
            "pageId" to current.pageId.orEmpty(),
            "wabaId" to current.wabaId.orEmpty(),
            "phoneNumberId" to current.phoneNumberId.orEmpty(),
            "recordEchoes" to current.recordEchoes.toString(),
        )
        if (call.has("enabled")) values["enabled"] = call.boolean("enabled").toString()
        if (call.has("recordEchoes")) values["recordEchoes"] = call.boolean("recordEchoes").toString()
        if (call.has("sharedPageAccess")) values["sharedTokens"] = call.boolean("sharedPageAccess").toString()
        listOf("pageId", "wabaId", "phoneNumberId").forEach { key -> if (call.has(key)) values[key] = call.string(key, 64) }
        val merged = checked { CrmMeta.merge(current, values) }
        CrmMeta.save(tenant, merged, call.activityActor)
        // Same as the screen: saving connects the page, Instagram and the WhatsApp account.
        if (!merged.enabled || merged.systemToken == null) return result("Meta guardado.")
        return result("Meta guardado. ${CrmMeta.setup(tenant, merged, call.activityActor).notice}".trim())
    }

    private fun metaConnectPage(call: McpToolCall): JsonElement {
        if (CrmMeta.loadIfInstalled(call.tenant).serverMode) throw McpToolException(ServerAppNotice)
        val setup = CrmMeta.setup(call.tenant, CrmMeta.loadIfInstalled(call.tenant), call.activityActor, whatsApp = false)
        if (setup.done.isEmpty()) throw McpToolException(setup.notice.ifEmpty { "No hay nada que conectar: revisa el token y la cuenta de Instagram." })
        return result(setup.notice)
    }

    private fun metaFillNames(call: McpToolCall): JsonElement {
        val settings = CrmMeta.loadIfInstalled(call.tenant)
        if (!settings.ready("messenger") && !settings.ready("instagram")) throw McpToolException("Conecta Messenger o Instagram antes de completar los nombres.")
        val names = CrmMeta.fillNames(call.tenant, settings, call.activityActor)
        return buildJsonObject {
            put("result", "$names.")
            put("reviewed", names.reviewed)
            put("filled", names.filled)
            put("missing", names.missing)
        }
    }

    private fun metaConnectWhatsApp(call: McpToolCall): JsonElement {
        val settings = CrmMeta.loadIfInstalled(call.tenant)
        if (settings.wabaId == null) throw McpToolException("Guarda primero el WhatsApp Business Account ID con update_meta (wabaId).")
        val setup = CrmMeta.setup(call.tenant, settings, call.activityActor, page = false)
        if (setup.problems.isNotEmpty()) throw McpToolException(setup.notice)
        val numbers = setup.numbers
        val chosen = setup.settings.phoneNumberId
        return buildJsonObject {
            put("result", if (chosen != null) "WhatsApp conectado." else "App suscrita a la cuenta. Elige el numero con update_meta (phoneNumberId).")
            put("phoneNumberId", text(chosen))
            putJsonArray("numbers") {
                numbers.forEach { number ->
                    add(buildJsonObject {
                        put("id", number.id)
                        put("number", number.number)
                        put("name", number.name)
                        put("status", number.status)
                        put("platform", number.platform)
                    })
                }
            }
        }
    }
}
