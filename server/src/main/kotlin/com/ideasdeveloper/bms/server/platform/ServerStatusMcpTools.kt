package com.ideasdeveloper.bms.server.platform

import com.ideasdeveloper.bms.server.admins.ServerToolGate
import com.ideasdeveloper.bms.server.app.RecentServerErrors
import com.ideasdeveloper.bms.server.app.ServerLogsResponse
import com.ideasdeveloper.bms.server.modules.McpSchema
import com.ideasdeveloper.bms.server.modules.McpTool
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Server status as server tools (Core 0.28.1): the recent errors (the same sanitized view as GET /server/logs,
 * server.logs.view) and the state of the daily backup (read only, the owner only; there is no backup service to start one).
 */
class ServerStatusMcpTools(private val gate: ServerToolGate, private val backups: BackupStatusReader) {
    companion object {
        private const val Permission = "server_owner"
        private val json = Json { encodeDefaults = true }

        const val Instructions =
            "Estado del servidor: servidor_list_server_errors (errores recientes, ya sin claves ni contrasenas) y servidor_get_backup_status " +
                "(el ultimo respaldo diario; los respaldos no se lanzan desde aqui)."
    }

    val tools: List<McpTool> = listOf(
        McpTool(
            name = "list_server_errors", title = "Ver errores del servidor",
            description = "Los errores recientes del servidor, lo mas reciente primero (hasta 100), con los valores sensibles ocultos. Pueden traer datos de clientes.",
            permission = Permission, readOnly = true,
            inputSchema = McpSchema.obj(mapOf("limit" to McpSchema.integer("Cuantos errores (20 por defecto).", 1, 100))),
        ) { call ->
            gate.actor(call, "list_server_errors")
            val limit = call.int("limit", 20, 1..100)
            json.encodeToJsonElement(ServerLogsResponse.serializer(), ServerLogsResponse(RecentServerErrors.snapshot().asReversed().take(limit))) as JsonElement
        },
        McpTool(
            name = "get_backup_status", title = "Ver estado del respaldo",
            description = "Cuando termino el ultimo respaldo diario del servidor, si salio bien y si hay copia fuera del servidor configurada.",
            permission = Permission, readOnly = true,
        ) { call ->
            gate.actor(call, "get_backup_status")
            backups.read()
        },
    )
}
