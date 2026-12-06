package com.ideasdeveloper.bms.modules.clientes

import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.texts.RecordState
import com.ideasdeveloper.bms.server.texts.RecordTextSpec
import com.ideasdeveloper.bms.server.texts.RecordTexts
import com.ideasdeveloper.bms.server.texts.RecordValues
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.sql.Connection
import java.util.UUID

/**
 * The free text of Clientes in the common mechanism of the Core (TRADUCCION_FASES_FINALES.md F-D): the custom fields of type textarea of the customer, its
 * general notes and the entries of its history added by hand. Everything else (name, email, phone, code, the other custom fields, the titles, what other modules
 * write) is data of the person or text of the system and is never translated. The job `text-intake` runs [all]; each record lives in the database of the company
 * that stores it, and so do its queue, its cache and its quota. What is hidden from the translator before a text goes out is [valuesOf]: the data of the customer
 * and the name of whoever wrote the text. Nothing here logs or stores a text: the activity log gets lengths only.
 */
internal object ClientesTextSpecs {
    // Short long texts (a room preference, an address) are protected too; longer ones are notes, not data of the person.
    private const val MaxProtectedLength = 200

    /** The customers: the keys of their textarea custom fields (`cf.<key>`). */
    val Customer: RecordTextSpec = RecordTextSpec(
        moduleId = ClientesModule.id, entity = "customer", table = "customers", columns = emptyList(), jsonColumn = "flexible_attributes",
        jsonKeys = { tenant -> textareaKeys(tenant) },
        values = { tenant, ids -> valuesOf(tenant, "customers", ids, authored = false) }, onTranslated = ::auditCustomer,
    )

    /** The general notes of the customer (`customer_notes`: written by the staff of any company of the group, saved where the customer was created). */
    val Note: RecordTextSpec = RecordTextSpec(
        moduleId = ClientesModule.id, entity = "note", table = "customer_notes", columns = listOf("body"),
        values = { tenant, ids -> valuesOf(tenant, "customer_notes", ids, authored = true) }, onTranslated = ::auditNote,
    )

    /** The detail of the entries added by hand to the history (`customer_history`, module `clientes`, kind `manual`); the title is never translated. */
    val History: RecordTextSpec = RecordTextSpec(
        moduleId = ClientesModule.id, entity = "history", table = "customer_history", columns = listOf("detail"),
        values = { tenant, ids -> valuesOf(tenant, "customer_history", ids, authored = true) }, onTranslated = ::auditHistory,
    )

    /** What the job `text-intake` of Clientes evaluates. */
    val all: List<RecordTextSpec> = listOf(Customer, Note, History)

    /** The name a custom field has in the Core: `cf.<key>`. */
    fun storageField(key: String): String = RecordTextSpec.JsonPrefix + key

    /** The keys of the custom fields of free text (type textarea), active or not: their values stay in the customers. */
    fun textareaKeys(tenant: Connection): List<String> =
        tenant.prepareStatement("SELECT field_key FROM customer_field_definitions WHERE field_type = 'textarea' ORDER BY field_key").use { query ->
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }

    /** The customer as the Core knows it: the saved text of each textarea key present in [attributes] (`cf.<key>`) and its `text_original`. */
    fun stateOf(tenant: Connection, id: UUID, attributes: JsonObject, keys: Collection<String> = textareaKeys(tenant)): RecordState =
        RecordState(id, keys.associate { storageField(it) to text(attributes[it]) }.filterValues { it.isNotBlank() }, RecordTexts.originals(tenant, Customer, id))

    /** The text of a custom field value: a string as it is, anything else (a list, a number) is not free text. */
    fun text(value: kotlinx.serialization.json.JsonElement?): String = (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull.orEmpty()

    // What must never reach the translator, by record: the contact data and the code of the customer, the short texts of its own fields, and the name of the
    // customer (hidden part by part) together with the one of whoever wrote the note or the entry. One query for all [ids] of [table] (one of our own tables).
    private fun valuesOf(tenant: Connection, table: String, ids: Collection<UUID>, authored: Boolean): Map<UUID, RecordValues> {
        if (ids.isEmpty()) return emptyMap()
        val sql = when (table) {
            "customers" -> "SELECT c.id, '', c.display_name, c.primary_email, c.primary_phone, c.customer_code, c.flexible_attributes::text FROM customers c WHERE c.id = ANY(?)"
            else -> "SELECT r.id, r.author, c.display_name, c.primary_email, c.primary_phone, c.customer_code, c.flexible_attributes::text " +
                "FROM $table r JOIN customers c ON c.id = r.customer_id WHERE r.id = ANY(?)"
        }
        return tenant.prepareStatement(sql).use { query ->
            query.setArray(1, tenant.createArrayOf("uuid", ids.toTypedArray()))
            query.executeQuery().use { rows ->
                buildMap {
                    while (rows.next()) {
                        val protect = (listOf(rows.getString(4), rows.getString(5), rows.getString(6)) + shortTexts(rows.getString(7))).filterNotNull().filter { it.isNotBlank() }
                        val names = listOfNotNull(rows.getString(3), rows.getString(2).takeIf { authored }).filter { it.isNotBlank() }
                        put(rows.getObject(1, UUID::class.java), RecordValues(protect, names))
                    }
                }
            }
        }
    }

    // The short texts of the own fields of a customer (customers.flexible_attributes).
    private fun shortTexts(json: String?): List<String> {
        val attributes = runCatching { Json.parseToJsonElement(json.orEmpty()) as? JsonObject }.getOrNull() ?: return emptyList()
        return attributes.values.flatMap { value ->
            when (value) {
                is JsonPrimitive -> listOfNotNull(value.takeIf { it.isString }?.contentOrNull)
                is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.takeIf { item -> item.isString }?.contentOrNull }
                else -> emptyList()
            }
        }.filter { it.isNotBlank() && it.length <= MaxProtectedLength }
    }

    // Lengths only in the activity log: never the original or the translation.
    private fun lengthChange(field: String, label: String, before: String?, after: String?): ActivityChange? {
        val old = before.orEmpty()
        val new = after.orEmpty()
        if (old == new || (old.isBlank() && new.isBlank())) return null
        return when {
            old.isBlank() -> ActivityChange(field, label, null, "Texto (${new.length} caracteres)")
            new.isBlank() -> ActivityChange(field, label, "Texto (${old.length} caracteres)", null)
            else -> ActivityChange(field, label, null, "modificado (antes ${old.length}, ahora ${new.length} caracteres)")
        }
    }

    private fun auditCustomer(tenant: Connection, id: UUID, changes: List<Triple<String, String, String>>) {
        val labels = tenant.prepareStatement("SELECT field_key, label FROM customer_field_definitions WHERE field_type = 'textarea'").use { query ->
            query.executeQuery().use { rows -> buildMap { while (rows.next()) put(rows.getString(1), rows.getString(2)) } }
        }
        val rows = changes.mapNotNull { (field, before, after) ->
            val key = field.removePrefix(RecordTextSpec.JsonPrefix)
            lengthChange("campo.$key", labels[key] ?: key, before, after)
        }
        val name = customerName(tenant, "SELECT display_name FROM customers WHERE id = ?", id) ?: return
        ClientesLog.record(tenant, job(), ClientesLog.Customer, id, name, ActivityActions.Updated, "Tradujo al espanol el texto del cliente $name.", rows)
    }

    private fun auditNote(tenant: Connection, id: UUID, changes: List<Triple<String, String, String>>) {
        val name = customerName(tenant, "SELECT c.display_name FROM customer_notes r JOIN customers c ON c.id = r.customer_id WHERE r.id = ?", id) ?: return
        val rows = changes.mapNotNull { (_, before, after) -> lengthChange("note", "Nota", before, after) }
        ClientesLog.record(tenant, job(), ClientesLog.Note, id, name, ActivityActions.Updated, "Tradujo al espanol una nota del cliente $name.", rows)
    }

    private fun auditHistory(tenant: Connection, id: UUID, changes: List<Triple<String, String, String>>) {
        val name = customerName(tenant, "SELECT c.display_name FROM customer_history r JOIN customers c ON c.id = r.customer_id WHERE r.id = ?", id) ?: return
        val rows = changes.mapNotNull { (_, before, after) -> lengthChange("detail", "Detalle", before, after) }
        ClientesLog.record(tenant, job(), ClientesLog.HistoryEntry, id, name, ActivityActions.Updated, "Tradujo al espanol el detalle de una entrada del historial del cliente $name.", rows)
    }

    private fun job() = ActivityActor.job("Traduccion automatica")

    // [sql] is one of our own statements with the id as its only parameter.
    private fun customerName(tenant: Connection, sql: String, id: UUID): String? = tenant.prepareStatement(sql).use { query ->
        query.setObject(1, id)
        query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
    }
}
