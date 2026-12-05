package com.ideasdeveloper.bms.server.preferences

import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.platform.ServerWorkspace
import java.sql.Connection
import java.util.UUID

/** Who a session is for the preferences stored in a company's database (tenant V023/V024). */
object PrefsPersons {
    /**
     * A user with a row in this company's application_users, else (only in the server workspace) an active server owner by their central id,
     * else nobody (null). The user row comes first, so an owner who enters a company as its business owner (switcher) is that user, as always.
     */
    fun principalOf(access: ModuleAccessService, tenant: Connection, companyCode: String, userId: UUID): PrefsPrincipal? {
        val isUser = tenant.prepareStatement("SELECT 1 FROM application_users WHERE id = ?").use { query ->
            query.setObject(1, userId)
            query.executeQuery().use { it.next() }
        }
        return when {
            isUser -> PrefsPrincipal.user(userId)
            companyCode == ServerWorkspace.Code && access.isActiveServerOwner(userId) -> PrefsPrincipal.server(userId)
            else -> null
        }
    }
}
