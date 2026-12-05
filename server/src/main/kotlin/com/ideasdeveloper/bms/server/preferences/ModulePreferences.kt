package com.ideasdeveloper.bms.server.preferences

import com.ideasdeveloper.bms.server.modules.ModulePermissions
import java.sql.Connection

/**
 * Small preferences a module remembers for the person of the session, in the company's database (tenant V024, application_preferences):
 * a short text under a key "<module>.<name>" (for example the last view of a list). It is per person and never shared: a company user and
 * a server person (the server owner, who has no row among the company's users) have their own, and two server people never see each
 * other's. Nothing here names a module; the key is the module's own. Not for business data.
 */
object ModulePreferences {
    const val MaxKeys = 200
    const val MaxValue = 200
    val Key = Regex("^[a-z][a-z0-9_]{0,38}\\.[a-z][a-z0-9_.]{0,39}$")

    /** The person [permissions] is: the user of the company, the server person (server owner), or null when it carries no person. */
    fun principalOf(permissions: ModulePermissions): PrefsPrincipal? {
        val id = permissions.userId ?: return null
        return if (permissions.serverOwner) PrefsPrincipal.server(id) else PrefsPrincipal.user(id)
    }

    fun get(tenant: Connection, permissions: ModulePermissions, key: String): String? =
        principalOf(permissions)?.let { get(tenant, it, key) }

    /** True when saved or nothing to save; false when the key or value is not valid or the person keeps [MaxKeys] others already. */
    fun set(tenant: Connection, permissions: ModulePermissions, key: String, value: String): Boolean =
        principalOf(permissions)?.let { set(tenant, it, key, value) } ?: true

    fun get(tenant: Connection, principal: PrefsPrincipal, key: String): String? {
        if (!Key.matches(key)) return null
        return tenant.prepareStatement("SELECT pref_value FROM application_preferences WHERE principal_kind = ? AND principal_id = ? AND pref_key = ?").use { query ->
            query.setString(1, principal.kind.id)
            query.setObject(2, principal.id)
            query.setString(3, key)
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
    }

    /**
     * Replaces the value. A user the company has no row for saves nothing (their row is the proof they belong to it) and is not an error;
     * a server person needs none. A person that already keeps [MaxKeys] keys cannot add another (false).
     */
    fun set(tenant: Connection, principal: PrefsPrincipal, key: String, value: String): Boolean {
        // Seeing the app as someone else changes nothing of theirs, not even a remembered view.
        if (com.ideasdeveloper.bms.server.viewas.ViewAsContext.active) return true
        if (!Key.matches(key) || value.isEmpty() || value.length > MaxValue) return false
        val saved = tenant.prepareStatement(
            """
            INSERT INTO application_preferences (principal_kind, principal_id, pref_key, pref_value, updated_at)
            SELECT ?, ?, ?, ?, CURRENT_TIMESTAMP
            WHERE (? = 'server' OR EXISTS (SELECT 1 FROM application_users u WHERE u.id = ?))
              AND (EXISTS (SELECT 1 FROM application_preferences p WHERE p.principal_kind = ? AND p.principal_id = ? AND p.pref_key = ?)
                   OR (SELECT count(*) FROM application_preferences p WHERE p.principal_kind = ? AND p.principal_id = ?) < ?)
            ON CONFLICT (principal_kind, principal_id, pref_key) DO UPDATE SET pref_value = EXCLUDED.pref_value, updated_at = CURRENT_TIMESTAMP
            """.trimIndent(),
        ).use { upsert ->
            upsert.setString(1, principal.kind.id)
            upsert.setObject(2, principal.id)
            upsert.setString(3, key)
            upsert.setString(4, value)
            upsert.setString(5, principal.kind.id)
            upsert.setObject(6, principal.id)
            upsert.setString(7, principal.kind.id)
            upsert.setObject(8, principal.id)
            upsert.setString(9, key)
            upsert.setString(10, principal.kind.id)
            upsert.setObject(11, principal.id)
            upsert.setInt(12, MaxKeys)
            upsert.executeUpdate()
        }
        if (saved > 0) return true
        // Nothing written: a company user without a row (accepted silently) or the limit was reached.
        if (principal.kind == PrefsPrincipal.Kind.Server) return false
        return tenant.prepareStatement("SELECT 1 FROM application_users WHERE id = ?").use { query ->
            query.setObject(1, principal.id)
            query.executeQuery().use { rows -> !rows.next() }
        }
    }
}
