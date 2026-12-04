package com.ideasdeveloper.bms.server.tableprefs

import com.ideasdeveloper.bms.server.preferences.PrefsPrincipal
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.sql.Connection
import java.util.UUID

/**
 * The table preferences of the people of one company: its users (tenant V023, application_user_table_prefs) and the server people who work
 * in it without being users (tenant V024, server_person_table_prefs). Every query is by the person of the session, in the table of their kind.
 */
object TablePrefsStore {
    private val json = Json
    private val strings = ListSerializer(String.serializer())

    // Table and id column per kind: constants, never text from a request.
    private fun table(principal: PrefsPrincipal) = if (principal.kind == PrefsPrincipal.Kind.Server) "server_person_table_prefs" else "application_user_table_prefs"
    private fun column(principal: PrefsPrincipal) = if (principal.kind == PrefsPrincipal.Kind.Server) "person_id" else "user_id"

    fun get(tenant: Connection, userId: UUID, tableId: String): TablePrefs = get(tenant, PrefsPrincipal.user(userId), tableId)

    fun get(tenant: Connection, principal: PrefsPrincipal, tableId: String): TablePrefs =
        many(tenant, principal, setOf(tableId))[tableId] ?: TablePrefs()

    /** The saved preferences of [userId] for [tableIds] (the ones with none are absent). */
    fun many(tenant: Connection, userId: UUID, tableIds: Set<String>): Map<String, TablePrefs> = many(tenant, PrefsPrincipal.user(userId), tableIds)

    fun many(tenant: Connection, principal: PrefsPrincipal, tableIds: Set<String>): Map<String, TablePrefs> {
        if (tableIds.isEmpty()) return emptyMap()
        return tenant.prepareStatement(
            "SELECT table_id, columns::text, groups::text FROM ${table(principal)} WHERE ${column(principal)} = ? AND table_id = ANY(?)",
        ).use { query ->
            query.setObject(1, principal.id)
            query.setArray(2, tenant.createArrayOf("text", tableIds.toTypedArray()))
            query.executeQuery().use { rows ->
                buildMap {
                    while (rows.next()) {
                        put(rows.getString(1), TablePrefs(json.decodeFromString(strings, rows.getString(2)), json.decodeFromString(strings, rows.getString(3))))
                    }
                }
            }
        }
    }

    /**
     * Replaces the preference; empty lists go back to the default (the row is removed). A user the company has no row for saves nothing
     * (a server person has their own table), and a person that already keeps [TablePrefsRules.MaxTablesPerUser] tables cannot add another.
     * Returns false only in that last case.
     */
    fun put(tenant: Connection, userId: UUID, tableId: String, prefs: TablePrefs): Boolean = put(tenant, PrefsPrincipal.user(userId), tableId, prefs)

    fun put(tenant: Connection, principal: PrefsPrincipal, tableId: String, prefs: TablePrefs): Boolean {
        val table = table(principal)
        val id = column(principal)
        if (prefs.isEmpty) {
            tenant.prepareStatement("DELETE FROM $table WHERE $id = ? AND table_id = ?").use { delete ->
                delete.setObject(1, principal.id)
                delete.setString(2, tableId)
                delete.executeUpdate()
            }
            return true
        }
        // A company user is saved only while their row exists; a server person has none to look for.
        val exists = if (principal.kind == PrefsPrincipal.Kind.Server) "TRUE" else "EXISTS (SELECT 1 FROM application_users u WHERE u.id = ?)"
        val saved = tenant.prepareStatement(
            """
            INSERT INTO $table ($id, table_id, columns, groups, updated_at)
            SELECT ?, ?, ?::jsonb, ?::jsonb, CURRENT_TIMESTAMP
            WHERE $exists
              AND (EXISTS (SELECT 1 FROM $table p WHERE p.$id = ? AND p.table_id = ?)
                   OR (SELECT count(*) FROM $table p WHERE p.$id = ?) < ?)
            ON CONFLICT ($id, table_id) DO UPDATE SET columns = EXCLUDED.columns, groups = EXCLUDED.groups, updated_at = CURRENT_TIMESTAMP
            """.trimIndent(),
        ).use { upsert ->
            var index = 0
            upsert.setObject(++index, principal.id)
            upsert.setString(++index, tableId)
            upsert.setString(++index, json.encodeToString(strings, prefs.columns))
            upsert.setString(++index, json.encodeToString(strings, prefs.groups))
            if (principal.kind == PrefsPrincipal.Kind.User) upsert.setObject(++index, principal.id)
            upsert.setObject(++index, principal.id)
            upsert.setString(++index, tableId)
            upsert.setObject(++index, principal.id)
            upsert.setInt(++index, TablePrefsRules.MaxTablesPerUser)
            upsert.executeUpdate()
        }
        if (saved > 0) return true
        // Nothing written: either the user has no row here (accepted silently) or the limit was reached.
        if (principal.kind == PrefsPrincipal.Kind.Server) return false
        return tenant.prepareStatement("SELECT 1 FROM application_users WHERE id = ?").use { query ->
            query.setObject(1, principal.id)
            query.executeQuery().use { rows -> !rows.next() }
        }
    }
}
