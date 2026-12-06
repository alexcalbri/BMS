package com.ideasdeveloper.bms.modules.crm.importing

import com.ideasdeveloper.bms.modules.crm.CrmImport.Context
import com.ideasdeveloper.bms.modules.crm.CrmImport.Values
import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.modules.crm.leads.CrmAuditRules
import com.ideasdeveloper.bms.modules.crm.texts.CrmTextSpecs
import com.ideasdeveloper.bms.server.outbound.OutboundOrigin
import com.ideasdeveloper.bms.server.texts.RecordTexts
import java.math.BigDecimal
import java.sql.Connection
import java.sql.Timestamp
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.automation.CrmAutomationEvents
import com.ideasdeveloper.bms.modules.crm.api.CrmImportNote
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.CrmNames
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.modules.crm.api.CrmStage
/** Lo que antes eran miembros privados de [CrmImport]: se movio sin cambiar su comportamiento (CRM_EXTENSION_API.md C1.4). */
internal object CrmImportApply {
    internal fun leadSnapshot(lead: CrmLead, names: CrmNames, stages: List<CrmStage>) = mapOf(
        "stage" to stages.firstOrNull { it.id == lead.stageId }?.name, "interest" to lead.interestId?.let { names.interest(it) }, "source" to lead.source, "language" to lead.language,
        "message" to lead.message, "details" to lead.details, "estimatedValue" to lead.estimatedValue, "followUpOn" to lead.followUpOn,
    )
    // Fills the lead with the row values; on updates only non-empty values replace the current ones.
    internal fun updateFields(tenant: Connection, leadId: UUID, values: Values, update: Boolean, context: Context) {
        fun text(key: String) = values.fields[key].orEmpty()
        fun date(key: String) = text(key).ifEmpty { null }?.let { LocalDate.parse(it) }
        // Importing again the original of a lead that was translated does not undo the translation: the saved Spanish stays (a blank value keeps the current one).
        // Only read when the row brings one of those texts: a row without them costs no query.
        val entries = if (update && (text("message").isNotBlank() || text("details").isNotBlank())) CrmTextSpecs.originals(tenant, leadId) else emptyMap()
        fun freeText(key: String) = text(key).takeUnless { RecordTexts.sameAsOriginal(entries[key], it.take(5000)) }.orEmpty()
        tenant.prepareStatement(
            """
            UPDATE crm_leads SET
                language = CASE WHEN ? = '' THEN language ELSE ? END,
                message = CASE WHEN ? = '' THEN message ELSE ? END,
                details = CASE WHEN ? = '' THEN details ELSE ? END,
                follow_up_on = COALESCE(?, follow_up_on),
                estimated_value = COALESCE(?, estimated_value),
                interest_id = COALESCE(?, interest_id),
                updated_at = CURRENT_TIMESTAMP
            WHERE id = ?
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, text("language")); statement.setString(2, text("language").take(40))
            statement.setString(3, freeText("message")); statement.setString(4, freeText("message").take(5000))
            statement.setString(5, freeText("details")); statement.setString(6, freeText("details").take(5000))
            statement.setObject(7, date("followUpOn"))
            statement.setBigDecimal(8, text("estimatedValue").toBigDecimalOrNull()?.takeIf { it.signum() >= 0 && it < BigDecimal("1000000000000") }?.setScale(2, java.math.RoundingMode.HALF_UP))
            statement.setObject(9, values.interestId)
            statement.setObject(10, leadId)
            statement.executeUpdate()
        }
        // On a new import of an existing lead the mapped stage wins, recorded in the stage history.
        if (update && values.stage != null) {
            CrmRepository.lead(tenant, leadId)?.let { lead ->
                if (lead.archivedAt == null && lead.stageId != values.stage.id) CrmAutomationEvents.suppressed { CrmRepository.moveLead(tenant, lead, values.stage, context.stages, CrmActor(null, "Importacion", context.activity), OutboundOrigin.import(context.source)) }
            }
        }
    }
    // Historical comments become notes with their original date; the same text is never added twice.
    internal fun addNotes(tenant: Connection, leadId: UUID, notes: List<CrmImportNote>, actor: ActivityActor) {
        if (notes.isEmpty()) return
        // A note that was translated holds the Spanish in its body and what the client wrote in text_original: importing the original again adds nothing.
        val existing = tenant.prepareStatement("SELECT body, text_original->'body'->>'o' FROM crm_activity WHERE lead_id = ? AND kind = 'note'").use { query ->
            query.setObject(1, leadId)
            query.executeQuery().use { rows ->
                buildSet {
                    while (rows.next()) {
                        add(normalize(rows.getString(1)))
                        rows.getString(2)?.let { add(normalize(it)) }
                    }
                }
            }
        }.toMutableSet()
        val added = mutableListOf<String>()
        tenant.prepareStatement(
            "INSERT INTO crm_activity (id, lead_id, kind, body, author, created_at) VALUES (?, ?, 'note', ?, ?, COALESCE(?, CURRENT_TIMESTAMP))"
        ).use { insert ->
            notes.forEach { note ->
                val body = note.text.trim().take(5000)
                if (body.isEmpty() || !existing.add(normalize(body))) return@forEach
                added += body
                insert.setObject(1, UUID.randomUUID())
                insert.setObject(2, leadId)
                insert.setString(3, body)
                insert.setString(4, note.author.ifEmpty { "Importacion" }.take(200))
                insert.setTimestamp(5, note.date?.let { Timestamp.from(it.atStartOfDay().toInstant(ZoneOffset.UTC)) })
                insert.addBatch()
            }
            insert.executeBatch()
        }
        if (added.isNotEmpty()) {
            CrmAudit.lead(tenant, actor, leadId, null, ActivityActions.Commented, { "Importo ${added.size} nota(s) al lead $it." }, added.mapNotNull { CrmAuditRules.textChange("note", "Nota", null, it) })
        }
    }
    private fun normalize(text: String) = text.lowercase().replace(Regex("\\s+"), " ").trim()
}
