package com.ideasdeveloper.bms.server.admins

import com.ideasdeveloper.bms.server.modules.McpToolCall
import com.ideasdeveloper.bms.server.modules.McpToolException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.UUID

/** What a server tool ("servidor_*") needs, like [RoutePolicy] for a route. */
sealed interface ServerToolPolicy {
    /** Only the server owner. The default for any tool not in the table. */
    data object OwnerOnly : ServerToolPolicy

    /**
     * An administrator needs [permission]; with [companyArgument] the company the call names there must be in their scope
     * (no company named: the tool itself keeps to the scope); with [allCompanies] every company must be in scope.
     */
    data class Requires(
        val permission: ServerPermission,
        val companyArgument: String? = null,
        val allCompanies: Boolean = false,
    ) : ServerToolPolicy
}

/**
 * Every server tool and what it needs (SERVER_ADMINS.md §3, the same rule as [ServerRoutePolicies]). Keys are the qualified
 * names the agents see ("servidor_<name>"). Deny by default: a tool that is not listed is owner only, and
 * ToolRegistryContractTest fails for any registered server tool missing here. The tools that change something for an
 * administrator read the caller again on every call ([ServerToolGate]); the older company and extension tools stay owner
 * only (they run with the owner's role).
 */
object ServerToolPolicies {
    private fun needs(permission: ServerPermission, company: String? = null) = ServerToolPolicy.Requires(permission, company)
    private fun everyCompany(permission: ServerPermission) = ServerToolPolicy.Requires(permission, allCompanies = true)
    private val owner = ServerToolPolicy.OwnerOnly

    val all: Map<String, ServerToolPolicy> = buildMap {
        // Companies, modules and the workspace (ServerMcpTools): they run as the owner's role.
        listOf(
            "list_companies", "create_company", "update_company", "set_company_active", "delete_company", "set_company_module",
            "list_modules", "remove_module", "set_workspace_module", "get_module_catalog",
        ).forEach { put(it, owner) }
        // Extensions (ExtensionMcpTools): they run as the owner's role.
        listOf(
            "list_extensions", "install_extension", "configure_extension", "set_extension_enabled", "preview_extension_uninstall",
            "uninstall_extension", "apply_extension_to_group", "list_extension_packages",
        ).forEach { put(it, owner) }
        // Audit (ServerAuditMcpTools): the tools keep to the scope themselves.
        put("list_server_audit", needs(ServerPermission.AuditView, "company"))
        put("list_company_activity", needs(ServerPermission.AuditView, "company"))
        // Administrators and passwords (ServerAdminMcpTools): only the owner manages administrators.
        listOf(
            "list_admins", "get_admin", "create_admin", "set_admin_permissions", "set_admin_companies", "set_admin_status",
            "require_admin_password_change", "send_admin_password_reset",
        ).forEach { put(it, owner) }
        put("send_business_owner_password_reset", needs(ServerPermission.CompaniesOwnerPassword, "code"))
        // Translator (TranslationMcpTools): settings and quotas apply to every company.
        put("get_translation_settings", everyCompany(ServerPermission.TranslationManage))
        put("get_translation_usage", needs(ServerPermission.TranslationManage))
        put("set_translation_settings", everyCompany(ServerPermission.TranslationManage))
        put("set_company_translation", everyCompany(ServerPermission.TranslationManage))
        // Assistant (AssistantSettingsMcpTools).
        put("get_assistant_settings", everyCompany(ServerPermission.AssistantManage))
        put("list_assistant_companies", needs(ServerPermission.AssistantManage))
        put("set_assistant_settings", everyCompany(ServerPermission.AssistantManage))
        put("set_company_assistant", needs(ServerPermission.AssistantManage, "code"))
        // Server status (ServerStatusMcpTools), storage (StorageMcpTools), packages (ModuleInstallMcpTools), Core (CoreUpdateMcpTools).
        put("list_server_errors", needs(ServerPermission.LogsView))
        put("get_backup_status", owner)
        put("get_storage", owner)
        put("set_company_storage_quota", owner)
        put("install_module", needs(ServerPermission.ModulesInstall))
        put("update_module", needs(ServerPermission.ModulesInstall))
        // The owner only, whatever the route allows an administrator: it restarts the server.
        put("get_core_update", owner)
        put("request_core_update", owner)
    }.mapKeys { (name, _) -> "servidor_$name" }

    fun of(qualifiedName: String): ServerToolPolicy = all[qualifiedName] ?: ServerToolPolicy.OwnerOnly

    /** Whether [actor] is offered the tool now (the company of a call is checked when it runs). */
    fun offers(actor: ServerActor, qualifiedName: String): Boolean = when (val policy = of(qualifiedName)) {
        ServerToolPolicy.OwnerOnly -> actor.isOwner
        is ServerToolPolicy.Requires -> actor.has(policy.permission) && (!policy.allCompanies || actor.companyScope == null)
    }

    /** The refusal of [actor] for a call of the tool with [argument] (an argument's text, null when absent), or null. */
    fun refusal(actor: ServerActor, qualifiedName: String, argument: (String) -> String?): ServerPermissionException? {
        if (actor.isOwner) return null
        return when (val policy = of(qualifiedName)) {
            ServerToolPolicy.OwnerOnly -> ServerPermissionException(null)
            is ServerToolPolicy.Requires -> when {
                !actor.has(policy.permission) -> ServerPermissionException(policy.permission)
                policy.allCompanies && actor.companyScope != null ->
                    ServerPermissionException(policy.permission, null, com.ideasdeveloper.bms.server.i18n.tr("Para hacerlo necesitas todas las empresas en tu alcance."))
                else -> policy.companyArgument?.let(argument)?.takeIf { it.isNotEmpty() }
                    ?.takeIf { !actor.mayActOn(it) }?.let { ServerPermissionException(policy.permission, it) }
            }
        }
    }
}

/**
 * The person behind a call of a server tool, read now ([liveActor]: an active owner, or an active administrator without a
 * pending password change or two-step set-up), checked against [ServerToolPolicies]. Every new server tool starts with it,
 * so a right removed since the model saw the list stops the call.
 */
class ServerToolGate(private val liveActor: (UUID) -> ServerActorLookup) {
    fun actor(call: McpToolCall, name: String): ServerActor {
        val userId = call.permissions.userId ?: throw McpToolException("No se pudo identificar al usuario.")
        val actor = (liveActor(userId) as? ServerActorLookup.Found)?.actor
            ?: throw McpToolException("Tu usuario ya no puede usar las herramientas del servidor.")
        ServerToolPolicies.refusal(actor, "servidor_$name") { key -> call.string(key, 63) }?.let { throw McpToolException(it.message.orEmpty()) }
        return actor
    }

    companion object {
        /** A whole number argument in [range]; null when absent or JSON null (to tell "not sent" from a value). */
        fun long(call: McpToolCall, key: String, range: LongRange): Long? {
            val value = call.arguments[key] ?: return null
            if (value is JsonNull) return null
            val number = (value as? JsonPrimitive)?.contentOrNull?.trim()?.toLongOrNull()
                ?: throw McpToolException("El argumento '$key' debe ser un numero entero.")
            if (number !in range) throw McpToolException("El argumento '$key' debe estar entre ${range.first} y ${range.last}.")
            return number
        }

        /** A list of texts (each trimmed, at most [maxItems] of [maxLength]); null when absent. */
        fun strings(call: McpToolCall, key: String, maxItems: Int = 200, maxLength: Int = 63): List<String>? {
            val value = call.arguments[key] ?: return null
            if (value is JsonNull) return null
            val items = value as? JsonArray ?: throw McpToolException("El argumento '$key' debe ser una lista.")
            if (items.size > maxItems) throw McpToolException("El argumento '$key' tiene demasiados elementos.")
            return items.map { item -> (item as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.take(maxLength) ?: throw McpToolException("El argumento '$key' debe ser una lista de textos.") }
        }

        /** The schema of a list of texts. */
        fun stringList(description: String): JsonObject = kotlinx.serialization.json.buildJsonObject {
            put("type", JsonPrimitive("array"))
            put("description", JsonPrimitive(description))
            put("items", kotlinx.serialization.json.buildJsonObject { put("type", JsonPrimitive("string")) })
        }
    }
}
