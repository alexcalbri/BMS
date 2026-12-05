package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.modules.crm.fields.answersTo

import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiFieldValues
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import java.sql.Connection
import java.time.LocalDate
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.customers.CrmCustomerEvents
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmField
import com.ideasdeveloper.bms.modules.crm.api.CrmFieldType
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.modules.crm.importing.CrmImportParse
import com.ideasdeveloper.bms.modules.crm.leads.CrmAuditRules

/** A field of Clientes (customer_field_definitions); its values live in customers.flexible_attributes. */
data class CustomerField(val key: String, val label: String, val type: String, val options: List<String>)

/**
 * Where an import column can go besides the fixed lead fields: the lead's Documentos, a custom
 * field of the CRM ("crm:<key>"), a field of the customer in Clientes ("cliente:<key>"), or a new
 * one of either kind created when the mapping is saved ("new:crm", "new:cliente").
 */
object CrmImportTargets {
    const val Files = "files"
    const val NewCrm = "new:crm"
    const val NewCustomer = "new:cliente"
    const val CrmPrefix = "crm:"
    const val CustomerPrefix = "cliente:"

    // Columns that describe the person rather than the deal: proposed as fields of the customer.
    private val personal = Regex(
        "(?i)(document|c[eé]dula|\\bdni\\b|pasaporte|passport|\\bruc\\b|\\bnit\\b|\\brfc\\b|curp|identificaci|\\bid\\b|" +
            "nacimiento|birth|cumplea|direcci|address|domicilio|nacionalidad|nationality|g[eé]nero|gender|sexo|profesi|ocupaci|estado civil)"
    )

    // ---- Options of the mapping ----

    /** Every target of a column, value -> label, for the mapping dropdowns (the fixed fields first). */
    fun options(crmFields: List<CrmField>, customerFields: List<CustomerField>): LinkedHashMap<String, String> = options(crmFields, customerFields, shown = false)

    /**
     * [options] with the labels in the viewer's language when [shown]. The dropdown values are always the Spanish labels (what the
     * server reads back); the screen shows these ones through [com.ideasdeveloper.bms.ui.UiField.optionLabels].
     */
    fun options(crmFields: List<CrmField>, customerFields: List<CustomerField>, shown: Boolean): LinkedHashMap<String, String> {
        fun text(source: String, argument: String? = null): String =
            if (shown) (if (argument == null) tr(source) else tr(source, argument)) else argument?.let { source.replace("{0}", it) } ?: source
        val options = LinkedHashMap(CrmImportParse.fields)
        if (shown) options.keys.toList().forEach { options[it] = tr(options.getValue(it)) }
        options[Files] = text(msg("Archivos del lead ({0})"), if (shown) tr(CrmFields.DocumentsLabel) else CrmFields.DocumentsLabel)
        // A button holds no value: it is not a place to import into.
        crmFields.filter { it.type != CrmFieldType.Button }.forEach { options[CrmPrefix + it.key] = text(msg("Campo del CRM: {0}"), it.label) }
        customerFields.forEach { options[CustomerPrefix + it.key] = text(msg("Campo del cliente: {0}"), it.label) }
        options[NewCrm] = text(msg("Crear campo en el CRM"))
        options[NewCustomer] = text(msg("Crear campo del cliente"))
        return options
    }

    /**
     * What to propose for a column the name guess left without a field: an existing field with the
     * same name, the lead's files for file columns, a new customer field for personal data, a new
     * CRM field for anything else with values, and nothing for empty columns.
     */
    fun propose(column: String, columnType: String?, hasValues: Boolean, crmFields: List<CrmField>, customerFields: List<CustomerField>): String {
        crmFields.firstOrNull { it.type != CrmFieldType.Button && it.answersTo(column) }?.let { return CrmPrefix + it.key }
        customerFields.firstOrNull { it.label.equals(column.trim(), ignoreCase = true) }?.let { return CustomerPrefix + it.key }
        // [columnType] es el tipo que informo la fuente (solo las fuentes externas lo informan); "file" es una columna de archivos.
        if (columnType == "file") return Files
        if (!hasValues) return ""
        return if (personal.containsMatchIn(column)) NewCustomer else NewCrm
    }

    // ---- Types ----

    // Clientes field type (ClientesModule.fieldTypes) for a CRM field type.
    fun customerType(type: CrmFieldType, multiple: Boolean): String = when (type) {
        CrmFieldType.Textarea -> "textarea"
        CrmFieldType.Number -> "number"
        CrmFieldType.Email -> "email"
        CrmFieldType.Phone -> "phone"
        CrmFieldType.Date -> "date"
        CrmFieldType.Boolean -> "boolean"
        CrmFieldType.Dropdown -> if (multiple) "multi_select" else "select"
        else -> "text"
    }

    // ---- Customer fields ----

    fun customerFields(tenant: Connection): List<CustomerField> = tenant.prepareStatement(
        "SELECT field_key, label, field_type, options::text FROM customer_field_definitions WHERE is_active ORDER BY display_order, field_key"
    ).use { query ->
        query.executeQuery().use { rows ->
            buildList {
                while (rows.next()) {
                    val options = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(rows.getString(4)).jsonArray.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } }
                        .getOrDefault(emptyList())
                    add(CustomerField(rows.getString(1), rows.getString(2), rows.getString(3), options))
                }
            }
        }
    }

    private fun createCustomerField(tenant: Connection, label: String, type: String, options: List<String>, existing: List<CustomerField>, actor: com.ideasdeveloper.bms.server.activity.ActivityActor): CustomerField {
        val taken = existing.map { it.key }.toSet()
        // Clientes keys have no prefix; the same slug rules as the CRM.
        val key = CrmFields.uniqueKey(label, taken.map { "cf_$it" }.toSet()).removePrefix("cf_")
        val position = tenant.prepareStatement("SELECT COALESCE(max(display_order), -1) + 1 FROM customer_field_definitions").use { query ->
            query.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
        }
        CrmAudit.atomically(tenant) {
            tenant.prepareStatement(
                """
                INSERT INTO customer_field_definitions (id, field_key, label, field_type, control_type, is_required, display_order, options)
                VALUES (?, ?, ?, ?, ?, FALSE, ?, CAST(? AS jsonb))
                """.trimIndent()
            ).use { insert ->
                insert.setObject(1, UUID.randomUUID())
                insert.setString(2, key)
                insert.setString(3, label.take(80))
                insert.setString(4, type)
                insert.setString(5, type)
                insert.setInt(6, position)
                insert.setString(7, JsonArray(options.map { JsonPrimitive(it) }).toString())
                insert.executeUpdate()
            }
            // A field of Clientes created by the import: its own history does not show it.
            CrmAudit.record(
                tenant, actor, "customer_field", key, label.take(80), com.ideasdeveloper.bms.server.activity.ActivityActions.Created, "Creo el campo de cliente ${label.take(80)} desde una importacion.",
                com.ideasdeveloper.bms.server.activity.ActivityChanges.created(mapOf("label" to label.take(80), "type" to type, "options" to options), linkedMapOf("label" to "Nombre", "type" to "Tipo", "options" to "Opciones")),
            )
        }
        return CustomerField(key, label.take(80), type, options)
    }

    /**
     * Creates the fields of the columns mapped to "new:crm" / "new:cliente" (typed from the type the source
     * reported for the column through [fieldType], text by default; dropdown options from the values of the rows)
     * and returns the mapping pointing to them, with the labels of what was created. A file column always becomes a CRM field.
     */
    fun createMissing(
        tenant: Connection,
        columns: Map<String, String>,
        types: Map<String, String>,
        // Extension que pide los campos: los campos del CRM que crea se marcan para que desinstalarla pueda ofrecer borrarlos.
        extensionId: String? = null,
        actor: com.ideasdeveloper.bms.server.activity.ActivityActor = com.ideasdeveloper.bms.server.activity.ActivityActor.import(null),
        fieldType: (String?) -> Pair<CrmFieldType, Boolean> = { CrmFieldType.Text to false },
        distinct: (String) -> List<String>,
    ): Pair<Map<String, String>, List<String>> {
        val created = mutableListOf<String>()
        var crmFields = CrmFields.all(tenant)
        var customerFields = customerFields(tenant)
        val mapped = columns.mapValues { (column, target) ->
            if (target != NewCrm && target != NewCustomer) return@mapValues target
            val (type, multiple) = fieldType(types[column])
            val label = column.trim().take(80).ifEmpty { "Campo" }
            val options = if (type == CrmFieldType.Dropdown) {
                distinct(column).flatMap { value -> if (multiple) value.split(",") else listOf(value) }
                    .map { it.trim().take(120) }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }.take(100)
            } else emptyList()
            // A dropdown without values in the rows is created as text.
            val (finalType, finalMultiple) = if (type == CrmFieldType.Dropdown && options.isEmpty()) CrmFieldType.Text to false else type to multiple
            if (target == NewCustomer && finalType != CrmFieldType.Files) {
                customerFields.firstOrNull { it.label.equals(label, ignoreCase = true) }?.let { return@mapValues CustomerPrefix + it.key }
                val field = createCustomerField(tenant, label, customerType(finalType, finalMultiple), options, customerFields, actor)
                customerFields = customerFields + field
                created += tr("{0} (cliente)", label)
                CustomerPrefix + field.key
            } else {
                crmFields.firstOrNull { it.answersTo(label) }?.let { return@mapValues CrmPrefix + it.key }
                val position = (crmFields.maxOfOrNull { it.position } ?: -1) + 1
                val field = CrmFields.save(tenant, null, CrmFieldInput(label, finalType, options, finalMultiple, false, position.coerceAtMost(999)), crmFields, actor)
                if (extensionId != null) {
                    tenant.prepareStatement("UPDATE crm_field_definitions SET extension_id = ? WHERE id = ?").use { mark ->
                        mark.setString(1, extensionId)
                        mark.setObject(2, field.id)
                        mark.executeUpdate()
                    }
                }
                crmFields = crmFields + field
                created += tr("{0} (CRM)", label)
                CrmPrefix + field.key
            }
        }
        return mapped to created
    }

    // ---- Values ----

    /** The source text of a column turned into the form value a field of [type] expects; "" when unusable. */
    fun formValue(text: String, type: CrmFieldType, multiple: Boolean): String {
        val value = text.trim()
        if (value.isEmpty()) return ""
        return when (type) {
            CrmFieldType.Boolean -> (value.lowercase() in setOf("v", "true", "si", "sí", "yes", "x", "1", "checked")).toString()
            CrmFieldType.Dropdown -> if (multiple) UiFieldValues.options(value.split(",").map { it.trim() }.filter { it.isNotEmpty() }) else value
            CrmFieldType.Url -> Regex("https?://\\S+").find(value)?.value.orEmpty()
            CrmFieldType.Email -> Regex("[^@\\s]+@[^@\\s]+\\.[^@\\s]+").find(value)?.value.orEmpty()
            CrmFieldType.Date -> value.take(10).takeIf { runCatching { LocalDate.parse(it) }.isSuccess }
                ?: CrmImportParse.date(value)?.toString().orEmpty()
            CrmFieldType.Number -> number(value)
            else -> value
        }
    }

    /**
     * "1,500.50", "1.500,50", "1500,5" and "$ 1 500" as a plain number. With both separators the
     * last one is the decimal one; a lone comma or dot followed by three digits groups thousands.
     */
    fun number(text: String): String {
        val raw = text.filter { it.isDigit() || it == '.' || it == ',' || it == '-' }
        val lastComma = raw.lastIndexOf(',')
        val lastDot = raw.lastIndexOf('.')
        val decimal = when {
            lastComma >= 0 && lastDot >= 0 -> if (lastComma > lastDot) ',' else '.'
            lastComma >= 0 || lastDot >= 0 -> {
                val separator = if (lastComma >= 0) ',' else '.'
                val after = raw.length - raw.lastIndexOf(separator) - 1
                if (raw.count { it == separator } == 1 && after != 3) separator else null
            }
            else -> null
        }
        val (whole, fraction) = if (decimal == null) raw to "" else raw.substringBeforeLast(decimal) to raw.substringAfterLast(decimal)
        val digits = whole.filter { it.isDigit() || it == '-' }
        return if (fraction.isEmpty()) digits else "$digits.${fraction.filter { it.isDigit() }}"
    }

    /** A customer field value as stored in flexible_attributes; null when invalid or empty. */
    fun customerValue(text: String, field: CustomerField): JsonElement? {
        val value = text.trim()
        if (value.isEmpty()) return null
        return when (field.type) {
            "boolean" -> JsonPrimitive(formValue(value, CrmFieldType.Boolean, false) == "true")
            "multi_select" -> JsonArray(value.split(",").map { it.trim() }.filter { it.isNotEmpty() }.map { JsonPrimitive(it) }).takeIf { it.isNotEmpty() }
            "number", "money" -> formValue(value, CrmFieldType.Number, false).toBigDecimalOrNull()?.let { JsonPrimitive(it.stripTrailingZeros().toPlainString()) }
            "date" -> formValue(value, CrmFieldType.Date, false).takeIf { it.isNotEmpty() }?.let { JsonPrimitive(it) }
            "email" -> formValue(value, CrmFieldType.Email, false).takeIf { it.isNotEmpty() }?.let { JsonPrimitive(it) }
            else -> JsonPrimitive(value.take(5000))
        }
    }

    /**
     * Writes the custom values of an imported row: CRM fields into the lead (invalid values are
     * left out and reported) and customer fields into the customer. Empty values never erase.
     */
    fun apply(
        tenant: Connection,
        leadId: UUID,
        crmValues: Map<String, String>,
        customerValues: Map<String, String>,
        crmFields: List<CrmField>,
        customerFields: List<CustomerField>,
        actor: com.ideasdeveloper.bms.server.activity.ActivityActor = com.ideasdeveloper.bms.server.activity.ActivityActor.import(null),
    ): List<String> {
        val problems = mutableListOf<String>()
        if (crmValues.isNotEmpty()) {
            val lead = CrmRepository.lead(tenant, leadId) ?: return problems
            val changes = mutableMapOf<String, JsonElement?>()
            crmValues.forEach { (key, text) ->
                val field = crmFields.firstOrNull { it.key == key && it.type != CrmFieldType.Files && it.type != CrmFieldType.Button } ?: return@forEach
                val form = formValue(text, field.type, field.multiple).ifEmpty { return@forEach }
                try {
                    // Options a lead already had stay valid; a value not in the list is reported.
                    CrmFields.parseValues(mapOf(key to form), listOf(field.copy(required = false)), lead.customFields)[key]?.let { changes[key] = it }
                } catch (failure: CrmValidationException) {
                    problems += failure.message.orEmpty()
                }
            }
            if (changes.isNotEmpty()) {
                tenant.prepareStatement("UPDATE crm_leads SET custom_fields = CAST(? AS jsonb) WHERE id = ?").use { update ->
                    update.setString(1, CrmFields.merge(lead.customFields, changes).toString())
                    update.setObject(2, leadId)
                    update.executeUpdate()
                }
                // A column mapped straight to a stay date field also updates the internal copy of the dates.
                CrmStay.resync(tenant, leadId)
            }
        }
        if (customerValues.isNotEmpty()) {
            val values = customerValues.mapNotNull { (key, text) ->
                val field = customerFields.firstOrNull { it.key == key } ?: return@mapNotNull null
                val value = customerValue(text, field)
                if (value == null && text.isNotBlank()) problems += tr("{0}: valor no valido", field.label)
                value?.let { key to it }
            }.toMap()
            if (values.isNotEmpty()) {
                val before = tenant.prepareStatement("SELECT c.id, c.display_name, c.flexible_attributes::text FROM customers c WHERE c.id = (SELECT customer_id FROM crm_leads WHERE id = ?)").use { query ->
                    query.setObject(1, leadId)
                    query.executeQuery().use { rows -> if (rows.next()) Triple(rows.getObject(1, UUID::class.java), rows.getString(2).orEmpty(), CrmFields.parseStored(rows.getString(3))) else null }
                }
                tenant.prepareStatement(
                    "UPDATE customers SET flexible_attributes = flexible_attributes || CAST(? AS jsonb), updated_at = CURRENT_TIMESTAMP WHERE id = (SELECT customer_id FROM crm_leads WHERE id = ?) RETURNING id"
                ).use { update ->
                    update.setString(1, JsonObject(values).toString())
                    update.setObject(2, leadId)
                    update.executeQuery().use { rows -> if (rows.next()) CrmCustomerEvents.changed(tenant, rows.getObject(1, java.util.UUID::class.java)) }
                }
                if (before != null) {
                    val changes = values.mapNotNull { (key, value) ->
                        val label = customerFields.firstOrNull { it.key == key }?.label ?: key
                        val old = CrmFields.display(before.third[key])
                        val new = CrmFields.display(value)
                        if (old == new) null else com.ideasdeveloper.bms.server.activity.ActivityChange.of("customer.$key", label, old.ifEmpty { null }, new.ifEmpty { null })
                    }
                    if (changes.isNotEmpty()) CrmAuditRules.customer(tenant, actor, before.first, before.second, com.ideasdeveloper.bms.server.activity.ActivityActions.Updated, "Modifico los campos del cliente ${before.second} desde una importacion.", changes)
                }
            }
        }
        return problems
    }
}
