package com.ideasdeveloper.bms.server.assistant

import com.ideasdeveloper.bms.AssistantIds
import com.ideasdeveloper.bms.AssistantServerCompaniesResponse
import com.ideasdeveloper.bms.AssistantServerCompany
import com.ideasdeveloper.bms.server.admins.ServerToolGate
import com.ideasdeveloper.bms.server.admins.isServerWorkspace
import com.ideasdeveloper.bms.server.modules.McpPreviewRow
import com.ideasdeveloper.bms.server.modules.McpSchema
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.McpToolException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.sql.SQLException

/**
 * The assistant's server settings as server tools (Core 0.28.1), through the same [AssistantServerAdmin] the routes use and
 * with their policy (server.assistant.manage; the server settings need every company in scope: ServerToolPolicies). Never
 * the key nor its hint (only whether one is set); the key and the disclosure to turn the server's assistant on are only
 * from the app. Every change is flagged destructive: turning it off or raising a limit costs money or stops people.
 */
class AssistantSettingsMcpTools(private val gate: ServerToolGate, private val admin: () -> AssistantServerAdmin?) {
    companion object {
        private const val Permission = "server_owner"
        private val json = Json { encodeDefaults = true }
        // Each company is one connection of its own (switch and usage), one at a time: the model's list stops here (Core 0.28.2).
        const val MaxCompanies = 100

        const val Instructions =
            "Asistente de IA del servidor: servidor_get_assistant_settings, servidor_list_assistant_companies y los cambios de limites, " +
                "modelo y permiso por empresa. La clave de API y el aviso para encenderlo por primera vez solo se hacen desde la app."

        /** The settings as the tools answer: whether a key is set, never the key nor any part of it. */
        fun settingsJson(settings: AssistantServerSettings, secretsAvailable: Boolean, share: Long?): JsonObject = buildJsonObject {
            put("enabled", settings.enabled)
            put("keySet", settings.keySet)
            put("model", settings.model)
            put("effort", settings.effort)
            // Core 0.28.2: the monthly total of the server key (0 = no cap) and the equal share of each company without its own cap.
            put("monthlyTotalTokens", settings.monthlyTotalTokens)
            put("monthlyShareTokens", share)
            put("limitOwnKeyCompanies", settings.limitOwnKeyCompanies)
            put("retentionDays", settings.retentionDays)
            put("keyStorageAvailable", secretsAvailable)
        }
    }

    private fun service(): AssistantServerAdmin = admin() ?: throw McpToolException("El asistente no esta disponible en este servidor.")

    private fun <T> refusals(block: () -> T): T = try {
        block()
    } catch (failure: AssistantSettingsException) {
        throw McpToolException(failure.message.orEmpty())
    } catch (_: SQLException) {
        throw McpToolException("No se pudo abrir el asistente de la empresa.")
    }

    private fun row(label: String, value: String) = McpPreviewRow(label, value)

    private fun tokens(value: Long?) = when (value) {
        null -> "Sin cambio"
        0L -> "Sin limite"
        else -> "%,d tokens".format(value)
    }

    private fun current(): JsonElement = service().let { settingsJson(it.config.read(), it.config.secretsAvailable, it.config.monthlyLimits().share) }

    val tools: List<McpTool> = listOf(
        McpTool(
            name = "get_assistant_settings", title = "Ver ajustes del asistente",
            description = "Si el asistente del servidor esta encendido, si hay clave (nunca la clave), modelo, esfuerzo, limite mensual por defecto y retencion.",
            permission = Permission, readOnly = true,
        ) { call ->
            gate.actor(call, "get_assistant_settings")
            current()
        },
        McpTool(
            name = "list_assistant_companies", title = "Ver el asistente por empresa",
            description = "Por empresa de tu alcance (las primeras $MaxCompanies por nombre): si el servidor le permite el asistente, su interruptor, su limite y lo usado este mes.",
            permission = Permission, readOnly = true,
        ) { call ->
            val actor = gate.actor(call, "list_assistant_companies")
            val assistant = service()
            val settings = assistant.config.read()
            val allowances = assistant.config.allowances()
            val limits = assistant.config.monthlyLimits()
            json.encodeToJsonElement(
                AssistantServerCompaniesResponse.serializer(),
                AssistantServerCompaniesResponse(assistant.companies(actor).take(MaxCompanies).map { (code, name) -> assistant.company(code, name, settings, allowances[code] ?: AssistantAllowance(), limits) }),
            )
        },
        McpTool(
            name = "set_assistant_settings", title = "Cambiar ajustes del asistente",
            description = "Enciende o apaga el asistente del servidor y cambia modelo, esfuerzo, tope mensual TOTAL de la clave del servidor (0 sin tope; se reparte por igual entre las empresas sin tope propio y el modo Servidor), si se limita a las " +
                "empresas con clave propia y los dias que se guardan las conversaciones. Solo cambia lo enviado. Encenderlo la primera vez se hace desde la app.",
            permission = Permission, destructive = true,
            inputSchema = McpSchema.obj(
                mapOf(
                    "enabled" to McpSchema.boolean("true para encender, false para apagar."),
                    "model" to McpSchema.string("Modelo."),
                    "effort" to McpSchema.string("Esfuerzo.", enum = AssistantIds.Efforts.toList()),
                    "monthly_total_tokens" to McpSchema.integer("Tope mensual total de tokens de la clave del servidor (0 sin tope); se reparte por igual.", 0),
                    "limit_own_key_companies" to McpSchema.boolean("true: el limite cuenta tambien con la clave propia de una empresa."),
                    "retention_days" to McpSchema.integer("Dias que se guardan las conversaciones.", 1),
                ),
            ),
            preview = { call ->
                gate.actor(call, "set_assistant_settings")
                val now = service().config.read()
                listOfNotNull(
                    call.has("enabled").takeIf { it }?.let { row("Asistente del servidor", if (call.boolean("enabled")) "Se enciende" else "Se apaga para todos") },
                    call.string("model", 100).takeIf { it.isNotEmpty() }?.let { row("Modelo", "${now.model} -> $it") },
                    call.string("effort", 20).takeIf { it.isNotEmpty() }?.let { row("Esfuerzo", "${now.effort} -> $it") },
                    ServerToolGate.long(call, "monthly_total_tokens", 0..Long.MAX_VALUE)?.let { row("Tope mensual total", "${tokens(now.monthlyTotalTokens)} -> ${tokens(it)}") },
                    call.has("limit_own_key_companies").takeIf { it }?.let { row("Limitar con clave propia", if (call.boolean("limit_own_key_companies")) "Si" else "No") },
                    ServerToolGate.long(call, "retention_days", 1L..36_500L)?.let { row("Retencion", "${now.retentionDays} -> $it dias") },
                    row("Qué pasa", "Cambia lo que el servidor gasta en el proveedor de IA o quien puede usar el asistente."),
                )
            },
        ) { call ->
            val actor = gate.actor(call, "set_assistant_settings")
            refusals {
                service().config.update(
                    if (call.has("enabled")) call.boolean("enabled") else null, false,
                    call.string("model", 100).ifEmpty { null }, call.string("effort", 20).ifEmpty { null },
                    ServerToolGate.long(call, "monthly_total_tokens", 0..Long.MAX_VALUE),
                    if (call.has("limit_own_key_companies")) call.boolean("limit_own_key_companies") else null,
                    ServerToolGate.long(call, "retention_days", 1L..36_500L)?.toInt(), actor.audit,
                )
            }
            current()
        },
        McpTool(
            name = "set_company_assistant", title = "Cambiar el asistente de una empresa",
            description = "Permite o no el asistente a una empresa (allowed), fija su tope mensual propio (monthly_tokens, 0 sin tope; sin el campo, su parte del tope total) o enciende o apaga su " +
                "interruptor (company_enabled). Solo cambia lo enviado.",
            permission = Permission, destructive = true,
            inputSchema = McpSchema.obj(
                mapOf(
                    "code" to McpSchema.string("Codigo de la empresa (servidor: el modo Servidor, solo el dueno)."),
                    "allowed" to McpSchema.boolean("true: el servidor le permite el asistente."),
                    "monthly_tokens" to McpSchema.integer("Tope mensual propio de la empresa (0 sin tope; sin el campo, su parte igual del tope total; con allowed).", 0),
                    "company_enabled" to McpSchema.boolean("El interruptor de la propia empresa."),
                ),
                required = listOf("code"),
            ),
            preview = { call ->
                val actor = gate.actor(call, "set_company_assistant")
                val code = call.requiredString("code", 63)
                val name = service().companies(actor).firstOrNull { it.first == code }?.second ?: throw McpToolException("Empresa no encontrada: $code.")
                listOfNotNull(
                    row("Empresa", "$name ($code)"),
                    call.has("allowed").takeIf { it }?.let { row("Permitido por el servidor", if (call.boolean("allowed")) "Si" else "No") },
                    ServerToolGate.long(call, "monthly_tokens", 0..Long.MAX_VALUE)?.let { row("Limite mensual", tokens(it)) },
                    call.has("company_enabled").takeIf { it }?.let { row("Interruptor de la empresa", if (call.boolean("company_enabled")) "Encendido" else "Apagado") },
                )
            },
        ) { call ->
            val actor = gate.actor(call, "set_company_assistant")
            val assistant = service()
            val code = call.requiredString("code", 63)
            val name = assistant.companies(actor).firstOrNull { it.first == code }?.second ?: throw McpToolException("Empresa no encontrada: $code.")
            val switch = if (call.has("company_enabled")) call.boolean("company_enabled") else null
            val allowed = if (call.has("allowed")) call.boolean("allowed") else null
            if (switch == null && allowed == null) throw McpToolException("Envia allowed o company_enabled.")
            if (switch != null && isServerWorkspace(code)) throw McpToolException("En el modo Servidor el asistente se enciende en los ajustes del servidor.")
            val company: AssistantServerCompany = refusals {
                // The switch first: when it fails nothing else changes (as the route does).
                switch?.let { assistant.setCompanyEnabled(code, it, actor) }
                val allowance = allowed?.let { assistant.config.setAllowance(code, it, ServerToolGate.long(call, "monthly_tokens", 0..Long.MAX_VALUE), actor.audit) }
                    ?: assistant.config.allowance(code)
                assistant.company(code, name, assistant.config.read(), allowance, assistant.config.monthlyLimits())
            }
            json.encodeToJsonElement(AssistantServerCompany.serializer(), company)
        },
    )
}
