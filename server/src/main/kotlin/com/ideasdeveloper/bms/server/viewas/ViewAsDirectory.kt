package com.ideasdeveloper.bms.server.viewas

import java.sql.Connection
import java.time.OffsetDateTime
import java.util.UUID
import javax.sql.DataSource

/** What a session row says (a company's or the server's application_sessions). */
internal data class SessionFacts(
    val userId: UUID,
    val expiresAt: OffsetDateTime,
    val revoked: Boolean,
    val viewAsBy: UUID?,
    val viewAsParent: String?,
    val userActive: Boolean,
)

/** Live reads of a company database that the rules of "ver como" need: users, their permissions and sessions. Nothing is written here. */
internal class ViewAsDirectory(private val source: DataSource) {
    fun person(id: UUID): ViewAsPerson? = source.connection.use { person(it, id) }

    fun person(connection: Connection, id: UUID): ViewAsPerson? {
        val base = connection.prepareStatement(
            """
            SELECT users.is_active, EXISTS (SELECT 1 FROM business_owner owner WHERE owner.user_id = users.id),
                   COALESCE(NULLIF(users.display_name, ''), users.postgres_role), users.postgres_role
            FROM application_users users WHERE users.id = ?
            """.trimIndent()
        ).use { query ->
            query.setObject(1, id)
            query.executeQuery().use { rows -> if (rows.next()) arrayOf(rows.getBoolean(1), rows.getBoolean(2), rows.getString(3), rows.getString(4)) else null }
        } ?: return null
        val granted = connection.prepareStatement("SELECT permission_id FROM application_user_permissions WHERE user_id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
        }
        return ViewAsPerson(id, base[0] as Boolean, base[1] as Boolean, base[2] as String, base[3] as String, granted)
    }

    /** Every active user, the business owner included (the rules decide who may see them), with their permissions: the candidates of the list of targets. */
    fun candidates(): List<ViewAsPerson> = source.connection.use { connection ->
        val granted = connection.prepareStatement("SELECT user_id, permission_id FROM application_user_permissions").use { query ->
            query.executeQuery().use { rows ->
                val byUser = mutableMapOf<UUID, MutableSet<String>>()
                while (rows.next()) byUser.getOrPut(rows.getObject(1, UUID::class.java)) { mutableSetOf() }.add(rows.getString(2))
                byUser
            }
        }
        connection.prepareStatement(
            """
            SELECT users.id, COALESCE(NULLIF(users.display_name, ''), users.postgres_role), users.postgres_role,
                   EXISTS (SELECT 1 FROM business_owner owner WHERE owner.user_id = users.id)
            FROM application_users users
            WHERE users.is_active
            ORDER BY 2, 3
            """.trimIndent()
        ).use { query ->
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        val id = rows.getObject(1, UUID::class.java)
                        add(ViewAsPerson(id, true, rows.getBoolean(4), rows.getString(2), rows.getString(3), granted[id].orEmpty()))
                    }
                }
            }
        }
    }

    /** The session [tokenHash] with the marks of an observation (tenant V025). */
    fun session(tokenHash: String): SessionFacts? = source.connection.use { connection ->
        connection.prepareStatement(
            """
            SELECT sessions.user_id, sessions.expires_at, sessions.revoked_at IS NOT NULL, sessions.view_as_by, sessions.view_as_parent, users.is_active
            FROM application_sessions sessions JOIN application_users users ON users.id = sessions.user_id
            WHERE sessions.token_hash = ?
            """.trimIndent()
        ).use { query ->
            query.setString(1, tokenHash)
            query.executeQuery().use { rows ->
                if (!rows.next()) null else SessionFacts(
                    rows.getObject(1, UUID::class.java), rows.getObject(2, OffsetDateTime::class.java), rows.getBoolean(3),
                    rows.getObject(4, UUID::class.java), rows.getString(5), rows.getBoolean(6),
                )
            }
        }
    }

    /** A session as any database has it (the session an observation came from; also usable on the control database). */
    fun plainSession(tokenHash: String): SessionFacts? = source.connection.use { connection ->
        connection.prepareStatement(
            """
            SELECT sessions.user_id, sessions.expires_at, sessions.revoked_at IS NOT NULL, users.is_active
            FROM application_sessions sessions JOIN application_users users ON users.id = sessions.user_id
            WHERE sessions.token_hash = ?
            """.trimIndent()
        ).use { query ->
            query.setString(1, tokenHash)
            query.executeQuery().use { rows ->
                if (!rows.next()) null else SessionFacts(
                    rows.getObject(1, UUID::class.java), rows.getObject(2, OffsetDateTime::class.java), rows.getBoolean(3), null, null, rows.getBoolean(4),
                )
            }
        }
    }

    /** Marks the new session [tokenHash] as an observation and shortens it to [expiresAt]; false when no row changed. */
    fun mark(tokenHash: String, viewerId: UUID, parentHash: String, expiresAt: OffsetDateTime): Boolean = source.connection.use { connection ->
        connection.prepareStatement(
            """
            UPDATE application_sessions SET view_as_by = ?, view_as_parent = ?, expires_at = LEAST(expires_at, ?)
            WHERE token_hash = ? AND revoked_at IS NULL AND view_as_by IS NULL
            """.trimIndent()
        ).use { update ->
            update.setObject(1, viewerId)
            update.setString(2, parentHash)
            update.setObject(3, expiresAt)
            update.setString(4, tokenHash)
            update.executeUpdate() == 1
        }
    }

    companion object {
        /** The mark of the session [tokenHash] (tenant V025): who observes and the hash of the session it came from, or null when it is no observation. */
        fun markOf(connection: Connection, tokenHash: String): Pair<UUID, String>? = connection.prepareStatement(
            "SELECT to_jsonb(s)->>'view_as_by', to_jsonb(s)->>'view_as_parent' FROM application_sessions s WHERE token_hash = ? AND to_jsonb(s)->>'view_as_by' IS NOT NULL"
        ).use { query ->
            query.setString(1, tokenHash)
            query.executeQuery().use { rows -> if (rows.next()) UUID.fromString(rows.getString(1)) to rows.getString(2) else null }
        }
    }
}
