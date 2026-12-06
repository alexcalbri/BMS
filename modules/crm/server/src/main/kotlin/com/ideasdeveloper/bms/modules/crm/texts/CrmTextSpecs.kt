package com.ideasdeveloper.bms.modules.crm.texts

import com.ideasdeveloper.bms.modules.crm.CrmFields
import com.ideasdeveloper.bms.modules.crm.CrmModule
import com.ideasdeveloper.bms.modules.crm.CrmTranslate
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmField
import com.ideasdeveloper.bms.modules.crm.api.CrmFieldType
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.leads.CrmAuditRules
import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.i18n.I18n
import com.ideasdeveloper.bms.server.i18n.TextOriginal
import com.ideasdeveloper.bms.server.texts.ThreadShown
import com.ideasdeveloper.bms.server.texts.RecordState
import com.ideasdeveloper.bms.server.texts.RecordTextHelp
import com.ideasdeveloper.bms.server.texts.RecordTextSpec
import com.ideasdeveloper.bms.server.texts.RecordTexts
import com.ideasdeveloper.bms.server.texts.RecordValues
import com.ideasdeveloper.bms.server.texts.ShownField
import com.ideasdeveloper.bms.server.texts.ShownKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.sql.Connection
import java.util.UUID

/**
 * The free text of the CRM in the common mechanism of the Core (TRADUCCION_FASES_FINALES.md F-B and F-C): the leads (`message`, `details` and the custom
 * fields of type textarea), the notes of the history and the messages that customers send. The job `text-intake` runs [all]; the forms and the lists show
 * what [RecordTexts] says. What is masked before a text goes to the translator is [valuesByLead]: the data of the customer and of the custom fields of
 * the lead, and the name of whoever wrote the note or the message.
 */
object CrmTextSpecs {
    /** The built-in fields of a lead that hold free text; the keys of its textarea custom fields come after them ([textareaKeys]). */
    val Fields = listOf("message", "details")

    private val TextTypes = setOf(CrmFieldType.Text, CrmFieldType.Email, CrmFieldType.Phone, CrmFieldType.Url)

    // Short long texts (a room preference, an address) are protected too; longer ones are notes, not data of the person.
    private const val MaxProtectedLength = 200

    val Lead: RecordTextSpec = RecordTextSpec(
        moduleId = CrmModule.id, entity = "lead", table = "crm_leads", columns = Fields, jsonColumn = "custom_fields",
        jsonKeys = { tenant -> textareaKeys(CrmFields.all(tenant)) },
        values = { tenant, ids -> valuesByLead(tenant, ids) }, onTranslated = ::auditLead,
    )

    /** The notes of the history of a lead (`crm_activity` with `kind = 'note'`: written by the staff and imported). */
    val Note: RecordTextSpec = RecordTextSpec(
        moduleId = CrmModule.id, entity = "note", table = "crm_activity", columns = listOf("body"),
        values = { tenant, ids -> ofAuthored(tenant, "crm_activity", ids) }, onTranslated = ::auditNote,
    )

    /** What customers write in the conversation (`crm_messages` with `direction = 'in'`); the messages that leave are never touched. */
    val Message: RecordTextSpec = RecordTextSpec(
        moduleId = CrmModule.id, entity = "message", table = "crm_messages", columns = listOf("body"),
        values = { tenant, ids -> ofAuthored(tenant, "crm_messages", ids) }, onTranslated = ::auditMessage,
    )

    /** What the job `text-intake` of the CRM evaluates. */
    val all: List<RecordTextSpec> = listOf(Lead, Note, Message)

    /** The Core's service of texts of records; null before the module starts (and in a test that does not set [CrmTranslate.service]). */
    fun records(): RecordTexts? = CrmTranslate.service?.records

    /** The keys of the custom fields of free text (type textarea) of [fields]. */
    fun textareaKeys(fields: List<CrmField>): List<String> = fields.filter { it.type == CrmFieldType.Textarea }.map { it.key }

    /** The name a field has in the form (the key of a custom field, `message`, `details`) and in the Core (`cf.<key>` for the custom ones). */
    fun storageField(formKey: String): String = if (formKey in Fields) formKey else RecordTextSpec.JsonPrefix + formKey

    private fun formKey(field: String): String = field.removePrefix(RecordTextSpec.JsonPrefix)

    /** The saved Spanish of the field [key] of the form of [lead] (`message`, `details` or the key of a textarea custom field). */
    fun stored(lead: CrmLead, key: String): String = when (key) {
        "message" -> lead.message
        "details" -> lead.details
        else -> (lead.customFields[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull.orEmpty()
    }

    // The record as the Core knows it: the fields by the name of the Core ("cf.<key>").
    private fun coreState(lead: CrmLead, entries: Map<String, TextOriginal>, keys: List<String>): RecordState =
        RecordState(lead.id, (Fields + keys).associate { storageField(it) to stored(lead, it) }, entries)

    /** The `text_original` of a lead by field of the Core ("message", "details", "cf.<key>"); empty when it has none. */
    fun originals(tenant: Connection, leadId: UUID): Map<String, TextOriginal> = RecordTexts.originals(tenant, Lead, leadId)

    // The same, by the name the form uses.
    private fun byFormKey(entries: Map<String, TextOriginal>): Map<String, TextOriginal> = entries.mapKeys { formKey(it.key) }

    /** The saved text and the entries of [lead] by the name the form gives to each field: what [RecordTextShown.resolve] needs when a form comes back. */
    fun state(tenant: Connection, lead: CrmLead, fields: List<CrmField>): RecordState {
        val core = coreState(lead, originals(tenant, lead.id), textareaKeys(fields))
        return RecordState(lead.id, core.texts.mapKeys { formKey(it.key) }, byFormKey(core.entries))
    }

    /** A lead was read by the assistant (`get_lead`): it counts as opening it, so what was never evaluated is queued. Returns its `text_original` by form key. */
    fun opened(tenant: Connection, lead: CrmLead, fields: List<CrmField>): Map<String, TextOriginal> {
        val entries = originals(tenant, lead.id)
        records()?.opened(tenant, Lead, listOf(coreState(lead, entries, textareaKeys(fields))))
        return byFormKey(entries)
    }

    /**
     * What the form of a lead draws: its [entries] of `text_original`, the saved text ([record]) and what the reader sees of each text ([shown]), all by the
     * name the form gives to the field (`message`, `details`, the key of a textarea custom field).
     */
    class View(val entries: Map<String, TextOriginal>, val record: RecordState, val shown: Map<String, ShownField>)

    /**
     * What a reader sees of the free text of [lead]. With [opening] (the form of the lead, or `get_lead`) a lead never evaluated is queued ahead of
     * the rest and shown as pending; without it (the automatic save, the save) nothing is queued. Without the service of the Core, the saved text.
     */
    fun view(tenant: Connection, companyCode: String, lead: CrmLead, fields: List<CrmField>, opening: Boolean): View {
        val entries = originals(tenant, lead.id)
        val core = coreState(lead, entries, textareaKeys(fields))
        val records = records()
        val shown = if (records == null) {
            core.texts.filterValues { it.isNotBlank() }.mapValues { ShownField(it.value, ShownKind.Stored) }
        } else {
            val pending = opening && lead.id in records.opened(tenant, Lead, listOf(core))
            records.shown(companyCode, tenant, Lead, core, pending)
        }
        val form = byFormKey(entries)
        return View(form, RecordState(lead.id, core.texts.mapKeys { formKey(it.key) }, form), shown.mapKeys { formKey(it.key) })
    }

    /** What the assistant sees of a note or a message besides its saved Spanish: `bodyOriginal` and `bodyOriginalLanguage`, only when it was translated. */
    fun agentBody(entries: Map<String, TextOriginal>): Map<String, String> = agentOriginals(mapOf("body" to (entries["body"] ?: return emptyMap())))

    /**
     * The notes or messages of a thread ([spec], one text per id in [texts], their `text_original` in [entries]) as the reader sees them: the original of the
     * client in the reader's language, else the Spanish translated to it from the cache. Showing them (or reading them as the assistant) counts as opening
     * them: what was never evaluated is queued ahead of the rest and the translation to the reader that the cache lacks is asked in the background, so the
     * next opening shows it ([RecordTexts.thread]). Never calls the provider in the request, never a query per row.
     */
    fun thread(
        companyCode: String, tenant: Connection, spec: RecordTextSpec, texts: Map<UUID, String>, entries: Map<UUID, Map<String, TextOriginal>>, reader: String = I18n.language(),
    ): ThreadShown = records()?.thread(companyCode, tenant, spec, "body", texts, entries, reader) ?: ThreadShown(emptyMap(), emptyMap())

    /**
     * What the assistant sees besides the saved Spanish (`get_lead`): `messageOriginal` and `messageOriginalLanguage` (and the same for `details` and
     * for each textarea custom field), only when the text was translated (`traducido` or `corregido`) and there is an original. [entries] by form key.
     */
    fun agentOriginals(entries: Map<String, TextOriginal>): Map<String, String> = buildMap {
        entries.forEach { (field, entry) ->
            val original = RecordTextHelp.originalValue(entry) ?: return@forEach
            put(field + "Original", original)
            entry.l?.takeIf { it.isNotEmpty() }?.let { put(field + "OriginalLanguage", it) }
        }
    }

    // Lengths only in the log of activity: never the original or the translation.
    private fun auditLead(tenant: Connection, id: UUID, changes: List<Triple<String, String, String>>) {
        val custom by lazy { CrmFields.all(tenant) }
        val rows = changes.mapNotNull { (field, before, after) ->
            val label = CrmAudit.LeadLabels[field] ?: custom.firstOrNull { it.key == formKey(field) }?.label ?: formKey(field)
            CrmAuditRules.textChange(field, label, before, after)
        }
        CrmAudit.lead(tenant, ActivityActor.job("Traduccion automatica"), id, null, ActivityActions.Updated, { "Tradujo al espanol el texto del lead $it." }, rows)
    }

    private fun auditNote(tenant: Connection, id: UUID, changes: List<Triple<String, String, String>>) {
        val leadId = leadOf(tenant, "crm_activity", id) ?: return
        val rows = changes.mapNotNull { (_, before, after) -> CrmAuditRules.textChange("note", "Nota", before, after) }
        CrmAudit.lead(tenant, ActivityActor.job("Traduccion automatica"), leadId, null, ActivityActions.Updated, { "Tradujo al espanol una nota del lead $it." }, rows)
    }

    private fun auditMessage(tenant: Connection, id: UUID, changes: List<Triple<String, String, String>>) {
        val leadId = leadOf(tenant, "crm_messages", id) ?: return
        val rows = changes.mapNotNull { (_, before, after) -> CrmAuditRules.textChange("body", "Mensaje", before, after) }
        CrmAudit.record(
            tenant, ActivityActor.job("Traduccion automatica"), CrmAudit.Message, id.toString(), CrmAudit.leadLabel(tenant, leadId), ActivityActions.Updated,
            "Tradujo al espanol un mensaje recibido del lead ${CrmAudit.leadLabel(tenant, leadId)}.", rows,
        )
    }

    // The lead a note or a message hangs from ([table] is one of our own two tables, never data).
    private fun leadOf(tenant: Connection, table: String, id: UUID): UUID? =
        tenant.prepareStatement("SELECT lead_id FROM $table WHERE id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null }
        }

    // What of a note or a message must never reach the translator: what of its lead [valuesByLead] says, and the name of whoever wrote it (hidden part by part).
    private fun ofAuthored(tenant: Connection, table: String, ids: Collection<UUID>): Map<UUID, RecordValues> {
        val rows = tenant.prepareStatement("SELECT id, lead_id, author FROM $table WHERE id = ANY(?)").use { query ->
            query.setArray(1, tenant.createArrayOf("uuid", ids.toTypedArray()))
            query.executeQuery().use { found ->
                buildList { while (found.next()) add(Triple(found.getObject(1, UUID::class.java), found.getObject(2, UUID::class.java), found.getString(3).orEmpty())) }
            }
        }
        val leads = valuesByLead(tenant, rows.map { it.second }.distinct())
        return rows.associate { (id, lead, author) ->
            val values = leads[lead] ?: RecordValues(emptyList())
            id to values.copy(names = values.names + listOf(author).filter { it.isNotBlank() })
        }
    }

    // What of each lead must never reach the translator: the contact data and the code of the customer, their own fields, the short texts and
    // the options of the custom fields of the lead; the names of the customer and of the owners of the lead go apart (hidden part by part). One query for all the leads.
    private fun valuesByLead(tenant: Connection, ids: Collection<UUID>): Map<UUID, RecordValues> {
        if (ids.isEmpty()) return emptyMap()
        val fields = CrmFields.all(tenant)
        val typed = fields.filter { it.type in TextTypes }.map { it.key }
        val long = textareaKeys(fields)
        return tenant.prepareStatement(
            """
            SELECT l.id, l.custom_fields::text, c.display_name, c.primary_email, c.primary_phone, c.customer_code, c.flexible_attributes::text,
                ARRAY(SELECT u.display_name FROM crm_lead_owners o JOIN application_users u ON u.id = o.user_id WHERE o.lead_id = l.id LIMIT ${RecordValues.Cut}), suggested.display_name
            FROM crm_leads l LEFT JOIN customers c ON c.id = l.customer_id LEFT JOIN application_users suggested ON suggested.id = l.suggested_owner_user_id
            WHERE l.id = ANY(?)
            """.trimIndent()
        ).use { query ->
            query.setArray(1, tenant.createArrayOf("uuid", ids.toTypedArray()))
            query.executeQuery().use { rows ->
                buildMap {
                    while (rows.next()) {
                        val custom = CrmFields.parseStored(rows.getString(2))
                        val protect = (listOf(rows.getString(4), rows.getString(5), rows.getString(6)) +
                            typed.map { key -> (custom[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull } +
                            long.map { key -> (custom[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.length <= MaxProtectedLength } } +
                            customerTexts(rows.getString(7)))
                            .filterNotNull().filter { it.isNotBlank() }
                        // The customer, and the people of the company in charge of the lead (its owners and the suggested one): a note may name them.
                        val listed = (rows.getArray(8)?.array as? Array<*>).orEmpty()
                        val owners = listed.mapNotNull { it?.toString() }
                        val names = (listOfNotNull(rows.getString(3), rows.getString(9)) + owners).filter { it.isNotBlank() }
                        // More owners than a list may hold: some name could go out unmasked, so the lead is never sent (RecordValues.complete).
                        put(rows.getObject(1, UUID::class.java), RecordValues(protect, names, complete = listed.size <= RecordValues.MaxItems))
                    }
                }
            }
        }
    }

    // The short texts of the customer's own fields (customers.flexible_attributes, read as JSON: the CRM does not depend on Clientes).
    private fun customerTexts(json: String?): List<String> {
        val attributes = CrmFields.parseStored(json)
        return attributes.values.flatMap { value ->
            when (value) {
                is JsonPrimitive -> listOfNotNull(value.takeIf { it.isString }?.contentOrNull)
                is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.takeIf { item -> item.isString }?.contentOrNull }
                else -> emptyList()
            }
        }.filter { it.isNotBlank() && it.length <= MaxProtectedLength }
    }
}
