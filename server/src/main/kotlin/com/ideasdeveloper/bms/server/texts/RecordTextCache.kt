package com.ideasdeveloper.bms.server.texts

import com.ideasdeveloper.bms.server.i18n.TextOriginals
import java.sql.Connection
import java.util.UUID

/**
 * The translation a reader sees of the saved Spanish of a record, one row per record, field and language (`text_record_cache`, tenant V029).
 * It is never shared between records (an answer of the provider is never reused for another record). A row says which text it translated
 * ([source hash][RecordTextCache.read]): when the text changes the row is simply not valid any more and the old ones expire by [purge].
 */
internal object RecordTextCache {
    /** Rows deleted per statement of [purge]: a bounded unit of work, repeated until nothing is left. */
    const val PurgeBatch = 5000

    /** Largest translation the table accepts (the CHECK of V029). */
    const val MaxLength = 20_000

    /** (record, field) -> (hash of the text that was translated, translation), one query for all of [ids] and [fields]. */
    fun read(tenant: Connection, spec: RecordTextSpec, ids: Collection<UUID>, fields: Collection<String>, language: String): Map<Pair<UUID, String>, Pair<String, String>> {
        if (ids.isEmpty() || fields.isEmpty()) return emptyMap()
        return tenant.prepareStatement(
            """
            SELECT record_id, field, source_hash, translated_text FROM text_record_cache
            WHERE module_id = ? AND entity = ? AND record_id = ANY(?) AND field = ANY(?) AND language = ?
            """.trimIndent()
        ).use { query ->
            query.setString(1, spec.moduleId)
            query.setString(2, spec.entity)
            query.setArray(3, tenant.createArrayOf("uuid", ids.toTypedArray()))
            query.setArray(4, tenant.createArrayOf("text", fields.toTypedArray()))
            query.setString(5, language)
            query.executeQuery().use { rows ->
                buildMap { while (rows.next()) put(rows.getObject(1, UUID::class.java) to rows.getString(2), rows.getString(3) to rows.getString(4)) }
            }
        }
    }

    /** Saves (or replaces) the translation of one field; false when it does not fit the table (it is then simply not cached). */
    fun save(tenant: Connection, spec: RecordTextSpec, id: UUID, field: String, language: String, hash: String, text: String): Boolean {
        if (text.length > MaxLength || field.length > 80) return false
        tenant.prepareStatement(
            """
            INSERT INTO text_record_cache (module_id, entity, record_id, field, language, source_hash, translated_text, used_on)
            VALUES (?, ?, ?, ?, ?, ?, ?, CURRENT_DATE)
            ON CONFLICT (module_id, entity, record_id, field, language)
            DO UPDATE SET source_hash = EXCLUDED.source_hash, translated_text = EXCLUDED.translated_text, used_on = CURRENT_DATE
            """.trimIndent()
        ).use { upsert ->
            upsert.setString(1, spec.moduleId)
            upsert.setString(2, spec.entity)
            upsert.setObject(3, id)
            upsert.setString(4, field)
            upsert.setString(5, language)
            upsert.setString(6, hash)
            upsert.setString(7, text)
            upsert.executeUpdate()
        }
        return true
    }

    /**
     * [save] only while record [id] still exists and its [field] still holds [source] (the text that was translated): the row of the record is locked
     * (FOR SHARE) in the same transaction, so a change or a delete that comes meanwhile waits and its trigger then forgets what was saved. False when nothing was saved.
     */
    fun saveIfCurrent(tenant: Connection, spec: RecordTextSpec, id: UUID, field: String, language: String, source: String, text: String): Boolean {
        val column = when {
            field in spec.columns -> field
            spec.jsonColumn != null && field.startsWith(RecordTextSpec.JsonPrefix) -> "${spec.jsonColumn} ->> ?"
            else -> return false
        }
        return RecordTextQueue.transaction(tenant) {
            val current = tenant.prepareStatement("SELECT $column FROM ${spec.table} WHERE id = ? FOR SHARE").use { query ->
                var index = 1
                if (field !in spec.columns) query.setString(index++, field.removePrefix(RecordTextSpec.JsonPrefix))
                query.setObject(index, id)
                query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
            }
            current == source && save(tenant, spec, id, field, language, TextOriginals.hash(source), text)
        }
    }

    /** Deletes the translations of [fields] of record [id] in every language (their text was written again). */
    fun forget(tenant: Connection, spec: RecordTextSpec, id: UUID, fields: Collection<String>) {
        if (fields.isEmpty()) return
        tenant.prepareStatement("DELETE FROM text_record_cache WHERE module_id = ? AND entity = ? AND record_id = ? AND field = ANY(?)").use { delete ->
            delete.setString(1, spec.moduleId)
            delete.setString(2, spec.entity)
            delete.setObject(3, id)
            delete.setArray(4, tenant.createArrayOf("text", fields.toTypedArray()))
            delete.executeUpdate()
        }
    }

    /** Marks the record as opened today: at most one write a day per record (the rows already of today are not touched). */
    fun touch(tenant: Connection, spec: RecordTextSpec, id: UUID) {
        tenant.prepareStatement(
            "UPDATE text_record_cache SET used_on = CURRENT_DATE WHERE module_id = ? AND entity = ? AND record_id = ? AND used_on < CURRENT_DATE"
        ).use { update ->
            update.setString(1, spec.moduleId)
            update.setString(2, spec.entity)
            update.setObject(3, id)
            update.executeUpdate()
        }
    }

    /** Deletes what was not used for [days] days, in batches of [PurgeBatch] (index `text_record_cache_used_idx`); the number of rows deleted. */
    fun purge(tenant: Connection, days: Int = 30): Int {
        var total = 0
        while (true) {
            val deleted = tenant.prepareStatement(
                "DELETE FROM text_record_cache WHERE ctid IN (SELECT ctid FROM text_record_cache WHERE used_on < CURRENT_DATE - ? LIMIT $PurgeBatch)"
            ).use { delete ->
                delete.setInt(1, days)
                delete.executeUpdate()
            }
            total += deleted
            if (deleted < PurgeBatch) return total
        }
    }
}
