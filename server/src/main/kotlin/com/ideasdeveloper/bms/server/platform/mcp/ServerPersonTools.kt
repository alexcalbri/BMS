package com.ideasdeveloper.bms.server.platform.mcp

import com.ideasdeveloper.bms.server.admins.ServerAdminMcpTools
import com.ideasdeveloper.bms.server.admins.ServerAdminService
import com.ideasdeveloper.bms.server.admins.ServerToolGate
import com.ideasdeveloper.bms.server.assistant.AssistantServerAdmin
import com.ideasdeveloper.bms.server.assistant.AssistantSettingsMcpTools
import com.ideasdeveloper.bms.server.company.application.CompanyProvisioningService
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.install.ModuleInstallMcpTools
import com.ideasdeveloper.bms.server.platform.BackupStatusReader
import com.ideasdeveloper.bms.server.platform.ServerStatusMcpTools
import com.ideasdeveloper.bms.server.platform.coreupdate.CoreUpdateMcpTools
import com.ideasdeveloper.bms.server.platform.coreupdate.CoreUpdateService
import com.ideasdeveloper.bms.server.storage.StorageAdmin
import com.ideasdeveloper.bms.server.storage.StorageMcpTools
import com.ideasdeveloper.bms.server.translation.TranslationMcpTools
import com.ideasdeveloper.bms.server.translation.TranslationServerAdmin

/**
 * The server tools of the people of the server (Core 0.28.1), each in the package of its domain, with their guidance. MCP agents
 * get only [AgentTools] of them (Core 0.28.2): harmless reads; the rest (administrators, passwords, packages, Core update,
 * assistant and translator settings and quotas) only the in-app assistant, behind its card.
 */
class ServerPersonTools(val tools: List<McpTool>, val instructions: String) {
    companion object {
        /** The person tools MCP agents get too (names without the "servidor_" prefix): reads with nothing sensitive in them. */
        val AgentTools = setOf("get_backup_status", "get_storage", "get_core_update")

        /** The guidance of [AgentTools] for MCP agents. */
        const val AgentInstructions =
            "Estado del servidor (solo lectura): servidor_get_backup_status (ultimo respaldo), servidor_get_storage (almacenamiento y cuotas) " +
                "y servidor_get_core_update (version del servidor y si hay una nueva). Lo demas de administrar el servidor se hace en la app."

        /** Every service is a function: they are built after the server's MCP and only reached when a tool runs. */
        fun of(
            gate: ServerToolGate,
            admins: () -> ServerAdminService,
            provisioning: () -> CompanyProvisioningService,
            sendReset: (username: String, companyCode: String?) -> Unit,
            translation: () -> TranslationServerAdmin?,
            assistant: () -> AssistantServerAdmin?,
            backups: BackupStatusReader,
            storage: () -> StorageAdmin?,
            coreUpdates: () -> CoreUpdateService?,
        ): ServerPersonTools {
            val parts = listOf(
                ServerAdminMcpTools(gate, admins, provisioning, sendReset).tools to ServerAdminMcpTools.Instructions,
                TranslationMcpTools(gate, translation).tools to TranslationMcpTools.Instructions,
                AssistantSettingsMcpTools(gate, assistant).tools to AssistantSettingsMcpTools.Instructions,
                ServerStatusMcpTools(gate, backups).tools to ServerStatusMcpTools.Instructions,
                StorageMcpTools(gate, storage).tools to StorageMcpTools.Instructions,
                ModuleInstallMcpTools(gate, provisioning).tools to ModuleInstallMcpTools.Instructions,
                CoreUpdateMcpTools(gate, coreUpdates).tools to CoreUpdateMcpTools.Instructions,
            )
            return ServerPersonTools(parts.flatMap { it.first }, parts.joinToString("\n\n") { it.second })
        }
    }
}
