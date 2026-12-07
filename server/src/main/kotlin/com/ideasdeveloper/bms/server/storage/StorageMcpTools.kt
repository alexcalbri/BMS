package com.ideasdeveloper.bms.server.storage

import com.ideasdeveloper.bms.server.admins.ServerToolGate
import com.ideasdeveloper.bms.server.modules.McpPreviewRow
import com.ideasdeveloper.bms.server.modules.McpSchema
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.McpToolException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * Storage of the companies as server tools (Core 0.28.1), the owner only like its routes (STORAGE_QUOTA.md): the same
 * [StorageAdmin] reads and [StorageQuotas.setCompany], audited as the owner.
 */
class StorageMcpTools(private val gate: ServerToolGate, private val storage: () -> StorageAdmin?) {
    companion object {
        private const val Permission = "server_owner"
        private val json = Json { encodeDefaults = true }

        const val Instructions =
            "Almacenamiento (solo el dueno): servidor_get_storage muestra el disco libre y lo que usa cada empresa; " +
                "servidor_set_company_storage_quota cambia la cuota de una empresa."
    }

    private fun admin(): StorageAdmin = storage() ?: throw McpToolException("El almacenamiento no esta disponible.")

    private fun size(bytes: Long?) = when {
        bytes == null -> "la cuota por defecto"
        bytes >= 1L shl 30 -> "%.1f GiB".format(bytes / (1L shl 30).toDouble())
        else -> "%.1f MiB".format(bytes / (1L shl 20).toDouble())
    }

    val tools: List<McpTool> = listOf(
        McpTool(
            name = "get_storage", title = "Ver almacenamiento",
            description = "Disco libre y total, cuota por defecto y, por empresa, lo que usa y su cuota.",
            permission = Permission, readOnly = true,
        ) { call ->
            gate.actor(call, "get_storage")
            json.encodeToJsonElement(ServerStorageResponse.serializer(), admin().server()) as JsonElement
        },
        McpTool(
            name = "set_company_storage_quota", title = "Cambiar cuota de almacenamiento",
            description = "Fija la cuota de archivos de una empresa en bytes; sin quota_bytes vuelve a la cuota por defecto.",
            permission = Permission,
            inputSchema = McpSchema.obj(
                mapOf(
                    "code" to McpSchema.string("Codigo de la empresa."),
                    "quota_bytes" to McpSchema.integer("Cuota en bytes; omitela para volver a la cuota por defecto.", 0),
                ),
                required = listOf("code"),
            ),
            preview = { call ->
                gate.actor(call, "set_company_storage_quota")
                val code = call.requiredString("code", 63)
                val company = admin().company(code) ?: throw McpToolException("Empresa no encontrada: $code.")
                val quota = ServerToolGate.long(call, "quota_bytes", 0..Long.MAX_VALUE)
                listOfNotNull(
                    McpPreviewRow("Empresa", "${company.name} ($code)"),
                    McpPreviewRow("Usa ahora", size(company.usedBytes)),
                    McpPreviewRow("Cuota", "${size(company.quotaBytes)} -> ${size(quota)}"),
                    quota?.takeIf { it < company.usedBytes }?.let { McpPreviewRow("Aviso", "La cuota nueva es menor que lo que ya usa: no podra subir archivos nuevos.") },
                )
            },
        ) { call ->
            val actor = gate.actor(call, "set_company_storage_quota")
            val code = call.requiredString("code", 63)
            val storage = admin()
            if (storage.company(code) == null) throw McpToolException("Empresa no encontrada: $code.")
            try {
                storage.quotas.setCompany(code, ServerToolGate.long(call, "quota_bytes", 0..Long.MAX_VALUE), actor.audit)
            } catch (invalid: IllegalArgumentException) {
                throw McpToolException(invalid.message.orEmpty())
            }
            json.encodeToJsonElement(CompanyStorageResponse.serializer(), storage.company(code)!!)
        },
    )
}
