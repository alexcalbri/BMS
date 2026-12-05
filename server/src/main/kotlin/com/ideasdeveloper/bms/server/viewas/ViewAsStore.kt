package com.ideasdeveloper.bms.server.viewas

import java.sql.Connection
import java.time.OffsetDateTime
import java.util.UUID
import javax.sql.DataSource

/** The central record of one observation (control V021, view_as_sessions). */
data class ViewAsRecord(
    val tokenHash: String,
    val companyCode: String,
    // The company user that observes, or the central id of the server person.
    val viewerUserId: UUID,
    val targetUserId: UUID,
    val parentTokenHash: String,
    // "company": the session it came from is a session of the company; "server": a server session.
    val parentScope: String,
    // user | business_owner | server_owner | server_admin
    val realKind: String,
    val realUserId: UUID,
    val createdAt: OffsetDateTime,
    val expiresAt: OffsetDateTime,
    val endedAt: OffsetDateTime? = null,
    val endReason: String? = null,
) {
    val byServerPerson: Boolean get() = realKind == "server_owner" || realKind == "server_admin"

    companion object {
        const val ParentCompany = "company"
        const val ParentServer = "server"
        const val Exit = "exit"
        const val Expired = "expired"
        const val Revoked = "revoked"
        const val Refused = "refused"
    }
}

/**
 * Reads and writes view_as_sessions. A row is created before the token reaches anyone and is the authority the guard consults on every
 * request; it is never deleted while its session can be used (rows are pruned a day after they expired).
 */
class ViewAsStore(private val central: DataSource) {
    fun insert(connection: Connection, record: ViewAsRecord) {
        connection.prepareStatement(
            """
            INSERT INTO view_as_sessions (token_hash, company_code, viewer_user_id, target_user_id, parent_token_hash, parent_scope,
                                          real_kind, real_user_id, expires_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { insert ->
            insert.setString(1, record.tokenHash)
            insert.setString(2, record.companyCode)
            insert.setObject(3, record.viewerUserId)
            insert.setObject(4, record.targetUserId)
            insert.setString(5, record.parentTokenHash)
            insert.setString(6, record.parentScope)
            insert.setString(7, record.realKind)
            insert.setObject(8, record.realUserId)
            insert.setObject(9, record.expiresAt)
            insert.executeUpdate()
        }
    }

    /** Deletes the rows that expired more than a day ago AND were closed (an open one is closed by the job first, so its end is logged). */
    fun prune(connection: Connection) {
        connection.prepareStatement("DELETE FROM view_as_sessions WHERE expires_at <= CURRENT_TIMESTAMP - INTERVAL '1 day' AND ended_at IS NOT NULL").use { it.executeUpdate() }
    }

    /** Observations that expired and were never closed (the app was closed, or nobody asked again): the ones the periodic job closes. */
    fun expiredOpen(limit: Int): List<ViewAsRecord> = central.connection.use { connection ->
        connection.prepareStatement("SELECT token_hash FROM view_as_sessions WHERE ended_at IS NULL AND expires_at <= CURRENT_TIMESTAMP ORDER BY expires_at LIMIT ?").use { query ->
            query.setInt(1, limit)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }.mapNotNull(::find)

    fun find(tokenHash: String): ViewAsRecord? = central.connection.use { connection ->
        connection.prepareStatement(
            """
            SELECT token_hash, company_code, viewer_user_id, target_user_id, parent_token_hash, parent_scope, real_kind, real_user_id,
                   created_at, expires_at, ended_at, end_reason
            FROM view_as_sessions WHERE token_hash = ?
            """.trimIndent()
        ).use { query ->
            query.setString(1, tokenHash)
            query.executeQuery().use { rows ->
                if (!rows.next()) null else ViewAsRecord(
                    rows.getString(1), rows.getString(2), rows.getObject(3, UUID::class.java), rows.getObject(4, UUID::class.java),
                    rows.getString(5), rows.getString(6), rows.getString(7), rows.getObject(8, UUID::class.java),
                    rows.getObject(9, OffsetDateTime::class.java), rows.getObject(10, OffsetDateTime::class.java),
                    rows.getObject(11, OffsetDateTime::class.java), rows.getString(12),
                )
            }
        }
    }

    /** Ends the observation; true only for the call that ended it (so its row of the log is written once). */
    fun end(tokenHash: String, reason: String): Boolean = central.connection.use { connection ->
        connection.prepareStatement("UPDATE view_as_sessions SET ended_at = CURRENT_TIMESTAMP, end_reason = ? WHERE token_hash = ? AND ended_at IS NULL").use { update ->
            update.setString(1, reason)
            update.setString(2, tokenHash)
            update.executeUpdate() == 1
        }
    }

    /** Observations still open that came from the session [parentTokenHash]. */
    fun openChildrenOf(parentTokenHash: String): List<ViewAsRecord> = openWhere("parent_token_hash = ?", parentTokenHash)

    /** Observations still open of the person [realUserId] (a server person who was deactivated, for example). */
    fun openOf(realUserId: UUID): List<ViewAsRecord> = openWhere("real_user_id = ?::uuid", realUserId.toString())

    private fun openWhere(condition: String, value: String): List<ViewAsRecord> = central.connection.use { connection ->
        connection.prepareStatement("SELECT token_hash FROM view_as_sessions WHERE ended_at IS NULL AND expires_at > CURRENT_TIMESTAMP AND $condition").use { query ->
            query.setString(1, value)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }.mapNotNull(::find)
}
