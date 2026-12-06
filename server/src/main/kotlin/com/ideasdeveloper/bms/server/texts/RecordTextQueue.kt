package com.ideasdeveloper.bms.server.texts

import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * A record to evaluate. [version] is that of the queue row at the moment of the claim; [fields] the fields a person changed (`body`, `cf.nota`), the only
 * ones the job evaluates, or null for all of them (the record was opened).
 */
internal class RecordClaim(val id: UUID, val version: Long, val attempts: Int, val fields: Set<String>? = null)

/** The common queue of the records whose free text must be evaluated (`text_record_queue`, tenant V029); the rows of each module are its own. */
internal object RecordTextQueue {
    /** Minutes a claimed row stays reserved: another run (or another server) does not take it meanwhile. */
    const val LeaseMinutes = 10

    /** The modules with something due, in ONE read: a company with nothing due costs this query and nothing else. */
    fun dueModules(tenant: Connection): Set<String> =
        tenant.prepareStatement("SELECT DISTINCT module_id FROM text_record_queue WHERE due_at <= CURRENT_TIMESTAMP").use { query ->
            query.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
        }

    /** Takes up to [limit] due records of [spec] and reserves them [LeaseMinutes]; rows locked by another run are skipped. */
    fun claim(tenant: Connection, spec: RecordTextSpec, limit: Int): List<RecordClaim> = transaction(tenant) {
        val claims = tenant.prepareStatement(
            """
            SELECT record_id, version, attempts, fields FROM text_record_queue
            WHERE module_id = ? AND entity = ? AND due_at <= CURRENT_TIMESTAMP ORDER BY due_at LIMIT ? FOR UPDATE SKIP LOCKED
            """.trimIndent()
        ).use { query ->
            query.setString(1, spec.moduleId)
            query.setString(2, spec.entity)
            query.setInt(3, limit)
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        val fields = rows.getArray(4)?.let { array -> (array.array as Array<*>).mapNotNull { it?.toString() }.toSet() }
                        add(RecordClaim(rows.getObject(1, UUID::class.java), rows.getLong(2), rows.getInt(3), fields))
                    }
                }
            }
        }
        if (claims.isNotEmpty()) {
            tenant.prepareStatement(
                "UPDATE text_record_queue SET due_at = CURRENT_TIMESTAMP + (? * INTERVAL '1 minute') WHERE module_id = ? AND entity = ? AND record_id = ANY(?)"
            ).use { lease ->
                lease.setInt(1, LeaseMinutes)
                lease.setString(2, spec.moduleId)
                lease.setString(3, spec.entity)
                lease.setArray(4, tenant.createArrayOf("uuid", claims.map { it.id }.toTypedArray()))
                lease.executeUpdate()
            }
        }
        claims
    }

    /** Removes the row only if nobody changed the text since it was read ([version]). */
    fun done(tenant: Connection, spec: RecordTextSpec, id: UUID, version: Long) {
        tenant.prepareStatement("DELETE FROM text_record_queue WHERE module_id = ? AND entity = ? AND record_id = ? AND version = ?").use { delete ->
            delete.setString(1, spec.moduleId)
            delete.setString(2, spec.entity)
            delete.setObject(3, id)
            delete.setLong(4, version)
            delete.executeUpdate()
        }
    }

    /** [done] for every one of [claims] in ONE statement (each row only if its version is still the one claimed). */
    fun doneAll(tenant: Connection, spec: RecordTextSpec, claims: Collection<RecordClaim>) {
        if (claims.isEmpty()) return
        tenant.prepareStatement(
            "DELETE FROM text_record_queue q USING unnest(?::uuid[], ?::bigint[]) AS c(id, version) " +
                "WHERE q.module_id = ? AND q.entity = ? AND q.record_id = c.id AND q.version = c.version"
        ).use { delete ->
            delete.setArray(1, tenant.createArrayOf("uuid", claims.map { it.id }.toTypedArray()))
            delete.setArray(2, tenant.createArrayOf("bigint", claims.map { it.version }.toTypedArray()))
            delete.setString(3, spec.moduleId)
            delete.setString(4, spec.entity)
            delete.executeUpdate()
        }
    }

    /** Leaves the record for [at] with [attempts] tries and a short [error] (a state or a fixed phrase, never text of the client); only if [version] is still the one read. */
    fun reschedule(tenant: Connection, spec: RecordTextSpec, id: UUID, version: Long, at: Instant, attempts: Int, error: String) {
        tenant.prepareStatement(
            "UPDATE text_record_queue SET due_at = ?, attempts = ?, last_error = ? WHERE module_id = ? AND entity = ? AND record_id = ? AND version = ?"
        ).use { update ->
            update.setTimestamp(1, Timestamp.from(at))
            update.setInt(2, attempts)
            update.setString(3, error.take(300))
            update.setString(4, spec.moduleId)
            update.setString(5, spec.entity)
            update.setObject(6, id)
            update.setLong(7, version)
            update.executeUpdate()
        }
    }

    /**
     * Queues the records [ids] that someone opened ahead of the rest (an hour in the past), in one statement, for ALL their fields. A row that already
     * exists (a person's change, a record waiting for its quota) keeps its time; if it only had the fields a person changed it now has all of them (and a
     * new version, so a run that holds the old claim does not delete it).
     */
    fun enqueueOpened(tenant: Connection, spec: RecordTextSpec, ids: Collection<UUID>) {
        if (ids.isEmpty()) return
        tenant.prepareStatement(
            """
            INSERT INTO text_record_queue (module_id, entity, record_id, due_at)
            SELECT ?, ?, unnest(?::uuid[]), CURRENT_TIMESTAMP - INTERVAL '1 hour'
            ON CONFLICT (module_id, entity, record_id) DO UPDATE SET fields = NULL, version = text_record_queue.version + 1
            WHERE text_record_queue.fields IS NOT NULL
            """.trimIndent()
        ).use { insert ->
            insert.setString(1, spec.moduleId)
            insert.setString(2, spec.entity)
            insert.setArray(3, tenant.createArrayOf("uuid", ids.toTypedArray()))
            insert.executeUpdate()
        }
    }

    internal fun <T> transaction(tenant: Connection, block: () -> T): T {
        val previous = tenant.autoCommit
        tenant.autoCommit = false
        try {
            val result = block()
            tenant.commit()
            return result
        } catch (failure: Exception) {
            tenant.rollback()
            throw failure
        } finally {
            tenant.autoCommit = previous
        }
    }
}
