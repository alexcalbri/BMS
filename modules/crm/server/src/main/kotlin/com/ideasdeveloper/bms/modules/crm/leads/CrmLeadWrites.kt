package com.ideasdeveloper.bms.modules.crm.leads

import com.ideasdeveloper.bms.modules.crm.texts.CrmTextSpecs
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.modules.crm.people.CrmGenericEmail
import com.ideasdeveloper.bms.modules.crm.CrmRepository.CustomerSuggestion
import com.ideasdeveloper.bms.modules.crm.CrmRepository.SuggestionResult
import com.ideasdeveloper.bms.modules.crm.CrmRepository.acceptCustomer
import com.ideasdeveloper.bms.modules.crm.CrmRepository.actor
import com.ideasdeveloper.bms.modules.crm.CrmRepository.addActivity
import com.ideasdeveloper.bms.modules.crm.CrmRepository.attachmentRows
import com.ideasdeveloper.bms.modules.crm.CrmRepository.changedFieldKeys
import com.ideasdeveloper.bms.modules.crm.CrmRepository.count
import com.ideasdeveloper.bms.modules.crm.CrmRepository.customerInScope
import com.ideasdeveloper.bms.modules.crm.CrmRepository.customerScopeSql
import com.ideasdeveloper.bms.modules.crm.CrmRepository.customerSearchRestricted
import com.ideasdeveloper.bms.modules.crm.CrmRepository.displayNames
import com.ideasdeveloper.bms.modules.crm.CrmRepository.lead
import com.ideasdeveloper.bms.modules.crm.CrmRepository.leadChanges
import com.ideasdeveloper.bms.modules.crm.CrmRepository.matchCustomer
import com.ideasdeveloper.bms.modules.crm.CrmRepository.ownersActivity
import com.ideasdeveloper.bms.modules.crm.CrmRepository.phoneDigits
import com.ideasdeveloper.bms.modules.crm.CrmRepository.scope
import com.ideasdeveloper.bms.modules.crm.CrmRepository.stages
import com.ideasdeveloper.bms.modules.crm.CrmRepository.transaction
import com.ideasdeveloper.bms.modules.crm.CrmRepository.users
import com.ideasdeveloper.bms.modules.crm.CrmRepository.withStayDates
import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.activity.ActivityChanges
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.CustomerSql
import com.ideasdeveloper.bms.server.outbound.OutboundOrigin
import com.ideasdeveloper.bms.server.texts.RecordTextForm
import java.sql.Connection
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import com.ideasdeveloper.bms.modules.crm.CrmAssignees
import com.ideasdeveloper.bms.modules.crm.CrmAttachments
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.automation.CrmAutomationEvents
import com.ideasdeveloper.bms.modules.crm.automation.CrmPreflight
import com.ideasdeveloper.bms.modules.crm.CrmOutboundKeys
import com.ideasdeveloper.bms.modules.crm.customers.CrmCustomerEvents
import com.ideasdeveloper.bms.modules.crm.CrmExit
import com.ideasdeveloper.bms.modules.crm.api.CrmField
import com.ideasdeveloper.bms.modules.crm.CrmFields
import com.ideasdeveloper.bms.modules.crm.CrmInbox
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmLeadAudit
import com.ideasdeveloper.bms.modules.crm.CrmLeadInput
import com.ideasdeveloper.bms.modules.crm.CrmNames
import com.ideasdeveloper.bms.modules.crm.CrmOutbound
import com.ideasdeveloper.bms.modules.crm.api.CrmScope
import com.ideasdeveloper.bms.modules.crm.api.CrmStage
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.modules.crm.api.StageKind
import com.ideasdeveloper.bms.modules.crm.CrmRepository.bind

/** Lo que antes eran miembros privados de [CrmRepository]: se movio sin cambiar su comportamiento (CRM_EXTENSION_API.md C1.4). */
internal object CrmLeadWrites {
    internal fun insertLead(
        tenant: Connection, entered: CrmLeadInput, stage: CrmStage, actor: CrmActor, chosenCustomerId: UUID?, fields: List<CrmField>, scope: CrmScope?,
        linked: MutableList<CrmAttachments.Change>, deferNotices: Boolean = false, onInserted: ((UUID) -> Unit)? = null,
    ): UUID = transaction(tenant) {
        // target_start and target_end are copied from the mapped date fields (empty without mapping).
        val input = withStayDates(tenant, entered, JsonObject(emptyMap()), fields)
        // A restricted user never links (nor completes the data of) a customer outside their scope: a new one is created instead.
        fun allowed(id: UUID) = acceptCustomer(scope?.let(::customerSearchRestricted) ?: false) { customerInScope(tenant, scope!!, id) }
        val existing = chosenCustomerId?.takeIf { activeCustomer(tenant, it) && allowed(it) }
            ?: matchCustomer(tenant, input.email, input.phone)?.takeIf { allowed(it) }
        // "No tengo el correo" (or an agent): a customer that has none gets the next generic address (CrmGenericEmail), marked "por verificar".
        val wantsGeneric = input.genericEmail && input.email.isEmpty()
        val customerId = existing?.also {
            val generic = if (wantsGeneric && customerEmail(tenant, it).isEmpty()) CrmGenericEmail.next(tenant, input.name) else ""
            CrmInbox.fillMissingContact(tenant, it, input.email.ifEmpty { generic }, input.phone, actor.activity)
            if (generic.isNotEmpty()) CrmGenericEmail.markUnverified(tenant, it)
        } ?: UUID.randomUUID().also { id ->
            val email = if (wantsGeneric) CrmGenericEmail.next(tenant, input.name) else input.email
            tenant.prepareStatement(
                "INSERT INTO customers (id, display_name, primary_email, primary_phone, status, customer_type) VALUES (?, ?, ?, ?, 'prospect', 'crm')"
            ).use { insert ->
                insert.setObject(1, id)
                insert.setString(2, input.name)
                insert.setString(3, email)
                insert.setString(4, input.phone)
                insert.executeUpdate()
            }
            CrmGenericEmail.markUnverified(tenant, id)
            // The customer is born in Clientes: its own history does not show who created it from the CRM.
            CrmAuditRules.customer(
                tenant, actor.activity, id, input.name, ActivityActions.Created, "Creo el cliente ${input.name} desde el CRM.",
                ActivityChanges.created(CrmAuditRules.customerValues(input.name, email, input.phone), CrmAudit.CustomerLabels),
            )
        }
        val id = UUID.randomUUID()
        tenant.prepareStatement(
            """
            INSERT INTO crm_leads (
                customer_id, stage_id, interest_id, source, language, message, details,
                target_start, target_end, estimated_value, follow_up_on, closed_at, id, custom_fields
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CASE WHEN ? THEN CURRENT_TIMESTAMP END, ?, CAST(? AS jsonb))
            """.trimIndent()
        ).use { insert ->
            insert.bind(tenant, listOf(customerId) + leadValues(input) + (stage.kind != StageKind.Open) + id + CrmFields.merge(JsonObject(emptyMap()), input.custom).toString())
            insert.executeUpdate()
        }
        CrmAssignees.add(tenant, id, input.ownerUserIds.orEmpty())
        addActivity(
            tenant, id, "created", "Lead creado en ${stage.name}.", actor, toStage = stage.id,
            audit = CrmLeadAudit.Row(
                ActivityActions.Created, "Creo el lead ${input.name} en la etapa ${stage.name}.",
                CrmAuditRules.leadCreated(
                    mapOf(
                        "name" to input.name, "email" to (if (wantsGeneric) customerEmail(tenant, customerId) else input.email), "phone" to input.phone, "stage" to stage.name, "source" to input.source,
                        "language" to input.language, "message" to input.message, "details" to input.details, "estimatedValue" to input.estimatedValue,
                        "followUpOn" to input.followUpOn, "owners" to input.ownerUserIds.orEmpty().size.takeIf { it > 0 }?.let { "$it usuario(s)" },
                    ),
                    CrmAudit.LeadLabels,
                ) + CrmFields.activityChanges(fields, JsonObject(emptyMap()), CrmFields.merge(JsonObject(emptyMap()), input.custom)),
                label = input.name,
            ),
        )
        linked += linkFiles(tenant, id, input, fields, actor)
        if (deferNotices) CrmDeferredEvents.defer(tenant, id, actor.userId)
        onInserted?.invoke(id)
        id
    }
    /** [input] with the contact data of a shared customer kept: only an email (or generic one) or a phone it did not have is taken from the form. */
    private fun keepSharedContact(lead: CrmLead, input: CrmLeadInput): CrmLeadInput = input.copy(
        name = lead.name,
        email = if (lead.email.isEmpty() || CrmGenericEmail.isGeneric(lead.email)) input.email.ifEmpty { lead.email } else lead.email,
        phone = lead.phone.ifEmpty { input.phone },
    )
    private fun customerEmail(tenant: Connection, id: UUID): String =
        tenant.prepareStatement("SELECT primary_email FROM customers WHERE id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1).orEmpty() else "" }
        }
    private fun activeCustomer(tenant: Connection, id: UUID): Boolean =
        tenant.prepareStatement("SELECT 1 FROM customers WHERE id = ? AND status <> 'archived' AND ${CustomerSql.Visible}").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { it.next() }
        }
    /**
     * Customers that match what is being typed in the new lead form: [query] in the [field] being
     * typed (name contains it, email or phone digits start/contain it), plus any customer that
     * already has exactly the [email] or [phone] of the form, which comes first. Without "see all"
     * only customers with a lead inside the user's [scope] are searched.
     */
    fun customerSuggestions(tenant: Connection, scope: CrmScope, field: String, query: String, email: String, phone: String, limit: Int = 6): List<CustomerSuggestion> {
        fun like(text: String) = text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        val typed = query.trim()
        val typedDigits = typed.filter { it.isDigit() }
        val (typedCondition, typedValue) = when (field) {
            "email" -> "(lower(c.primary_email) LIKE ? AND ${CrmGenericEmail.notGenericSql("c.primary_email")})" to "${like(typed.lowercase())}%"
            "phone" -> "regexp_replace(c.primary_phone, '[^0-9]', '', 'g') LIKE ?" to (if (typedDigits.length >= 3) "%${like(typedDigits)}%" else "")
            else -> "lower(c.display_name) LIKE ?" to "%${like(typed.lowercase())}%"
        }
        // A generic address is a placeholder: neither typed nor exact, it never suggests a customer.
        val exactEmail = CrmGenericEmail.real(email)
        val exactPhone = phoneDigits(phone)
        if (typedValue.isEmpty() && exactEmail.isEmpty() && exactPhone.isEmpty()) return emptyList()
        val exact = "((? <> '' AND lower(c.primary_email) = lower(?) AND ${CrmGenericEmail.notGenericSql("c.primary_email")}) OR (? <> '' AND regexp_replace(c.primary_phone, '[^0-9]', '', 'g') = ?))"
        val restriction = customerScopeSql(scope)
        // The count of open leads only counts the ones inside the scope too (its parameters come first in the statement).
        val visible = if (restriction != null) scope.sqlCondition() else null
        return tenant.prepareStatement(
            """
            SELECT c.id, c.display_name, c.primary_email, c.primary_phone,
                (SELECT count(*) FROM crm_leads l WHERE l.customer_id = c.id AND l.closed_at IS NULL${visible?.let { " AND ${it.first}" }.orEmpty()}) AS open_leads,
                $exact AS exact
            FROM customers c
            WHERE c.status <> 'archived' AND ($exact OR (? <> '' AND $typedCondition))${restriction?.let { " AND ${it.first}" }.orEmpty()}
            ORDER BY exact DESC, c.display_name
            LIMIT ?
            """.trimIndent()
        ).use { statement ->
            val exactValues = listOf(exactEmail, exactEmail, exactPhone, exactPhone)
            statement.bind(tenant, visible?.second.orEmpty() + exactValues + exactValues + listOf(typedValue, typedValue) + restriction?.second.orEmpty() + limit)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(
                        CustomerSuggestion(
                            rows.getObject(1, UUID::class.java), rows.getString(2).orEmpty(), rows.getString(3).orEmpty(), rows.getString(4).orEmpty(),
                            rows.getInt(5), rows.getBoolean(6),
                        )
                    )
                }
            }
        }
    }
    /**
     * Saves the lead form; contact changes are written to the shared customer. Logs what changed. Returns what really
     * changed in the assigned users (to notify the ones added). [CrmLeadInput.ownerUserIds] null leaves them alone;
     * otherwise only the difference between [ownersBefore] (the list the form was drawn with; the lead's current one
     * by default) and the new list is applied, so assignments made meanwhile by somebody else are not undone.
     */
    fun updateLead(
        tenant: Connection,
        lead: CrmLead,
        entered: CrmLeadInput,
        stages: List<CrmStage>,
        names: CrmNames,
        actor: CrmActor,
        fields: List<CrmField> = emptyList(),
        ownersBefore: List<UUID>? = null,
        origin: String = OutboundOrigin.User,
        mergeHistory: Boolean = false,
        confirmed: Boolean = false,
        resetOriginals: Set<String> = emptySet(),
    ): CrmAssignees.Change {
        // A lead that still waits to announce itself (automatic save, CrmDeferredEvents) announces no change: it goes out as new, once.
        val deferred = CrmDeferredEvents.pending(tenant, lead.id)
        val dated = withStayDates(tenant, entered, lead.customFields, fields)
        // While it waits, a customer that was already there is only completed (as fillMissingContact does), never overwritten by what is still being typed.
        val input = if (deferred && CrmLeadRelink.sharedCustomer(tenant, lead)) keepSharedContact(lead, dated) else dated
        // A change of stage that a notice of an automation refuses (no person confirmed it) changes nothing of this save.
        if (!confirmed && !deferred && input.stageId != lead.stageId) {
            stages.firstOrNull { it.id == input.stageId }?.let { target ->
                CrmPreflight.refusal(tenant, lead.copy(name = input.name, email = input.email, phone = input.phone), target, actor)
                    ?.let { throw CrmValidationException(tr("La etapa no se cambio: {0} Corrige el correo del lead y vuelve a mover el lead.", it)) }
            }
        }
        var ownersChange = CrmAssignees.Change(emptyList(), emptyList())
        var stageMoved = false
        var linked = emptyList<CrmAttachments.Change>()
        transaction(tenant) {
        tenant.prepareStatement(
            "UPDATE customers SET display_name = ?, primary_email = ?, primary_phone = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?"
        ).use { update ->
            update.setString(1, input.name)
            update.setString(2, input.email)
            update.setString(3, input.phone)
            update.setObject(4, lead.customerId)
            update.executeUpdate()
        }
        // Clientes' own history does not see what the CRM changes in the customer.
        ActivityChanges.diff(
            CrmAuditRules.customerValues(lead.name, lead.email, lead.phone), CrmAuditRules.customerValues(input.name, input.email, input.phone), CrmAudit.CustomerLabels,
        ).takeIf { it.isNotEmpty() }?.let { changes ->
            CrmAuditRules.customer(tenant, actor.activity, lead.customerId, input.name, ActivityActions.Updated, "Modifico los datos del cliente ${input.name} desde el CRM.", changes)
        }
        // The text the person wrote over a shown original or translation is a new text: its entry goes BEFORE the update that queues it (trigger of V029),
        // in the same transaction, so the job evaluates it from nothing and no old original survives next to it.
        // The translations of the old texts to the readers go with them (RecordTextForm.reset).
        RecordTextForm.reset(tenant, CrmTextSpecs.Lead, lead.id, resetOriginals.map { CrmTextSpecs.storageField(it) }.toSet())
        tenant.prepareStatement(
            """
            UPDATE crm_leads SET stage_id = ?, interest_id = ?, source = ?, language = ?, message = ?, details = ?,
                target_start = ?, target_end = ?, estimated_value = ?, follow_up_on = ?, updated_at = CURRENT_TIMESTAMP
            WHERE id = ?
            """.trimIndent()
        ).use { update ->
            update.bind(tenant, leadValues(input) + lead.id)
            update.executeUpdate()
        }
        if (input.stageId != lead.stageId) {
            stages.firstOrNull { it.id == input.stageId }?.let { stageMoved = applyMove(tenant, lead, it, stages, actor) }
        }
        // A changed end date puts a restored lead back under the exit automation (a stage change does it in moveLead).
        if (!CrmExit.restoreSurvives(lead.stageId, input.stageId, lead.targetEnd, input.targetEnd)) {
            tenant.prepareStatement("UPDATE crm_leads SET restored_at = NULL WHERE id = ?").use { it.setObject(1, lead.id); it.executeUpdate() }
        }
        input.ownerUserIds?.let { wanted ->
            ownersChange = CrmAssignees.apply(tenant, lead.id, CrmAssignees.diff(ownersBefore ?: lead.ownerUserIds, wanted))
            if (!ownersChange.isEmpty) addActivity(
                tenant, lead.id, "owner", ownersActivity(tenant, names, CrmAssignees.of(tenant, lead.id), ownersChange), actor,
                audit = ownersAudit(tenant, lead, names, ownersChange),
            )
        }
        if (input.interestId != lead.interestId) {
            // The interest is one of the fields of the "updated" row below.
            addActivity(tenant, lead.id, "interest", "Interes: ${names.interest(input.interestId)}.", actor, audit = CrmLeadAudit.None)
        }
        if (input.custom.isNotEmpty()) {
            tenant.prepareStatement("UPDATE crm_leads SET custom_fields = CAST(? AS jsonb) WHERE id = ?").use { update ->
                update.setString(1, CrmFields.merge(lead.customFields, input.custom).toString())
                update.setObject(2, lead.id)
                update.executeUpdate()
            }
        }
            val changes = CrmLeadFormAudit.leadChanges(lead, input, fields, names)
            leadChanges(lead, input, fields)?.let {
                val audit = if (changes.isEmpty()) CrmLeadAudit.None else CrmLeadAudit.Row(ActivityActions.Updated, "Modifico el lead ${input.name}.", changes, label = input.name)
                // Automatic save: the previous "updated" row of this user (last 10 minutes) takes the change; the company log still gets its own row.
                if (mergeHistory && CrmHistoryRows.mergeInto(tenant, lead.id, actor, it)) {
                    CrmRepository.recordLeadAudit(tenant, lead.id, "updated", it, actor, audit)
                } else {
                    addActivity(tenant, lead.id, "updated", it, actor, audit = audit)
                }
            }
            // An interest changed on its own (no other field): it still gets its row.
            if (input.interestId != lead.interestId && changes.none { it.field == "interest" }) {
                CrmAudit.lead(tenant, actor.activity, lead.id, input.name, ActivityActions.Updated, { "Cambio el interes del lead $it." }, changes = listOf(ActivityChange.of("interest", "Interes", names.interest(lead.interestId), names.interest(input.interestId))))
            }
            linked = linkFiles(tenant, lead.id, input, fields, actor, input.name)
        }
        // Name, email and phone belong to the customer: they change at once in every company it is shared with.
        CrmCustomerEvents.changed(tenant, lead.customerId)
        // Everything is saved: the automations of the stage change and of the changed fields run now (best effort).
        if (deferred) return ownersChange
        if (stageMoved) CrmAutomationEvents.stageChanged(tenant, lead.id, input.stageId, confirmed)
        val changedFields = changedFieldKeys(lead, input, fields)
        if (changedFields.isNotEmpty()) CrmAutomationEvents.fieldsChanged(tenant, lead.id, changedFields)
        // Notices to the external services (best effort): what changed in the lead and the files that were added.
        CrmOutbound.updated(tenant, lead.id, CrmOutbound.changedKeys(lead, input, fields, ownersBefore), origin)
        CrmOutbound.files(tenant, lead.id, linked, origin)
        return ownersChange
    }
    /** "Campo: antes -> despues" for each changed value of the lead form, or null when nothing changed. */
    // Links the files of each files field sent in the form and records what was added or removed.
    // Returns the changes, so the caller can announce the new files once everything is saved.
    private fun linkFiles(tenant: Connection, leadId: UUID, input: CrmLeadInput, fields: List<CrmField>, actor: CrmActor, leadName: String? = null): List<CrmAttachments.Change> {
        val changes = input.files.map { (key, ids) -> key to CrmAttachments.link(tenant, leadId, key, ids) }
        changes.forEach { (key, change) ->
            val label = if (key == CrmFields.Documents) CrmFields.DocumentsLabel else fields.firstOrNull { it.key == key }?.label ?: key
            attachmentRows(tenant, actor.activity, leadId, leadName, label, change)
        }
        val lines = changes.mapNotNull { (key, change) ->
            val label = if (key == CrmFields.Documents) CrmFields.DocumentsLabel else fields.firstOrNull { it.key == key }?.label ?: key
            CrmAttachments.describe(label, change)
        }
        if (lines.isNotEmpty()) addActivity(tenant, leadId, "files", lines.joinToString("\n"), actor, audit = CrmLeadAudit.None)
        return changes.map { it.second }
    }
    fun moveLead(tenant: Connection, lead: CrmLead, stage: CrmStage, stages: List<CrmStage>, actor: CrmActor, origin: String, confirmed: Boolean) {
        if (!confirmed) CrmPreflight.refusal(tenant, lead, stage, actor)?.let { throw CrmValidationException(tr("La etapa no se cambio: {0} Corrige el correo del lead y vuelve a mover el lead.", it)) }
        // Moved: the "cambio a una etapa" automations run (best effort). A caller inside a transaction uses [applyMove] and fires them after committing.
        if (applyMove(tenant, lead, stage, stages, actor)) {
            CrmAutomationEvents.stageChanged(tenant, lead.id, stage.id, confirmed)
            // The notice to the external services (best effort; the queue uses a savepoint if the caller's transaction is open).
            CrmOutbound.updated(tenant, lead.id, listOf(CrmOutboundKeys.Stage), origin)
        }
    }

    /** [moveLead] without the automations; true when the lead really changed stage (or closed state). */
    internal fun applyMove(tenant: Connection, lead: CrmLead, stage: CrmStage, stages: List<CrmStage>, actor: CrmActor): Boolean {
        // Archived leads sit outside the stages (a stage change would mix them back into the pipeline).
        if (lead.archivedAt != null) throw CrmValidationException(tr("Restaura el lead antes de moverlo."))
        if (stage.id == lead.stageId && lead.closedAt == null == (stage.kind == StageKind.Open)) return false
        // The new stage, its history and its log row (and the sale of a won lead) are saved together.
        return CrmAudit.atomically(tenant) { moveRows(tenant, lead, stage, stages, actor) }
    }
    private fun moveRows(tenant: Connection, lead: CrmLead, stage: CrmStage, stages: List<CrmStage>, actor: CrmActor): Boolean {
        tenant.prepareStatement(
            """
            UPDATE crm_leads SET stage_id = ?, stage_changed_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP, restored_at = NULL,
                closed_at = CASE WHEN ? THEN NULL ELSE COALESCE(closed_at, CURRENT_TIMESTAMP) END
            WHERE id = ?
            """.trimIndent()
        ).use { update ->
            update.setObject(1, stage.id)
            update.setBoolean(2, stage.kind == StageKind.Open)
            update.setObject(3, lead.id)
            update.executeUpdate()
        }
        val from = stages.firstOrNull { it.id == lead.stageId }?.name ?: "otra etapa"
        addActivity(tenant, lead.id, "stage", "$from -> ${stage.name}", actor, fromStage = lead.stageId, toStage = stage.id)
        // A won lead is a sale: it goes to the customer's history of the company, with a link to the lead.
        if (stage.kind == StageKind.Won && stages.firstOrNull { it.id == lead.stageId }?.kind != StageKind.Won) {
            CrmCustomerEvents.won(tenant, lead, actor)
        }
        return stage.id != lead.stageId
    }
    internal fun assignSaved(tenant: Connection, lead: CrmLead, mode: CrmAssignees.Mode, ids: Collection<UUID>, names: CrmNames, actor: CrmActor, suffix: String): CrmAssignees.Change = transaction(tenant) {
        val change = when (mode) {
            CrmAssignees.Mode.Add -> CrmAssignees.Change(CrmAssignees.add(tenant, lead.id, ids), emptyList())
            CrmAssignees.Mode.Remove -> CrmAssignees.Change(emptyList(), CrmAssignees.remove(tenant, lead.id, ids))
            CrmAssignees.Mode.Replace -> CrmAssignees.replace(tenant, lead.id, ids)
        }
        if (!change.isEmpty) {
            tenant.prepareStatement("UPDATE crm_leads SET updated_at = CURRENT_TIMESTAMP WHERE id = ?").use { it.setObject(1, lead.id); it.executeUpdate() }
            addActivity(
                tenant, lead.id, "owner", ownersActivity(tenant, names, CrmAssignees.of(tenant, lead.id), change, suffix), actor,
                audit = ownersAudit(tenant, lead, names, change),
            )
        }
        change
    }
    /** "Assigned" row: who the lead had and who it has now, by name. */
    private fun ownersAudit(tenant: Connection, lead: CrmLead, names: CrmNames, change: CrmAssignees.Change): CrmLeadAudit.Row {
        val now = CrmAssignees.of(tenant, lead.id)
        return CrmLeadAudit.Row(
            ActivityActions.Assigned, "Cambio los asignados del lead ${lead.name}.",
            listOf(ActivityChange.of("owners", "Asignados", ownersText(tenant, names, lead.ownerUserIds), ownersText(tenant, names, now))),
            label = lead.name,
        )
    }
    private fun ownersText(tenant: Connection, names: CrmNames, ids: Collection<UUID>): String? = ids.takeIf { it.isNotEmpty() }?.let { displayNames(tenant, names, it) }
    internal fun resolveSaved(tenant: Connection, lead: CrmLead, approve: Boolean, names: CrmNames, actor: CrmActor): SuggestionResult = transaction(tenant) {
        val suggested = lead.suggestedOwnerUserId ?: return@transaction SuggestionResult(null, false)
        val noAccess = CrmAssignees.suggestionLacksAccess(approve, suggested) { names.knows(it) }
        tenant.prepareStatement("UPDATE crm_leads SET suggested_owner_user_id = NULL, updated_at = CURRENT_TIMESTAMP WHERE id = ?").use { update ->
            update.setObject(1, lead.id)
            update.executeUpdate()
        }
        val added = if (approve && !noAccess) CrmAssignees.add(tenant, lead.id, listOf(suggested)).firstOrNull() else null
        addActivity(
            tenant, lead.id, "owner",
            when {
                noAccess -> "Sugerencia de ${displayNames(tenant, names, listOf(suggested))} descartada: el usuario ya no tiene acceso."
                approve -> "Asignado: ${names.user(suggested)} (sugerencia aprobada)."
                else -> "Sugerencia de ${names.user(suggested)} descartada."
            },
            actor,
            audit = CrmLeadAudit.Row(
                ActivityActions.Assigned,
                when {
                    noAccess || !approve -> "Descarto la sugerencia de asignado del lead ${lead.name}."
                    else -> "Aprobo la sugerencia de asignado del lead ${lead.name}."
                },
                listOf(ActivityChange.of("suggestedOwner", "Usuario sugerido", displayNames(tenant, names, listOf(suggested)), if (added != null) "Asignado" else "Descartado")),
                label = lead.name,
            ),
        )
        SuggestionResult(added, noAccess)
    }
    private fun leadValues(input: CrmLeadInput): List<Any?> = listOf(
        input.stageId, input.interestId, input.source, input.language, input.message, input.details,
        input.targetStart, input.targetEnd, input.estimatedValue, input.followUpOn,
    )
}
