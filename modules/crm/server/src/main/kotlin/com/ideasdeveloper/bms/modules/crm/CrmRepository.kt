package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.modules.crm.people.CrmGenericEmail
import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.activity.ActivityChanges
import com.ideasdeveloper.bms.server.i18n.TextOriginals
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.CustomerSql
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.preferences.ModulePreferences
import com.ideasdeveloper.bms.server.outbound.OutboundOrigin
import com.ideasdeveloper.bms.server.modules.UserIdentity
import kotlinx.serialization.json.JsonObject
import java.math.BigDecimal
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.LocalDate
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.leads.CrmLeadWrites.insertLead
import com.ideasdeveloper.bms.modules.crm.leads.CrmLeadWrites.applyMove
import com.ideasdeveloper.bms.modules.crm.leads.CrmLeadWrites.assignSaved
import com.ideasdeveloper.bms.modules.crm.leads.CrmLeadWrites.resolveSaved
import com.ideasdeveloper.bms.modules.crm.leads.CrmLeadQueries.where
import com.ideasdeveloper.bms.modules.crm.leads.CrmLeadQueries
import com.ideasdeveloper.bms.modules.crm.leads.CrmLeadWrites
import com.ideasdeveloper.bms.modules.crm.automation.CrmAutomationEvents
import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmField
import com.ideasdeveloper.bms.modules.crm.api.CrmFieldType
import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmLeadAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmLeadFilter
import com.ideasdeveloper.bms.modules.crm.api.CrmScope
import com.ideasdeveloper.bms.modules.crm.api.CrmStage
import com.ideasdeveloper.bms.modules.crm.api.CrmUser
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.modules.crm.api.StageKind
import com.ideasdeveloper.bms.modules.crm.api.StageTone
import com.ideasdeveloper.bms.modules.crm.leads.CrmAuditRules

/** Tenant database access of the CRM. Every lead query applies the caller's [CrmScope]. */
object CrmRepository {
    internal const val LeadColumns = """
        l.id, l.customer_id, c.display_name, c.primary_email, c.primary_phone, c.customer_code, l.stage_id, l.interest_id,
        ${CrmAssignees.ListSql} AS owner_ids, l.source, l.language, l.message, l.details, l.target_start, l.target_end,
        l.estimated_value, l.follow_up_on, l.stage_changed_at, l.closed_at, l.created_at, l.suggested_owner_user_id, l.review_reason, l.archived_at, l.restored_at,
        l.custom_fields::text AS custom_fields, l.import_key
    """
    internal const val LeadFrom = "FROM crm_leads l JOIN customers c ON c.id = l.customer_id"

    // ---- Settings, stages and interests ----

    fun interestsEnabled(tenant: Connection): Boolean =
        tenant.prepareStatement("SELECT interests_enabled FROM crm_settings WHERE id = 1").use { query ->
            query.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
        }

    fun setInterestsEnabled(tenant: Connection, enabled: Boolean, actor: ActivityActor) = CrmAudit.atomically(tenant) {
        val before = interestsEnabled(tenant)
        tenant.prepareStatement(
            "INSERT INTO crm_settings (id, interests_enabled) VALUES (1, ?) ON CONFLICT (id) DO UPDATE SET interests_enabled = EXCLUDED.interests_enabled, updated_at = CURRENT_TIMESTAMP"
        ).use { it.setBoolean(1, enabled); it.executeUpdate() }
        CrmAudit.settingsChanged(
            tenant, actor, "Intereses", if (enabled) "Activo los intereses del CRM." else "Desactivo los intereses del CRM.",
            mapOf("enabled" to before), mapOf("enabled" to enabled), mapOf("enabled" to "Intereses activados"),
        )
    }

    fun stages(tenant: Connection): List<CrmStage> =
        tenant.prepareStatement("SELECT id, name, kind, tone, position, color FROM crm_stages ORDER BY position, name").use { query ->
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(
                        CrmStage(
                            rows.getObject("id", UUID::class.java), rows.getString("name"),
                            StageKind.fromId(rows.getString("kind")), StageTone.fromId(rows.getString("tone")), rows.getInt("position"), rows.getString("color"),
                        )
                    )
                }
            }
        }

    private val StageLabels = linkedMapOf("name" to "Nombre", "kind" to "Tipo", "tone" to "Color", "color" to "Color en la lista", "position" to "Posicion")

    private fun stageValues(stage: CrmStage) = mapOf("name" to stage.name, "kind" to stage.kind.label, "tone" to stage.tone.label, "color" to CrmStageColors.label(stage.color), "position" to stage.position)

    fun saveStage(tenant: Connection, id: UUID?, input: CrmStageInput, actor: ActivityActor) = CrmAudit.atomically(tenant) {
        val before = id?.let { stages(tenant).firstOrNull { stage -> stage.id == it } }
        val savedId = id ?: UUID.randomUUID()
        val sql = if (id == null) {
            "INSERT INTO crm_stages (name, kind, tone, position, color, id) VALUES (?, ?, ?, ?, ?, ?)"
        } else {
            "UPDATE crm_stages SET name = ?, kind = ?, tone = ?, position = ?, color = ? WHERE id = ?"
        }
        tenant.prepareStatement(sql).use { statement ->
            statement.setString(1, input.name)
            statement.setString(2, input.kind.id)
            statement.setString(3, input.tone.id)
            statement.setInt(4, input.position)
            statement.setString(5, input.color)
            statement.setObject(6, savedId)
            if (statement.executeUpdate() != 1) throw CrmValidationException(tr("Esa etapa ya no existe."))
        }
        CrmAudit.saved(
            tenant, actor, "stage", savedId.toString(), input.name, "la etapa", before?.let(::stageValues),
            mapOf("name" to input.name, "kind" to input.kind.label, "tone" to input.tone.label, "color" to CrmStageColors.label(input.color), "position" to input.position), StageLabels,
        )
        // Leads keep their closing date in line with the kind of the stage they are in.
        if (id != null) tenant.prepareStatement(
            """
            UPDATE crm_leads SET closed_at = CASE WHEN ? = 'open' THEN NULL ELSE COALESCE(closed_at, CURRENT_TIMESTAMP) END
            WHERE stage_id = ?
            """.trimIndent()
        ).use { it.setString(1, input.kind.id); it.setObject(2, id); it.executeUpdate() }
    }

    fun stageLeadCount(tenant: Connection, id: UUID): Int =
        tenant.prepareStatement("SELECT count(*) FROM crm_leads WHERE stage_id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
        }

    // Only stages without leads can be deleted, so no lead is left without a stage.
    fun deleteStage(tenant: Connection, id: UUID, actor: ActivityActor): Boolean {
        if (stageLeadCount(tenant, id) > 0) throw CrmValidationException(tr("Mueve primero los leads de esta etapa a otra."))
        return CrmAudit.atomically(tenant) {
            val old = stages(tenant).firstOrNull { it.id == id }
            // The exit automation forgets the stage; without stages left it is switched off.
            tenant.prepareStatement(
                "UPDATE crm_settings SET exit_enabled = exit_enabled AND cardinality(array_remove(exit_stage_ids, ?)) > 0, exit_stage_ids = array_remove(exit_stage_ids, ?) WHERE id = 1"
            ).use { it.setObject(1, id); it.setObject(2, id); it.executeUpdate() }
            // The row goes before the stage disappears.
            if (old != null) CrmAudit.removed(tenant, actor, "stage", id.toString(), old.name, "la etapa", stageValues(old), StageLabels)
            tenant.prepareStatement("DELETE FROM crm_stages WHERE id = ?").use { it.setObject(1, id); it.executeUpdate() == 1 }
        }
    }

    fun leadCount(tenant: Connection): Int =
        tenant.prepareStatement("SELECT count(*) FROM crm_leads").use { query -> query.executeQuery().use { rows -> rows.next(); rows.getInt(1) } }

    // Replaces every stage with a template. Only allowed while the company has no leads.
    fun applyTemplate(tenant: Connection, template: CrmTemplates.Template, actor: ActivityActor) = CrmAudit.atomically(tenant) {
        if (leadCount(tenant) > 0) throw CrmValidationException(tr("Las plantillas solo se aplican mientras no hay leads."))
        val replaced = stages(tenant)
        CrmAudit.record(
            tenant, actor, "stage", null, template.label, ActivityActions.SettingsChanged, "Aplico la plantilla de etapas ${template.label}.",
            listOf(ActivityChange("stages", "Etapas", replaced.joinToString(", ") { it.name }.ifEmpty { null }, template.stages.joinToString(", ") { it.name })),
        )
        tenant.prepareStatement("DELETE FROM crm_stages").use { it.executeUpdate() }
        // The old stages are gone: the exit automation starts over.
        tenant.prepareStatement("UPDATE crm_settings SET exit_enabled = FALSE, exit_stage_ids = '{}' WHERE id = 1").use { it.executeUpdate() }
        template.stages.forEach { stage ->
            tenant.prepareStatement("INSERT INTO crm_stages (name, kind, tone, position, id) VALUES (?, ?, ?, ?, ?)").use { insert ->
                insert.setString(1, stage.name)
                insert.setString(2, stage.kind.id)
                insert.setString(3, stage.tone.id)
                insert.setInt(4, stage.position)
                insert.setObject(5, UUID.randomUUID())
                insert.executeUpdate()
            }
        }
    }

    fun interests(tenant: Connection): List<CrmInterest> =
        tenant.prepareStatement("SELECT id, name, position FROM crm_interests ORDER BY position, name").use { query ->
            query.executeQuery().use { rows ->
                buildList { while (rows.next()) add(CrmInterest(rows.getObject("id", UUID::class.java), rows.getString("name"), rows.getInt("position"))) }
            }
        }

    fun saveInterest(tenant: Connection, id: UUID?, name: String, actor: ActivityActor) = CrmAudit.atomically(tenant) {
        val before = id?.let { interests(tenant).firstOrNull { interest -> interest.id == it } }
        val savedId = id ?: UUID.randomUUID()
        val updated = if (id == null) {
            tenant.prepareStatement("INSERT INTO crm_interests (id, name, position) SELECT ?, ?, COALESCE(max(position) + 1, 0) FROM crm_interests").use {
                it.setObject(1, savedId); it.setString(2, name); it.executeUpdate()
            }
        } else {
            tenant.prepareStatement("UPDATE crm_interests SET name = ? WHERE id = ?").use { it.setString(1, name); it.setObject(2, id); it.executeUpdate() }
        }
        if (updated != 1) throw CrmValidationException(tr("Ese interes ya no existe."))
        CrmAudit.saved(tenant, actor, "interest", savedId.toString(), name, "el interes", before?.let { mapOf("name" to it.name) }, mapOf("name" to name), mapOf("name" to "Nombre"))
    }

    // The leads of a deleted interest go back to the reception inbox.
    fun deleteInterest(tenant: Connection, id: UUID, actor: ActivityActor): Boolean = CrmAudit.atomically(tenant) {
        interests(tenant).firstOrNull { it.id == id }?.let { old ->
            CrmAudit.removed(tenant, actor, "interest", id.toString(), old.name, "el interes", mapOf("name" to old.name), mapOf("name" to "Nombre"))
        }
        tenant.prepareStatement("DELETE FROM crm_interests WHERE id = ?").use { it.setObject(1, id); it.executeUpdate() == 1 }
    }

    fun userInterests(tenant: Connection): Map<UUID, Set<UUID>> =
        tenant.prepareStatement("SELECT user_id, interest_id FROM crm_user_interests").use { query ->
            query.executeQuery().use { rows ->
                buildMap<UUID, MutableSet<UUID>> {
                    while (rows.next()) getOrPut(rows.getObject(1, UUID::class.java)) { mutableSetOf() } += rows.getObject(2, UUID::class.java)
                }
            }
        }

    fun setUserInterests(tenant: Connection, userId: UUID, interests: Set<UUID>, actor: ActivityActor, userName: String = "") = CrmAudit.atomically(tenant) {
        val names = this@CrmRepository.interests(tenant).associate { it.id to it.name }
        val before = userInterests(tenant)[userId].orEmpty()
        fun shown(ids: Collection<UUID>) = ids.map { names[it] ?: it.toString() }.sorted()
        CrmAudit.settingsChanged(
            tenant, actor, "Intereses de usuarios", "Cambio los intereses de ${userName.ifBlank { "un usuario" }}.",
            mapOf("interests" to shown(before)), mapOf("interests" to shown(interests)), mapOf("interests" to "Intereses de ${userName.ifBlank { "un usuario" }}"),
        )
        tenant.prepareStatement("DELETE FROM crm_user_interests WHERE user_id = ?").use { it.setObject(1, userId); it.executeUpdate() }
        tenant.prepareStatement("INSERT INTO crm_user_interests (user_id, interest_id) VALUES (?, ?)").use { insert ->
            interests.forEach { interest ->
                insert.setObject(1, userId)
                insert.setObject(2, interest)
                insert.addBatch()
            }
            insert.executeBatch()
        }
    }

    // "Mostrar archivados" of the lead views, remembered per user.
    fun showArchived(tenant: Connection, userId: UUID): Boolean =
        tenant.prepareStatement("SELECT show_archived FROM crm_user_settings WHERE user_id = ?").use { query ->
            query.setObject(1, userId)
            query.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
        }

    // Last view of "Leads" the person used ("pipeline" or "list"); the pipeline until they choose. Kept by the Core's generic preferences
    // (ModulePreferences: per company user or per server person, the server owner included); crm_user_settings.leads_view, where it was kept
    // before, is only read for a company user the generic one has nothing for yet.
    fun leadsView(tenant: Connection, permissions: ModulePermissions): String {
        ModulePreferences.get(tenant, permissions, LeadsViewKey)?.takeIf { it in CrmScreens.leadViewIds }?.let { return it }
        val userId = permissions.userId?.takeUnless { permissions.serverOwner } ?: return CrmScreens.ViewPipeline
        return leadsView(tenant, userId)
    }

    fun setLeadsView(tenant: Connection, permissions: ModulePermissions, value: String) {
        ModulePreferences.set(tenant, permissions, LeadsViewKey, value)
    }

    private const val LeadsViewKey = "crm.leads_view"

    // The old column (V016): the fallback for what the generic preference does not have yet.
    private fun leadsView(tenant: Connection, userId: UUID): String =
        tenant.prepareStatement("SELECT leads_view FROM crm_user_settings WHERE user_id = ?").use { query ->
            query.setObject(1, userId)
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else CrmScreens.ViewPipeline }
        }

    fun setShowArchived(tenant: Connection, userId: UUID, value: Boolean) {
        tenant.prepareStatement(
            "INSERT INTO crm_user_settings (user_id, show_archived) VALUES (?, ?) ON CONFLICT (user_id) DO UPDATE SET show_archived = EXCLUDED.show_archived"
        ).use { upsert ->
            upsert.setObject(1, userId)
            upsert.setBoolean(2, value)
            upsert.executeUpdate()
        }
    }

    // Users that can own leads: active and either business owner or holder of a CRM permission.
    fun users(tenant: Connection): List<CrmUser> = tenant.prepareStatement(
        """
        SELECT users.id, users.postgres_role, COALESCE(users.email, '')
        FROM application_users users
        WHERE users.is_active
          AND (EXISTS (SELECT 1 FROM business_owner owner WHERE owner.user_id = users.id)
               OR EXISTS (SELECT 1 FROM application_user_permissions granted
                          WHERE granted.user_id = users.id AND granted.permission_id LIKE 'crm.%'))
        ORDER BY users.postgres_role
        """.trimIndent()
    ).use { query ->
        query.executeQuery().use { rows -> buildList { while (rows.next()) add(CrmUser(rows.getObject(1, UUID::class.java), rows.getString(2), rows.getString(3))) } }
    }

    /** Users that can be mentioned in a note: active, business owner or holder of the CRM view permission (they open the CRM). */
    fun mentionableUsers(tenant: Connection): List<CrmUser> = tenant.prepareStatement(
        """
        SELECT users.id, users.postgres_role, COALESCE(users.email, '')
        FROM application_users users
        WHERE users.is_active
          AND (EXISTS (SELECT 1 FROM business_owner owner WHERE owner.user_id = users.id)
               OR EXISTS (SELECT 1 FROM application_user_permissions granted
                          WHERE granted.user_id = users.id AND granted.permission_id = '${CrmScreens.View}'))
        ORDER BY users.postgres_role
        """.trimIndent()
    ).use { query ->
        query.executeQuery().use { rows -> buildList { while (rows.next()) add(CrmUser(rows.getObject(1, UUID::class.java), rows.getString(2), rows.getString(3))) } }
    }

    fun scope(tenant: Connection, permissions: ModulePermissions): CrmScope {
        val userId = permissions.userId?.takeUnless { permissions.serverOwner }
        val interests = userId?.let { userInterests(tenant)[it] }.orEmpty()
        return CrmScope(
            userId = userId,
            seesAll = permissions.has(CrmScreens.SeeAll),
            reception = permissions.has(CrmScreens.Reception),
            interestsEnabled = interestsEnabled(tenant),
            interests = interests,
        )
    }

    // [identity]: ModuleAccessService.userIdentity, so changes show the user's name.
    fun actor(tenant: Connection, permissions: ModulePermissions, identity: UserIdentity? = null): CrmActor {
        if (permissions.serverOwner || permissions.userId == null) {
            return CrmActor(null, identity?.let { "${it.name} (dueno del servidor)" } ?: "Dueno del servidor", permissions.activityActor)
        }
        identity?.let { return CrmActor(permissions.userId, it.name, permissions.activityActor) }
        val name = tenant.prepareStatement("SELECT postgres_role FROM application_users WHERE id = ?").use { query ->
            query.setObject(1, permissions.userId)
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
        return CrmActor(permissions.userId, name ?: "Usuario", permissions.activityActor)
    }

    // ---- Leads ----

    fun leads(tenant: Connection, scope: CrmScope, filter: CrmLeadFilter, limit: Int, offset: Int): List<CrmLead> {
        val (condition, params) = where(scope, filter)
        // Archived leads: the most recently archived first (crm_leads_archived_idx).
        val order = if (filter.archived) "l.updated_at DESC" else "l.created_at DESC"
        return tenant.prepareStatement("SELECT $LeadColumns $LeadFrom WHERE $condition ORDER BY $order LIMIT ? OFFSET ?").use { query ->
            query.bind(tenant, params + limit + offset)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.lead()) } }
        }
    }

    fun count(tenant: Connection, scope: CrmScope, filter: CrmLeadFilter): Int {
        val (condition, params) = where(scope, filter)
        return tenant.prepareStatement("SELECT count(*) $LeadFrom WHERE $condition").use { query ->
            query.bind(tenant, params)
            query.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
        }
    }

    // The most recently moved [perStage] leads of each stage and the total per stage.
    fun board(tenant: Connection, scope: CrmScope, filter: CrmLeadFilter, perStage: Int) : Pair<Map<UUID, List<CrmLead>>, Map<UUID, Int>> = CrmLeadQueries.board(tenant, scope, filter, perStage)

    // Open leads with a follow-up up to [until] (overdue ones included), soonest first.
    fun followUps(tenant: Connection, scope: CrmScope, filter: CrmLeadFilter, until: LocalDate, limit: Int): List<CrmLead> {
        val (condition, params) = where(scope, filter.copy(openOnly = true))
        return tenant.prepareStatement(
            "SELECT $LeadColumns $LeadFrom WHERE $condition AND l.follow_up_on IS NOT NULL AND l.follow_up_on <= ? ORDER BY l.follow_up_on, c.display_name LIMIT ?"
        ).use { query ->
            query.bind(tenant, params + until + limit)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.lead()) } }
        }
    }

    fun lead(tenant: Connection, id: UUID): CrmLead? =
        tenant.prepareStatement("SELECT $LeadColumns $LeadFrom WHERE l.id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { rows -> if (rows.next()) rows.lead() else null }
        }

    /**
     * Creates a lead for an existing customer when there is one, in this order: [chosenCustomerId] (chosen
     * from the suggestions of the form), the same email, the same phone (compared by its digits).
     * The customer keeps its data; only an email or phone it did not have yet is added. Without a
     * match a new prospect customer is created in Clientes.
     */
    fun createLead(
        tenant: Connection, entered: CrmLeadInput, stage: CrmStage, actor: CrmActor, chosenCustomerId: UUID? = null, fields: List<CrmField> = emptyList(),
        scope: CrmScope? = null,
        origin: String = OutboundOrigin.User,
        deferNotices: Boolean = false, // automatic save: the notices wait until the form is left or 2 minutes pass (CrmDeferredEvents)
        onInserted: ((UUID) -> Unit)? = null, // inside the transaction of the insert (the key of the automatic save is marked there)
    ): UUID {
        val linked = mutableListOf<CrmAttachments.Change>()
        return insertLead(tenant, entered, stage, actor, chosenCustomerId, fields, scope, linked, deferNotices, onInserted).also { id ->
            if (deferNotices) return@also
            // Once saved: the "lead creado" automations (best effort, never fails the creation).
            CrmAutomationEvents.leadCreated(tenant, id)
            // And the notices to the external services (best effort): the lead, then its files.
            CrmOutbound.created(tenant, id, origin)
            CrmOutbound.files(tenant, id, linked, origin)
        }
    }

    // Digits of a phone; shorter than 7 digits it is too ambiguous to match on.
    fun phoneDigits(phone: String): String = phone.filter { it.isDigit() }.takeIf { it.length >= 7 }.orEmpty()

    /** The oldest active customer with this email or, failing that, this phone (by its digits). */
    fun matchCustomer(tenant: Connection, email: String, phone: String): UUID? {
        fun first(condition: String, value: String): UUID? =
            tenant.prepareStatement("SELECT id FROM customers WHERE $condition AND status <> 'archived' AND ${CustomerSql.Visible} ORDER BY created_at LIMIT 1").use { query ->
                query.setString(1, value)
                query.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null }
            }
        val digits = phoneDigits(phone)
        // A generic address (CrmGenericEmail) is a placeholder, not a person's: it never matches a customer.
        return email.trim().takeIf { it.isNotEmpty() && !CrmGenericEmail.isGeneric(it) }?.let { first("lower(primary_email) = lower(?) AND ${CrmGenericEmail.notGenericSql("primary_email")}", it) }
            ?: digits.takeIf { it.isNotEmpty() }?.let { first("regexp_replace(primary_phone, '[^0-9]', '', 'g') = ?", it) }
    }

    // Never carries the customer code: it is the credential of the WiFi portal, not something a lead form may show.
    data class CustomerSuggestion(val id: UUID, val name: String, val email: String, val phone: String, val openLeads: Int, val exact: Boolean)

    /** Whether the customer search must be limited to customers with a lead inside the user's scope (only "see all" searches every customer). */
    fun customerSearchRestricted(scope: CrmScope): Boolean = !scope.seesAll

    /**
     * Extra SQL condition over customers aliased "c" that keeps only the ones with at least one lead inside [scope]
     * (the same predicate as the lead list, [CrmScope.sqlCondition]); null when the search is not restricted.
     */
    fun customerScopeSql(scope: CrmScope): Pair<String, List<Any>>? {
        if (!customerSearchRestricted(scope)) return null
        val (visible, params) = scope.sqlCondition()
        return "EXISTS (SELECT 1 FROM crm_leads l WHERE l.customer_id = c.id AND $visible)" to params
    }

    /** Pure decision: a customer found for a new lead is used when the user is not restricted or the customer is inside their scope ([inScope] only runs then). */
    fun acceptCustomer(restricted: Boolean, inScope: () -> Boolean): Boolean = !restricted || inScope()

    /** Whether [customerId] may be linked to a new lead by this user: any customer for "see all", otherwise one with a lead in their scope. */
    fun customerInScope(tenant: Connection, scope: CrmScope, customerId: UUID): Boolean {
        val (condition, params) = customerScopeSql(scope) ?: ("TRUE" to emptyList())
        return tenant.prepareStatement("SELECT 1 FROM customers c WHERE c.id = ? AND c.status <> 'archived' AND $condition").use { statement ->
            statement.bind(tenant, listOf<Any>(customerId) + params)
            statement.executeQuery().use { it.next() }
        }
    }

    /**
     * Customers that match what is being typed in the new lead form: [query] in the [field] being
     * typed (name contains it, email or phone digits start/contain it), plus any customer that
     * already has exactly the [email] or [phone] of the form, which comes first. Without "see all"
     * only customers with a lead inside the user's [scope] are searched.
     */
    fun customerSuggestions(tenant: Connection, scope: CrmScope, field: String, query: String, email: String, phone: String, limit: Int = 6) : List<CustomerSuggestion> = CrmLeadWrites.customerSuggestions(tenant, scope, field, query, email, phone, limit)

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
        // Automatic save: the "Modificado" row joins the user's previous one of the last 10 minutes (CrmHistoryMerge).
        mergeHistory: Boolean = false, confirmed: Boolean = false, // confirmed: a person confirmed the notices of CrmPreflight
        // The free text a person wrote over what the form showed in their language: its entry of text_original goes in the same transaction (RecordTextShown).
        resetOriginals: Set<String> = emptySet(),
    ) : CrmAssignees.Change = CrmLeadWrites.updateLead(tenant, lead, entered, stages, names, actor, fields, ownersBefore, origin, mergeHistory, confirmed, resetOriginals)

    /** Keys of the custom fields (and of the follow-up date) whose value this save changes: the ones a "field changed" automation watches. */
    fun changedFieldKeys(lead: CrmLead, input: CrmLeadInput, fields: List<CrmField>): List<String> {
        val after = CrmFields.merge(lead.customFields, input.custom)
        val custom = fields.filter { it.type != CrmFieldType.Files && it.type != CrmFieldType.Button && CrmFields.display(lead.customFields[it.key]) != CrmFields.display(after[it.key]) }.map { it.key }
        return custom + listOfNotNull(CrmAutomationRefs.FollowUpField.takeIf { lead.followUpOn != input.followUpOn })
    }

    /** One "attachment added" and one "attachment removed" row for what a files field gained or lost: names and sizes, never the content. */
    fun attachmentRows(tenant: Connection, actor: ActivityActor, leadId: UUID, leadName: String?, fieldLabel: String, change: CrmAttachments.Change) {
        if (change.addedFiles.isNotEmpty() || change.added.isNotEmpty()) {
            val files = change.addedFiles.map { "${it.name} (${CrmAttachments.sizeText(it.size)})" }.ifEmpty { change.added }
            CrmAudit.lead(
                tenant, actor, leadId, leadName, ActivityActions.AttachmentAdded, { "Agrego ${files.size} archivo(s) a $fieldLabel del lead $it." },
                files.map { ActivityChange("file", "Archivo", null, it) },
            )
        }
        if (change.removed.isNotEmpty()) {
            CrmAudit.lead(
                tenant, actor, leadId, leadName, ActivityActions.AttachmentRemoved, { "Quito ${change.removed.size} archivo(s) de $fieldLabel del lead $it." },
                change.removed.map { ActivityChange("file", "Archivo", it, null) },
            )
        }
    }

    fun leadChanges(lead: CrmLead, input: CrmLeadInput, fields: List<CrmField> = emptyList()): String? {
        fun shown(value: Any?) = value?.toString()?.takeIf { it.isNotBlank() } ?: "(vacio)"
        val lines = buildList {
            fun compare(label: String, before: Any?, after: Any?) {
                if (before != after) add("$label: ${shown(before)} -> ${shown(after)}")
            }
            compare("Nombre", lead.name, input.name)
            compare("Correo", lead.email, input.email)
            compare("Telefono", lead.phone, input.phone)
            compare("Origen", lead.source, input.source)
            compare("Idioma", lead.language, input.language)
            // Long texts would flood the history: only say they changed.
            if (lead.message != input.message) add("Mensaje modificado")
            if (lead.details != input.details) add("Detalles modificados")
            // The dates are custom fields now: their changes are listed with the label of the field (CrmFields.changes).
            compare("Valor estimado", lead.estimatedValue?.stripTrailingZeros()?.toPlainString(), input.estimatedValue?.stripTrailingZeros()?.toPlainString())
            compare("Seguimiento", lead.followUpOn, input.followUpOn)
        }
        val custom = CrmFields.changes(fields, lead.customFields, CrmFields.merge(lead.customFields, input.custom))
        return (lines + custom).takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    // Moves a lead to another stage, records the stage history and keeps closed_at in line with the stage kind.
    /**
     * With rooms chosen in the reservations extension a lead is won by confirming the reservation, not by moving it: true when moving
     * [leadId] to [stage] must be refused for that reason. Shared by the pipeline drag and the bulk move.
     */
    fun wonNeedsReservation(tenant: Connection, leadId: UUID, stage: CrmStage): Boolean {
        if (stage.kind != StageKind.Won) return false
        val pendingRooms = CrmHost.chosenRooms(tenant, leadId).isNotEmpty()
        val reserved = CrmHost.reservationsForLead(tenant, leadId).any { it.status !in setOf("canceled", "no_show") }
        return pendingRooms && !reserved
    }

    // Moves a lead to another stage (the automations of the stage run after it; without a person to confirm, a notice of one of their actions refuses it: CrmPreflight).
    fun moveLead(tenant: Connection, lead: CrmLead, stage: CrmStage, stages: List<CrmStage>, actor: CrmActor, origin: String = OutboundOrigin.User, confirmed: Boolean = false) =
        CrmLeadWrites.moveLead(tenant, lead, stage, stages, actor, origin, confirmed)

    /**
     * Brings an archived lead back: it keeps the stage it had and its closed_at. Idempotent: returns false
     * (and writes nothing) when the lead was not archived. Reservations and imports never call this.
     */
    fun restoreLead(tenant: Connection, leadId: UUID, actor: CrmActor): Boolean = transaction(tenant) {
        val restored = tenant.prepareStatement(
            "UPDATE crm_leads SET archived_at = NULL, restored_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP WHERE id = ? AND archived_at IS NOT NULL"
        ).use { update -> update.setObject(1, leadId); update.executeUpdate() } > 0
        if (restored) addActivity(
            tenant, leadId, "updated", "Lead restaurado.", actor,
            audit = CrmLeadAudit.Row(ActivityActions.Restored, "Restauro el lead {lead}.", emptyList()),
        )
        restored
    }

    /** Archives an open lead by hand (bulk actions). Idempotent: false when it was already archived. */
    fun archiveLead(tenant: Connection, leadId: UUID, actor: CrmActor): Boolean = transaction(tenant) {
        val archived = tenant.prepareStatement(
            "UPDATE crm_leads SET archived_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP WHERE id = ? AND archived_at IS NULL"
        ).use { update -> update.setObject(1, leadId); update.executeUpdate() } > 0
        if (archived) addActivity(
            tenant, leadId, "updated", "Lead archivado.", actor,
            audit = CrmLeadAudit.Row(ActivityActions.Archived, "Archivo el lead {lead}.", emptyList()),
        )
        archived
    }

    // [id]: the history entry's id, so the mentions of the note can hang from it (see CrmMentions.addNote).
    fun addNote(tenant: Connection, leadId: UUID, body: String, actor: CrmActor, id: UUID = UUID.randomUUID()) = CrmAudit.atomically(tenant) {
        addActivity(tenant, leadId, "note", body, actor, id = id)
        tenant.prepareStatement("UPDATE crm_leads SET updated_at = CURRENT_TIMESTAMP WHERE id = ?").use { it.setObject(1, leadId); it.executeUpdate() }
        Unit
    }

    // Deletes the lead and its activity; the customer stays in Clientes. The activity-log row is written first: the cascade erases the lead's own history.
    fun deleteLead(tenant: Connection, lead: CrmLead, actor: CrmActor, stageName: String? = null): Boolean = CrmAudit.atomically(tenant) {
        CrmAudit.record(
            tenant, actor.activity, CrmAudit.Lead, lead.id.toString(), lead.name, ActivityActions.Deleted, "Elimino el lead ${lead.name}.",
            ActivityChanges.deleted(
                mapOf(
                    "name" to lead.name, "email" to lead.email, "phone" to lead.phone, "stage" to stageName, "source" to lead.source,
                    "estimatedValue" to lead.estimatedValue, "followUpOn" to lead.followUpOn,
                    "owners" to lead.ownerUserIds.size.takeIf { it > 0 }?.let { "$it usuario(s)" },
                ),
                CrmAudit.LeadLabels,
            ),
        )
        tenant.prepareStatement("DELETE FROM crm_leads WHERE id = ?").use { it.setObject(1, lead.id); it.executeUpdate() == 1 }
    }

    fun activity(tenant: Connection, leadId: UUID, limit: Int): List<CrmActivity> = tenant.prepareStatement(
        """
        SELECT a.kind, a.body, fs.name, ts.name, a.author, a.created_at, a.id, CASE WHEN a.kind = 'note' THEN a.text_original::text END
        FROM crm_activity a
        LEFT JOIN crm_stages fs ON fs.id = a.from_stage_id
        LEFT JOIN crm_stages ts ON ts.id = a.to_stage_id
        WHERE a.lead_id = ?
        ORDER BY a.created_at DESC
        LIMIT ?
        """.trimIndent()
    ).use { query ->
        query.setObject(1, leadId)
        query.setInt(2, limit)
        query.executeQuery().use { rows ->
            buildList {
                while (rows.next()) add(
                    CrmActivity(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4), rows.getString(5), rows.getTimestamp(6).toInstant(), rows.getObject(7, UUID::class.java),
                    rows.getString(8)?.let { TextOriginals.decode(it) }.orEmpty(),
                )
                )
            }
        }
    }

    // Leads created since [since], open leads and leads won since [since], within the scope.
    data class Summary(val open: Int, val createdSince: Int, val wonSince: Int, val overdue: Int)

    fun summary(tenant: Connection, scope: CrmScope, since: LocalDate, today: LocalDate): Summary {
        val (condition, params) = where(scope, CrmLeadFilter())
        return tenant.prepareStatement(
            """
            SELECT count(*) FILTER (WHERE l.closed_at IS NULL),
                   count(*) FILTER (WHERE l.created_at >= ?),
                   count(*) FILTER (WHERE l.closed_at >= ? AND s.kind = 'won'),
                   count(*) FILTER (WHERE l.closed_at IS NULL AND l.follow_up_on < ?)
            $LeadFrom JOIN crm_stages s ON s.id = l.stage_id
            WHERE $condition
            """.trimIndent()
        ).use { query ->
            val start = java.sql.Timestamp.valueOf(since.atStartOfDay())
            query.bind(tenant, listOf<Any>(start, start, today) + params)
            query.executeQuery().use { rows -> rows.next(); Summary(rows.getInt(1), rows.getInt(2), rows.getInt(3), rows.getInt(4)) }
        }
    }

    /** Users in [ids] that are not in [users] (deactivated or without CRM access), named "<usuario> (sin acceso)". */
    fun legacyUsers(tenant: Connection, users: List<CrmUser>, ids: Collection<UUID>): List<CrmUser> {
        val missing = ids.distinct().filter { id -> users.none { it.id == id } }
        if (missing.isEmpty()) return emptyList()
        val roles = tenant.prepareStatement("SELECT id, postgres_role FROM application_users WHERE id = ANY(?)").use { query ->
            query.setArray(1, tenant.createArrayOf("uuid", missing.toTypedArray()))
            query.executeQuery().use { rows -> buildMap { while (rows.next()) put(rows.getObject(1, UUID::class.java), rows.getString(2)) } }
        }
        return missing.map { CrmUser(it, "${roles[it] ?: "Usuario eliminado"} (sin acceso)") }
    }

    /** Names of [ids] for the history: users without access keep their name with "(sin acceso)". */
    fun displayNames(tenant: Connection, names: CrmNames, ids: Collection<UUID>): String {
        val legacy = legacyUsers(tenant, emptyList(), ids.filter { !names.knows(it) }).associate { it.id to it.name }
        return ids.joinToString(", ") { if (names.knows(it)) names.user(it) else legacy[it] ?: names.user(it) }
    }

    /** History line: who the lead has now, and who was added or removed. */
    fun ownersActivity(tenant: Connection, names: CrmNames, now: Collection<UUID>, change: CrmAssignees.Change, suffix: String = ""): String {
        val parts = mutableListOf("Asignados: ${if (now.isEmpty()) CrmForms.Unassigned else displayNames(tenant, names, now)}$suffix")
        if (change.added.isNotEmpty()) parts += "Se anadio: ${displayNames(tenant, names, change.added)}"
        if (change.removed.isNotEmpty()) parts += "Se quito: ${displayNames(tenant, names, change.removed)}"
        return parts.joinToString(". ") + "."
    }

    /**
     * Adds, removes or replaces assigned users of a lead in one transaction, with its history entry. Returns what
     * really changed ([CrmAssignees.Change.added] are the ones to notify); nothing is written when nothing changes.
     */
    fun assign(
        tenant: Connection, lead: CrmLead, mode: CrmAssignees.Mode, ids: Collection<UUID>, names: CrmNames, actor: CrmActor, suffix: String = "",
        origin: String = OutboundOrigin.User,
    ): CrmAssignees.Change = assignSaved(tenant, lead, mode, ids, names, actor, suffix).also { change ->
        // Saved: the notice to the external services (best effort).
        if (!change.isEmpty) CrmOutbound.updated(tenant, lead.id, listOf(CrmOutboundKeys.Owners), origin)
    }

    /** [added]: the user the approval really added (to notify); [noAccess]: the suggested user can no longer have leads, so nobody was assigned. */
    data class SuggestionResult(val added: UUID?, val noAccess: Boolean)

    // Adds the suggested user to the assigned ones (approve = true) or drops the suggestion. A suggested user without
    // access to the CRM (deactivated, no permission) is never assigned: the suggestion is only discarded.
    fun resolveSuggestion(tenant: Connection, lead: CrmLead, approve: Boolean, names: CrmNames, actor: CrmActor, origin: String = OutboundOrigin.User): SuggestionResult =
        resolveSaved(tenant, lead, approve, names, actor).also { result ->
            if (result.added != null) CrmOutbound.updated(tenant, lead.id, listOf(CrmOutboundKeys.Owners), origin)
        }

    fun clearReview(tenant: Connection, lead: CrmLead, actor: CrmActor) = CrmAudit.atomically(tenant) {
        tenant.prepareStatement("UPDATE crm_leads SET review_reason = '' WHERE id = ?").use { it.setObject(1, lead.id); it.executeUpdate() }
        addActivity(
            tenant, lead.id, "updated", "Revisado: ${lead.reviewReason}", actor,
            audit = CrmLeadAudit.Row(ActivityActions.Updated, "Marco como revisado el lead ${lead.name}.", listOf(ActivityChange("review", "Revision pendiente", lead.reviewReason, null)), label = lead.name),
        )
    }

    // Leads with a responsible suggestion waiting for approval, within the scope.
    fun pendingSuggestions(tenant: Connection, scope: CrmScope, limit: Int): List<CrmLead> {
        val (condition, params) = where(scope, CrmLeadFilter())
        return tenant.prepareStatement("SELECT $LeadColumns $LeadFrom WHERE $condition AND l.suggested_owner_user_id IS NOT NULL ORDER BY l.created_at LIMIT ?").use { query ->
            query.bind(tenant, params + limit)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.lead()) } }
        }
    }

    fun addActivity(
        tenant: Connection,
        leadId: UUID,
        kind: String,
        body: String,
        actor: CrmActor,
        fromStage: UUID? = null,
        toStage: UUID? = null,
        id: UUID = UUID.randomUUID(),
        // What goes to the company activity log next to this history entry (same transaction when the caller has one).
        audit: CrmLeadAudit = CrmLeadAudit.Auto,
    ) = CrmAudit.atomically(tenant) {
        tenant.prepareStatement(
            "INSERT INTO crm_activity (id, lead_id, kind, body, from_stage_id, to_stage_id, user_id, author) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
        ).use { insert ->
            insert.setObject(1, id)
            insert.setObject(2, leadId)
            insert.setString(3, kind)
            insert.setString(4, body.take(5000))
            insert.setObject(5, fromStage)
            insert.setObject(6, toStage)
            insert.setObject(7, actor.userId)
            insert.setString(8, actor.name)
            insert.executeUpdate()
        }
        recordLeadAudit(tenant, leadId, kind, body, actor, audit)
    }

    /** The company activity log row that goes with a history entry ([audit]); the history row itself is [addActivity]'s. */
    internal fun recordLeadAudit(tenant: Connection, leadId: UUID, kind: String, body: String, actor: CrmActor, audit: CrmLeadAudit) {
        when (audit) {
            CrmLeadAudit.None -> Unit
            CrmLeadAudit.Auto -> {
                val label = CrmAudit.leadLabel(tenant, leadId)
                val (action, summary, changes) = CrmAuditRules.fromHistory(kind, body, label)
                CrmAudit.record(tenant, actor.activity, CrmAudit.Lead, leadId.toString(), label, action, summary, changes)
            }
            is CrmLeadAudit.Row -> CrmAudit.lead(tenant, actor.activity, leadId, audit.label, audit.action, { audit.summary.replace("{lead}", it) }, audit.changes)
        }
    }

    /**
     * [input] with the internal copy of the dates (target_start, target_end) taken from the mapped custom fields of what the
     * lead will have after saving ([stored] + the custom values sent). Without mapping both are empty. Throws when the end is
     * before the start.
     */
    fun withStayDates(tenant: Connection, input: CrmLeadInput, stored: JsonObject, fields: List<CrmField> = emptyList()): CrmLeadInput {
        val known = fields.ifEmpty { CrmFields.all(tenant) }
        return CrmStay.withDates(input, CrmStay.load(tenant), known, stored)
    }

    internal fun ResultSet.lead() = CrmLead(
        id = getObject("id", UUID::class.java),
        customerId = getObject("customer_id", UUID::class.java),
        name = getString("display_name"),
        email = getString("primary_email"),
        phone = getString("primary_phone"),
        stageId = getObject("stage_id", UUID::class.java),
        interestId = getObject("interest_id", UUID::class.java),
        ownerUserIds = uuids("owner_ids"),
        source = getString("source"),
        language = getString("language"),
        message = getString("message"),
        details = getString("details"),
        targetStart = getObject("target_start", LocalDate::class.java),
        targetEnd = getObject("target_end", LocalDate::class.java),
        estimatedValue = getBigDecimal("estimated_value"),
        followUpOn = getObject("follow_up_on", LocalDate::class.java),
        stageChangedAt = getTimestamp("stage_changed_at").toInstant(),
        closedAt = getTimestamp("closed_at")?.toInstant(),
        createdAt = getTimestamp("created_at").toInstant(),
        suggestedOwnerUserId = getObject("suggested_owner_user_id", UUID::class.java),
        reviewReason = getString("review_reason"),
        archivedAt = getTimestamp("archived_at")?.toInstant(),
        restoredAt = getTimestamp("restored_at")?.toInstant(),
        customFields = CrmFields.parseStored(getString("custom_fields")),
        customerCode = getString("customer_code").orEmpty(),
        importKey = getString("import_key"),
    )

    // A uuid[] column as a list (empty for NULL).
    private fun ResultSet.uuids(column: String): List<UUID> =
        (getArray(column)?.array as? Array<*>).orEmpty().mapNotNull { it?.toString()?.let(UUID::fromString) }

    // Binds positional parameters; collections become uuid[] (used by "= ANY(?)").
    internal fun PreparedStatement.bind(connection: Connection, params: List<Any?>) {
        params.forEachIndexed { index, value ->
            when (value) {
                null -> setObject(index + 1, null)
                is Collection<*> -> setArray(index + 1, connection.createArrayOf("uuid", value.toTypedArray()))
                is BigDecimal -> setBigDecimal(index + 1, value)
                is Boolean -> setBoolean(index + 1, value)
                is Int -> setInt(index + 1, value)
                is String -> setString(index + 1, value)
                else -> setObject(index + 1, value)
            }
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

// Names of users and interests for messages and screens.
class CrmNames(private val users: List<CrmUser>, private val interests: List<CrmInterest>) {
    /** Whether [id] is a user that can still be assigned to leads. */
    fun knows(id: UUID): Boolean = users.any { it.id == id }
    fun user(id: UUID?): String = id?.let { users.firstOrNull { user -> user.id == it }?.name ?: "Usuario sin acceso al CRM" } ?: CrmForms.Unassigned
    fun interest(id: UUID?): String = id?.let { interests.firstOrNull { interest -> interest.id == it }?.name } ?: CrmForms.NoInterest
}
