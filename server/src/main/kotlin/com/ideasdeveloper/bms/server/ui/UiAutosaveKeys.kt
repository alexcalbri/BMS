package com.ideasdeveloper.bms.server.ui

import java.sql.Connection
import java.time.Duration
import java.util.UUID

/** What [UiAutosaveKeys.claim] decided for a creation request that carries a `_draftKey`. */
sealed interface UiDraftClaim {
    /** Nobody created it yet: create the record, then [UiAutosaveKeys.complete] (or [UiAutosaveKeys.release] if it was not created). */
    data object New : UiDraftClaim

    /** It was already created (a retry): treat the request as an edit of [recordId] with no `_base`. */
    data class Existing(val recordId: String) : UiDraftClaim

    /** Another request is creating it right now (HTTP 423). */
    data object Busy : UiDraftClaim

    /** The key belongs to another user or module (HTTP 409). */
    data object Taken : UiDraftClaim
}

/**
 * The keys that make the creation of a record by the automatic save idempotent (tenant V026, ui_autosave_keys; Core 0.22.0). Every call runs in
 * autocommit on the connection it gets, outside the transaction of the module: a claim must be visible to the next request at once, and the primary
 * key of the table is what stops two simultaneous requests with the same key from creating two records.
 */
object UiAutosaveKeys {
    val Ttl: Duration = Duration.ofHours(24)
    val Abandoned: Duration = Duration.ofMinutes(2)

    fun claim(tenant: Connection, draftKey: UUID, moduleId: String, actorKey: String): UiDraftClaim {
        check(tenant.autoCommit) { "UiAutosaveKeys needs a connection in autocommit (outside the module's transaction)" }
        tenant.prepareStatement("DELETE FROM ui_autosave_keys WHERE created_at < CURRENT_TIMESTAMP - make_interval(secs => ?)").use { purge ->
            purge.setDouble(1, Ttl.seconds.toDouble())
            purge.executeUpdate()
        }
        // The row can be purged between the insert and the read (a key older than the Ttl being retried): one more round settles it.
        repeat(3) {
            val inserted = tenant.prepareStatement(
                "INSERT INTO ui_autosave_keys (draft_key, module_id, actor_key) VALUES (?, ?, ?) ON CONFLICT (draft_key) DO NOTHING",
            ).use { insert ->
                insert.setObject(1, draftKey)
                insert.setString(2, moduleId)
                insert.setString(3, actorKey)
                insert.executeUpdate()
            }
            if (inserted == 1) return UiDraftClaim.New
            val row = tenant.prepareStatement("SELECT module_id, actor_key, record_id FROM ui_autosave_keys WHERE draft_key = ?").use { select ->
                select.setObject(1, draftKey)
                select.executeQuery().use { rows -> if (rows.next()) Triple(rows.getString(1), rows.getString(2), rows.getString(3)) else null }
            } ?: return@repeat
            if (row.first != moduleId || row.second != actorKey) return UiDraftClaim.Taken
            row.third?.let { return UiDraftClaim.Existing(it) }
            // Still being created: only a creation abandoned for longer than [Abandoned] (the process died) can be taken over, and only by one request.
            val taken = tenant.prepareStatement(
                "UPDATE ui_autosave_keys SET created_at = CURRENT_TIMESTAMP WHERE draft_key = ? AND record_id IS NULL AND created_at < CURRENT_TIMESTAMP - make_interval(secs => ?)",
            ).use { update ->
                update.setObject(1, draftKey)
                update.setDouble(2, Abandoned.seconds.toDouble())
                update.executeUpdate()
            }
            return if (taken == 1) UiDraftClaim.New else UiDraftClaim.Busy
        }
        return UiDraftClaim.Busy
    }

    /** The record [draftKey] made: from now on a retry gets [UiDraftClaim.Existing]. */
    fun complete(tenant: Connection, draftKey: UUID, recordId: String) {
        tenant.prepareStatement("UPDATE ui_autosave_keys SET record_id = ? WHERE draft_key = ?").use { update ->
            update.setString(1, recordId)
            update.setObject(2, draftKey)
            update.executeUpdate()
        }
    }

    /** The creation failed (validation, error): the key is free again, so the next attempt creates. Never removes a key that already made a record. */
    fun release(tenant: Connection, draftKey: UUID) {
        tenant.prepareStatement("DELETE FROM ui_autosave_keys WHERE draft_key = ? AND record_id IS NULL").use { delete ->
            delete.setObject(1, draftKey)
            delete.executeUpdate()
        }
    }
}
