package com.ideasdeveloper.bms.server.texts

import java.sql.Connection
import java.util.UUID

/**
 * What of a record must never reach the provider: [protect] (hidden whole and, when short, word by word) and [names] of the person (see TextMask). [complete] false:
 * the people of the record could not all be read (more than [MaxItems] in a list), so some name could go out unmasked: none of its texts is sent to the provider
 * (the job leaves it `fallido` and a reader sees the saved text).
 */
data class RecordValues(val protect: Collection<String>, val names: Collection<String> = emptyList(), val complete: Boolean = true) {
    companion object {
        /** The most values of one list (the owners of a lot, the people registered in an event...) a record may have to be sent to the provider. */
        const val MaxItems = 500

        /** The LIMIT of the subquery of a list: one more than [MaxItems], so [read] knows the list was cut. */
        const val Cut = MaxItems + 1

        /**
         * Reads what is masked for the records of [ids] in ONE query: [sql] selects the id first, then [nameColumns] columns with names of people (hidden word by
         * word) and then the columns of the values that are hidden whole (the code, the email, the title of the record...). A column is a text or an array of
         * texts; empty and null ones are skipped; the only parameter is the array of ids (`= ANY(?)`). A list that may be long is read with `LIMIT` [Cut]: an
         * array with more than [MaxItems] values (nulls included) leaves the record [complete] false.
         */
        fun read(tenant: Connection, sql: String, ids: Collection<UUID>, nameColumns: Int): Map<UUID, RecordValues> {
            if (ids.isEmpty()) return emptyMap()
            return tenant.prepareStatement(sql).use { query ->
                query.setArray(1, tenant.createArrayOf("uuid", ids.toTypedArray()))
                query.executeQuery().use { rows ->
                    val columns = rows.metaData.columnCount
                    buildMap {
                        while (rows.next()) {
                            var complete = true
                            val cells = (2..columns).map { column ->
                                when (val value = rows.getObject(column)) {
                                    null -> emptyList()
                                    is java.sql.Array -> (value.array as Array<*>).also { if (it.size > MaxItems) complete = false }.mapNotNull { it?.toString() }
                                    else -> listOf(value.toString())
                                }.filter { it.isNotBlank() }
                            }
                            val names = cells.take(nameColumns).flatten().distinct()
                            put(rows.getObject(1, UUID::class.java), RecordValues(protect = cells.drop(nameColumns).flatten().distinct(), names = names, complete = complete))
                        }
                    }
                }
            }
        }
    }
}

/**
 * How a module declares the free text of one kind of record (TRADUCCION_FASES_FINALES.md F-B). The table has the column `text_original` and the
 * triggers that `text_record_install` (tenant V029) creates in the migration of the module; the Core does the rest: queue, evaluation with
 * mask, saving in Spanish, original aside and what each reader sees (see [RecordTexts]).
 *
 * [columns] are TEXT columns with free text; [jsonColumn] a JSONB of own fields whose keys of free text ([jsonKeys], read once per pass) are
 * fields named `cf.<key>`. [values] gives, in ONE query for all the ids, what of each record is masked (a record missing from its answer is never sent). [onTranslated] runs inside the
 * transaction that saves a translation, with (field, before, after): the module writes its activity from it, with lengths only.
 */
class RecordTextSpec(
    val moduleId: String,
    val entity: String,
    val table: String,
    val columns: List<String>,
    val jsonColumn: String? = null,
    val jsonKeys: (Connection) -> Collection<String> = { emptyList() },
    val values: (Connection, Collection<UUID>) -> Map<UUID, RecordValues> = { _, ids -> ids.associateWith { RecordValues(emptyList()) } },
    val onTranslated: ((Connection, UUID, List<Triple<String, String, String>>) -> Unit)? = null,
) {
    init {
        require(Identifier.matches(moduleId) && moduleId.length <= 63) { "Invalid module id" }
        require(Identifier.matches(entity) && entity.length <= 32) { "Invalid entity" }
        require(Identifier.matches(table)) { "Invalid table" }
        require(columns.isNotEmpty() || jsonColumn != null) { "A spec needs a column of text" }
        require(columns.all { Identifier.matches(it) } && columns.distinct().size == columns.size) { "Invalid columns" }
        require(jsonColumn == null || Identifier.matches(jsonColumn)) { "Invalid JSON column" }
    }

    companion object {
        /** Prefix of the fields that are keys of [jsonColumn] ("cf.nota"). */
        const val JsonPrefix = "cf."

        // The same rule of the identifiers that the SQL of the queue and of the job builds into its statements: never data.
        private val Identifier = Regex("^[a-z][a-z0-9_]{0,62}$")
    }
}
