package com.ideasdeveloper.bms.server.modules

import java.sql.Connection
import java.sql.Types

/**
 * A table whose rows are copied as they are to a duplicated company, except the [reset] columns,
 * which get the given value (null, a default text...). The copy replaces the rows the module's
 * migrations seeded in the new company.
 *
 * With [copyOnly], only those columns are copied: every other column takes its default in the new company (a module
 * that must not hand a secret over lists what it owns instead of what to blank, so a column added by someone else,
 * for instance by an extension, is never copied by accident). [reset] columns are still reset, and may also be listed there.
 */
data class SettingsTable(val name: String, val reset: Map<String, Any?> = emptyMap(), val copyOnly: Set<String>? = null) {
    // The shapes packages compiled before copyOnly call (CRM_EXTENSION_API.md 2.5): kept for them, hidden from new code.
    @Deprecated("Kept for packages compiled before copyOnly existed.", level = DeprecationLevel.HIDDEN)
    constructor(name: String, reset: Map<String, Any?> = emptyMap()) : this(name, reset, null)

    @Deprecated("Kept for packages compiled before copyOnly existed.", level = DeprecationLevel.HIDDEN)
    fun copy(name: String = this.name, reset: Map<String, Any?> = this.reset): SettingsTable = SettingsTable(name, reset, copyOnly)
}

/** Copies [tables] from [source] to [target] (two tenant databases with the same migrations). */
object SettingsCopy {
    private val identifier = Regex("[a-z][a-z0-9_]{0,62}")

    fun copy(source: Connection, target: Connection, tables: List<SettingsTable>) {
        tables.forEach { table ->
            require(identifier.matches(table.name) && table.reset.keys.all { identifier.matches(it) } && table.copyOnly.orEmpty().all { identifier.matches(it) }) {
                "Tabla o columna invalida: ${table.name}"
            }
        }
        val autoCommit = target.autoCommit
        target.autoCommit = false
        try {
            // Children first when emptying, parents first when filling.
            tables.asReversed().forEach { table -> target.createStatement().use { it.executeUpdate("DELETE FROM ${table.name}") } }
            tables.forEach { table -> copyRows(source, target, table) }
            target.commit()
        } catch (failure: Exception) {
            target.rollback()
            throw failure
        } finally {
            target.autoCommit = autoCommit
        }
    }

    private fun copyRows(source: Connection, target: Connection, table: SettingsTable) {
        source.createStatement().use { statement ->
            statement.executeQuery("SELECT * FROM ${table.name}").use { rows ->
                val meta = rows.metaData
                val columns = (1..meta.columnCount).map { meta.getColumnName(it) }
                table.reset.keys.firstOrNull { it !in columns }?.let { error("La columna ${table.name}.$it no existe.") }
                table.copyOnly?.firstOrNull { it !in columns }?.let { error("La columna ${table.name}.$it no existe.") }
                // Columns outside copyOnly are left out of the INSERT, so the new company's table gives them their default.
                val written = columns.filter { column -> table.copyOnly == null || column in table.copyOnly || column in table.reset }
                val placeholders = written.map { column ->
                    // json, uuid, enums... travel as text and are cast back to the column type.
                    val type = meta.getColumnTypeName(columns.indexOf(column) + 1)
                    if (type.startsWith("_")) "?" else "CAST(? AS ${quoteType(type)})"
                }
                val sql = "INSERT INTO ${table.name} (${written.joinToString { "\"$it\"" }}) VALUES (${placeholders.joinToString()})"
                target.prepareStatement(sql).use { insert ->
                    while (rows.next()) {
                        written.forEachIndexed { index, column ->
                            val position = index + 1
                            val sourcePosition = columns.indexOf(column) + 1
                            val type = meta.getColumnTypeName(sourcePosition)
                            if (column in table.reset) {
                                val value = table.reset[column]
                                if (value == null) insert.setNull(position, Types.OTHER) else insert.setObject(position, value.toString())
                            } else if (type.startsWith("_")) {
                                // Arrays keep their element type.
                                val array = rows.getArray(sourcePosition)
                                if (array == null) insert.setNull(position, Types.ARRAY)
                                else insert.setArray(position, target.createArrayOf(type.removePrefix("_"), array.array as Array<*>))
                            } else {
                                val value = rows.getString(sourcePosition)
                                if (value == null) insert.setNull(position, Types.OTHER) else insert.setString(position, value)
                            }
                        }
                        insert.addBatch()
                    }
                    insert.executeBatch()
                }
            }
        }
    }

    // Type names come from the database catalog; quote them so mixed-case or reserved names work.
    private fun quoteType(type: String): String = if (identifier.matches(type)) type else "\"${type.replace("\"", "\"\"")}\""
}
