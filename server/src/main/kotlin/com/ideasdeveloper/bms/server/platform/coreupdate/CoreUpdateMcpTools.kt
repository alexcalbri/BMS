package com.ideasdeveloper.bms.server.platform.coreupdate

import com.ideasdeveloper.bms.server.admins.ServerToolGate
import com.ideasdeveloper.bms.server.modules.McpPreviewRow
import com.ideasdeveloper.bms.server.modules.McpSchema
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.McpToolException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * The Core update as server tools (Core 0.28.1), the owner only (ServerToolPolicies): the same [CoreUpdateService] and the
 * same checks as GET/POST /server/core-update. The request must name the exact commit the status showed (the app sends it
 * too), the root helper checks the signature and runs the preflight, and the server restarts. Nothing else is skipped or
 * added: that route asks for no password nor a recent second factor.
 */
class CoreUpdateMcpTools(private val gate: ServerToolGate, private val service: () -> CoreUpdateService?) {
    companion object {
        private const val Permission = "server_owner"
        private val json = Json { encodeDefaults = true }

        const val Instructions =
            "Actualizacion del servidor (solo el dueno): servidor_get_core_update dice si hay una version nueva y su commit; " +
                "servidor_request_core_update la pide con ese commit exacto. El servicio se reinicia y la app se desconecta unos minutos."
    }

    private fun updates(): CoreUpdateService = service() ?: throw McpToolException("La actualizacion del servidor no esta disponible.")

    private fun row(label: String, value: String) = McpPreviewRow(label, value)

    val tools: List<McpTool> = listOf(
        McpTool(
            name = "get_core_update", title = "Ver actualizacion del servidor",
            description = "Version instalada, ultima version publicada y su commit, si hay actualizacion, si se exige firma y el estado de la ultima solicitud.",
            permission = Permission, readOnly = true,
        ) { call ->
            gate.actor(call, "get_core_update")
            json.encodeToJsonElement(CoreUpdateStatusResponse.serializer(), updates().status()) as JsonElement
        },
        McpTool(
            name = "request_core_update", title = "Actualizar el servidor",
            description = "Pide instalar la ultima version del Core con el commit exacto que mostro servidor_get_core_update (latestCommit). " +
                "La instala el ayudante del servidor (firma y revision previa) y el servicio se reinicia.",
            permission = Permission, destructive = true,
            inputSchema = McpSchema.obj(
                mapOf("target_commit" to McpSchema.string("Commit de 40 caracteres hexadecimales (latestCommit de servidor_get_core_update).")),
                required = listOf("target_commit"),
            ),
            preview = { call ->
                gate.actor(call, "request_core_update")
                // Only what was read last (Core 0.28.2): a preview makes no request. The run checks the commit against GitHub.
                val status = updates().status(fetch = false)
                val commit = call.requiredString("target_commit", 64).lowercase()
                listOfNotNull(
                    row("Version", "${status.currentVersion} -> ${status.latestVersion ?: "desconocida"}"),
                    row("Commit", commit),
                    status.latestCommit?.takeIf { it != commit }?.let { row("Aviso", "No es el commit publicado ahora ($it): la solicitud se rechazara.") },
                    row("Firma", if (status.signatureRequired) "Se exige una firma valida de la llave instalada." else "Este servidor no tiene llave de firma: se instala sin firma."),
                    row("Qué pasa", "El ayudante del servidor descarga esa version, la revisa e instala, y el servicio se reinicia: la app se desconecta unos minutos."),
                )
            },
        ) { call ->
            val actor = gate.actor(call, "request_core_update")
            val commit = call.requiredString("target_commit", 64)
            when (val outcome = updates().request(actor.login, commit)) {
                is CoreUpdateOutcome.Accepted -> json.encodeToJsonElement(CoreUpdateRequestDto.serializer(), outcome.request)
                CoreUpdateOutcome.CatalogUnavailable -> throw McpToolException("No se pudo leer el catalogo de versiones.")
                CoreUpdateOutcome.UpToDate -> throw McpToolException("El servidor ya tiene la ultima version.")
                CoreUpdateOutcome.InProgress -> throw McpToolException("Ya hay una actualizacion en curso.")
                CoreUpdateOutcome.CommitUnavailable -> throw McpToolException("No se pudo leer en GitHub el commit de la ultima version.")
                CoreUpdateOutcome.InvalidCommit -> throw McpToolException("Indica el commit (40 hex) que mostro servidor_get_core_update.")
                is CoreUpdateOutcome.CommitChanged -> throw McpToolException("La version publicada cambio (ahora: commit ${outcome.latestCommit}). Revisala otra vez.")
            }
        },
    )
}
