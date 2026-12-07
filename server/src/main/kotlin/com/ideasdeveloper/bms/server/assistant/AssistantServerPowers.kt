package com.ideasdeveloper.bms.server.assistant

/**
 * The server tools the in-app assistant may only use when their power is in [Enabled] (Core 0.28.1). It is a constant on
 * purpose, not a setting: no screen, file nor request changes it, and the assistant (or text injected into it) can never turn
 * one on; changing it is a new Core version (the `enabled` parameters of [blocked] and ServerPersonGrants exist for the tests
 * only). The MCP agents of the owner never get these tools, nor any other sensitive person tool (Core 0.28.2,
 * RegisteredModuleMcp.assistantOnlyTools); they keep delete_company and remove_module as before. A tool renamed here is caught
 * by ToolRegistryContractTest.
 */
enum class AssistantServerPowers(val tools: Set<String>) {
    /** Deleting a company and its whole database: never undone. */
    DeleteCompany(setOf("servidor_delete_company")),

    /** Removing a module's code from the server. */
    RemoveModule(setOf("servidor_remove_module")),

    /** Asking for a Core update (the server restarts); reading whether there is one is not a power. */
    CoreUpdate(setOf("servidor_request_core_update")),

    /** Forcing a password change or sending the reset code by email; never setting, generating to show or returning one. */
    PeoplePasswords(setOf("servidor_require_admin_password_change", "servidor_send_admin_password_reset", "servidor_send_business_owner_password_reset"));

    companion object {
        /** The powers the assistant has. The owner's decision (Core 0.28.1): the Core update and the password resets. */
        val Enabled: Set<AssistantServerPowers> = setOf(CoreUpdate, PeoplePasswords)

        /** The tools the assistant is never offered with [enabled] powers. */
        fun blocked(enabled: Set<AssistantServerPowers> = Enabled): Set<String> = (entries - enabled).flatMapTo(mutableSetOf()) { it.tools }
    }
}
