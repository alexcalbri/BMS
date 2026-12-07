package com.ideasdeveloper.bms.server.translation

import com.ideasdeveloper.bms.TranslationUsageResponse
import com.ideasdeveloper.bms.server.admins.ServerToolGate
import com.ideasdeveloper.bms.server.modules.McpPreviewRow
import com.ideasdeveloper.bms.server.modules.McpSchema
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.McpToolException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.YearMonth

/**
 * The server's translator as server tools (Core 0.28.1): its settings without the key (not even its hint), the use of
 * the month and the limits, through the same [TranslationServerAdmin] the routes use and with their policy
 * (server.translation.manage; settings and quotas need every company in scope: ServerToolPolicies). The key is only set
 * from the app.
 */
class TranslationMcpTools(private val gate: ServerToolGate, private val admin: () -> TranslationServerAdmin?) {
    companion object {
        private const val Permission = "server_owner"
        private val json = Json { encodeDefaults = true }

        const val Instructions =
            "Traductor del servidor: servidor_get_translation_settings, servidor_get_translation_usage y los cambios de limites. " +
                "La clave del traductor solo se pone desde la app; nunca la pidas."

        /** The settings as the tools answer: whether a key is set, never the key nor any part of it. */
        fun settingsJson(settings: com.ideasdeveloper.bms.TranslationServerSettingsResponse): JsonObject = buildJsonObject {
            put("provider", settings.provider)
            put("model", settings.model)
            put("keySet", settings.keySet)
            put("monthlyChars", settings.monthlyChars)
            put("ownDailyChars", settings.ownDailyChars)
            put("status", settings.status)
            put("keyStorageAvailable", settings.secretsAvailable)
        }
    }

    private fun service(): TranslationServerAdmin = admin() ?: throw McpToolException("El traductor del servidor no esta disponible.")

    private fun <T> refusals(block: () -> T): T = try {
        block()
    } catch (failure: TranslationSettingsException) {
        throw McpToolException(failure.message.orEmpty())
    }

    private fun row(label: String, value: String) = McpPreviewRow(label, value)

    private fun chars(value: Long?) = value?.let { "%,d caracteres".format(it) } ?: "Sin cambio"

    val tools: List<McpTool> = listOf(
        McpTool(
            name = "get_translation_settings", title = "Ver ajustes del traductor",
            description = "Proveedor, modelo, si hay clave (nunca la clave), presupuesto mensual del servidor y limite diario de las empresas con clave propia.",
            permission = Permission, readOnly = true,
        ) { call ->
            gate.actor(call, "get_translation_settings")
            settingsJson(service().settings())
        },
        McpTool(
            name = "get_translation_usage", title = "Ver uso del traductor",
            description = "Caracteres traducidos por empresa en un mes (por defecto el actual), con la cuota de cada una. Solo las empresas de tu alcance.",
            permission = Permission, readOnly = true,
            inputSchema = McpSchema.obj(mapOf("month" to McpSchema.string("Mes AAAA-MM, del actual a 12 meses atras."))),
        ) { call ->
            val actor = gate.actor(call, "get_translation_usage")
            val translation = service()
            val current = translation.currentMonth()
            val month = call.string("month", 7).takeIf { it.isNotEmpty() }?.let { raw ->
                runCatching { YearMonth.parse(raw) }.getOrNull()
                    ?.takeIf { !it.isAfter(current) && !it.isBefore(current.minusMonths(TranslationServerAdmin.MaxMonthsBack.toLong())) }
                    ?: throw McpToolException("El mes debe ser AAAA-MM, del actual a 12 meses atras.")
            } ?: current
            json.encodeToJsonElement(TranslationUsageResponse.serializer(), translation.usage(actor, month))
        },
        McpTool(
            name = "set_translation_settings", title = "Cambiar ajustes del traductor",
            description = "Cambia el proveedor (google o anthropic), el modelo, el presupuesto mensual del servidor o el limite diario de las empresas con clave propia. " +
                "Solo cambia lo enviado. La clave no se cambia aqui.",
            permission = Permission,
            inputSchema = McpSchema.obj(
                mapOf(
                    "provider" to McpSchema.string("Proveedor.", enum = listOf(TranslationProviderIds.Google, TranslationProviderIds.Claude)),
                    "model" to McpSchema.string("Modelo de Claude (solo con anthropic)."),
                    "monthly_chars" to McpSchema.integer("Caracteres al mes que paga el servidor, repartidos entre las empresas.", 0),
                    "own_daily_chars" to McpSchema.integer("Limite diario de una empresa con clave propia.", 0),
                ),
            ),
            preview = { call ->
                gate.actor(call, "set_translation_settings")
                val now = service().settings()
                listOfNotNull(
                    call.string("provider", 20).takeIf { it.isNotEmpty() }?.let { row("Proveedor", "${now.provider} -> $it") },
                    call.string("model", 100).takeIf { it.isNotEmpty() }?.let { row("Modelo", "${now.model} -> $it") },
                    ServerToolGate.long(call, "monthly_chars", 0..Long.MAX_VALUE)?.let { row("Presupuesto mensual", "${chars(now.monthlyChars)} -> ${chars(it)}") },
                    ServerToolGate.long(call, "own_daily_chars", 0..Long.MAX_VALUE)?.let { row("Limite diario con clave propia", "${chars(now.ownDailyChars)} -> ${chars(it)}") },
                    row("Qué pasa", "Cambia lo que el servidor paga al proveedor del traductor y lo que cada empresa puede traducir."),
                )
            },
        ) { call ->
            val actor = gate.actor(call, "set_translation_settings")
            val translation = service()
            refusals {
                translation.config.update(
                    call.string("provider", 20).ifEmpty { null }, call.string("model", 100).ifEmpty { null },
                    ServerToolGate.long(call, "monthly_chars", 0..Long.MAX_VALUE), ServerToolGate.long(call, "own_daily_chars", 0..Long.MAX_VALUE),
                    actor.audit, translation.eligible(),
                )
            }
            settingsJson(translation.settings())
        },
        McpTool(
            name = "set_company_translation", title = "Cambiar cuota de traduccion de una empresa",
            description = "Fija los caracteres al mes de una empresa dentro del presupuesto del servidor; sin monthly_chars vuelve a su parte igual.",
            permission = Permission,
            inputSchema = McpSchema.obj(
                mapOf(
                    "code" to McpSchema.string("Codigo de la empresa."),
                    "monthly_chars" to McpSchema.integer("Caracteres al mes; omitelo para volver a la parte igual.", 0),
                ),
                required = listOf("code"),
            ),
            preview = { call ->
                gate.actor(call, "set_company_translation")
                val code = call.requiredString("code", 63)
                if (!service().companyExists(code)) throw McpToolException("Empresa no encontrada: $code.")
                listOf(
                    row("Empresa", code),
                    row("Cuota nueva", ServerToolGate.long(call, "monthly_chars", 0..Long.MAX_VALUE)?.let(::chars) ?: "Su parte igual del presupuesto"),
                    row("Qué pasa", "Cambia tambien la parte de las demas empresas que usan la clave del servidor."),
                )
            },
        ) { call ->
            val actor = gate.actor(call, "set_company_translation")
            val code = call.requiredString("code", 63)
            val translation = service()
            if (!translation.companyExists(code)) throw McpToolException("Empresa no encontrada: $code.")
            val answer = refusals { translation.setQuota(code, ServerToolGate.long(call, "monthly_chars", 0..Long.MAX_VALUE), actor) }
            json.encodeToJsonElement(TranslationUsageResponse.serializer(), answer) as JsonElement
        },
    )
}
