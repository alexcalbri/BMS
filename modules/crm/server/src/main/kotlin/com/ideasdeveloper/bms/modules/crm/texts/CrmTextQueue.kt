package com.ideasdeveloper.bms.modules.crm.texts

import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.server.i18n.TextOriginal
import com.ideasdeveloper.bms.server.i18n.TextOriginals
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/** A lead to evaluate. [version] is that of the queue row at the moment of the claim (0 for the old leads of the backfill, which have no row). */
data class CrmTextClaim(val id: UUID, val version: Long, val attempts: Int)

/** The queue of leads whose free text must be evaluated (crm_text_queue, V030) and the `text_original` of the leads. */
object CrmTextQueue {
    /** Minutes a claimed row stays reserved: another run (or another server) does not take it meanwhile. */
    const val LeaseMinutes = 10

    /** Takes up to [limit] due leads and reserves them [LeaseMinutes]; rows locked by another run are skipped. */
    fun claim(tenant: Connection, limit: Int): List<CrmTextClaim> = CrmRepository.transaction(tenant) {
        val claims = tenant.prepareStatement(
            """
            SELECT record_id, version, attempts FROM crm_text_queue
            WHERE entity = 'lead' AND due_at <= CURRENT_TIMESTAMP ORDER BY due_at LIMIT ? FOR UPDATE SKIP LOCKED
            """.trimIndent()
        ).use { query ->
            query.setInt(1, limit)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(CrmTextClaim(rows.getObject(1, UUID::class.java), rows.getLong(2), rows.getInt(3))) } }
        }
        if (claims.isNotEmpty()) {
            tenant.prepareStatement("UPDATE crm_text_queue SET due_at = CURRENT_TIMESTAMP + (? * INTERVAL '1 minute') WHERE entity = 'lead' AND record_id = ANY(?)").use { lease ->
                lease.setInt(1, LeaseMinutes)
                lease.setArray(2, tenant.createArrayOf("uuid", claims.map { it.id }.toTypedArray()))
                lease.executeUpdate()
            }
        }
        claims
    }

    /**
     * A page of the backfill: the leads to evaluate and the position to continue from ([end] when nothing older is left; [over] when the
     * backfill had already finished, so there is nothing to move).
     */
    class Backfill(val ids: List<UUID>, val lastAt: Instant?, val lastId: UUID?, val end: Boolean, val over: Boolean = false) {
        /** Whether [advanceBackfill] has something to write. */
        val moves: Boolean get() = !over && (ids.isNotEmpty() || end)
    }

    /**
     * Leads of before V030 that were never evaluated and have text, the most recent first, from the cursor of crm_settings on (index
     * crm_leads_created_idx). Nothing once the cursor reached the end ([finishBackfill]). The cursor only moves with [advanceBackfill],
     * after the page was settled: a run cut in the middle does not skip leads (they got a queue row) and a crash repeats the page.
     */
    fun backfill(tenant: Connection, limit: Int): Backfill {
        val cursor = tenant.prepareStatement("SELECT text_backfill_done, text_backfill_at, text_backfill_id FROM crm_settings WHERE id = 1").use { query ->
            query.executeQuery().use { rows -> if (rows.next()) Triple(rows.getBoolean(1), rows.getTimestamp(2)?.toInstant(), rows.getObject(3, UUID::class.java)) else null }
        } ?: return Backfill(emptyList(), null, null, end = true, over = true)
        if (cursor.first) return Backfill(emptyList(), null, null, end = true, over = true)
        val after = cursor.second != null && cursor.third != null
        val sql = """
            SELECT l.id, l.created_at FROM crm_leads l
            WHERE ${if (after) "(l.created_at, l.id) < (?, ?) AND" else ""} l.text_original = '{}'::jsonb
            AND (btrim(l.message, E' \t\r\n\f\x0B') <> '' OR btrim(l.details, E' \t\r\n\f\x0B') <> '')
            AND NOT EXISTS (SELECT 1 FROM crm_text_queue q WHERE q.entity = 'lead' AND q.record_id = l.id)
            ORDER BY l.created_at DESC, l.id DESC LIMIT ?
        """.trimIndent()
        return tenant.prepareStatement(sql).use { query ->
            var index = 1
            if (after) {
                query.setTimestamp(index++, Timestamp.from(cursor.second))
                query.setObject(index++, cursor.third)
            }
            query.setInt(index, limit)
            query.executeQuery().use { rows ->
                val ids = ArrayList<UUID>()
                var lastAt: Instant? = null
                while (rows.next()) {
                    ids += rows.getObject(1, UUID::class.java)
                    lastAt = rows.getTimestamp(2).toInstant()
                }
                Backfill(ids, lastAt, ids.lastOrNull(), ids.size < limit)
            }
        }
    }

    /** Moves the cursor of the backfill past [page]; when the page was the last one, the backfill is over for good. */
    fun advanceBackfill(tenant: Connection, page: Backfill) {
        if (!page.moves) return
        if (page.end) {
            tenant.prepareStatement("UPDATE crm_settings SET text_backfill_done = TRUE WHERE id = 1").use { it.executeUpdate() }
            return
        }
        tenant.prepareStatement("UPDATE crm_settings SET text_backfill_at = ?, text_backfill_id = ? WHERE id = 1").use { update ->
            update.setTimestamp(1, Timestamp.from(page.lastAt))
            update.setObject(2, page.lastId)
            update.executeUpdate()
        }
    }

    /** Asks the job to queue again, once, the leads left without translator (a translator was just saved in the settings). */
    fun requestRequeue(tenant: Connection) {
        tenant.prepareStatement("UPDATE crm_settings SET text_requeue = TRUE WHERE id = 1").use { it.executeUpdate() }
    }

    /**
     * When [requestRequeue] was asked: queues up to [limit] leads with a field `sin_traductor` that have no queue row; if there is room left,
     * also leads with a field `fallido` (a different translator or a topped-up account may now handle them), once per request: the request
     * is done when the `sin_traductor` ones fit and the `fallido` ones were swept. Returns how many were queued. Without the request it
     * reads one row of crm_settings and nothing else.
     */
    fun requeueNoTranslator(tenant: Connection, limit: Int): Int {
        val asked = tenant.prepareStatement("SELECT text_requeue FROM crm_settings WHERE id = 1").use { query ->
            query.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
        }
        if (!asked) return 0
        fun queue(state: String, max: Int): Int = tenant.prepareStatement(
            """
            INSERT INTO crm_text_queue (entity, record_id, due_at)
            SELECT 'lead', l.id, CURRENT_TIMESTAMP FROM crm_leads l
            WHERE (l.text_original->'message'->>'s' = '$state' OR l.text_original->'details'->>'s' = '$state')
            AND NOT EXISTS (SELECT 1 FROM crm_text_queue q WHERE q.entity = 'lead' AND q.record_id = l.id)
            LIMIT ?
            ON CONFLICT DO NOTHING
            """.trimIndent()
        ).use { insert ->
            insert.setInt(1, max)
            insert.executeUpdate()
        }
        val queued = queue("sin_traductor", limit)
        if (queued >= limit) return queued
        // The `fallido` ones are swept once: they can fail again for good, so the request ends here whatever is left.
        val failed = queue("fallido", limit - queued)
        tenant.prepareStatement("UPDATE crm_settings SET text_requeue = FALSE WHERE id = 1").use { it.executeUpdate() }
        return queued + failed
    }

    /** Removes the row only if nobody changed the text since it was read ([version]); the old leads of the backfill have no row. */
    fun done(tenant: Connection, id: UUID, version: Long) {
        tenant.prepareStatement("DELETE FROM crm_text_queue WHERE entity = 'lead' AND record_id = ? AND version = ?").use { delete ->
            delete.setObject(1, id)
            delete.setLong(2, version)
            delete.executeUpdate()
        }
    }

    /**
     * Leaves the lead for [at] with [attempts] tries and a short [error] (a state or a fixed phrase, never text of the client). Only if
     * [version] is still the one read; a lead of the backfill (version 0) gets its row now, unless a person already queued it.
     */
    fun reschedule(tenant: Connection, id: UUID, version: Long, at: Instant, attempts: Int, error: String) {
        val sql = if (version == 0L) {
            "INSERT INTO crm_text_queue (entity, record_id, due_at, attempts, last_error) VALUES ('lead', ?, ?, ?, ?) ON CONFLICT DO NOTHING"
        } else {
            "UPDATE crm_text_queue SET due_at = ?, attempts = ?, last_error = ? WHERE entity = 'lead' AND record_id = ? AND version = ?"
        }
        tenant.prepareStatement(sql).use { update ->
            if (version == 0L) {
                update.setObject(1, id)
                update.setTimestamp(2, Timestamp.from(at))
                update.setInt(3, attempts)
                update.setString(4, error.take(300))
            } else {
                update.setTimestamp(1, Timestamp.from(at))
                update.setInt(2, attempts)
                update.setString(3, error.take(300))
                update.setObject(4, id)
                update.setLong(5, version)
            }
            update.executeUpdate()
        }
    }

    /** The `text_original` of a lead by field ("message", "details"); empty when it has none or the lead does not exist. */
    fun originals(tenant: Connection, leadId: UUID): Map<String, TextOriginal> = tenant.prepareStatement("SELECT text_original::text FROM crm_leads WHERE id = ?").use { query ->
        query.setObject(1, leadId)
        query.executeQuery().use { rows -> if (rows.next()) TextOriginals.decode(rows.getString(1)) else emptyMap() }
    }
}
