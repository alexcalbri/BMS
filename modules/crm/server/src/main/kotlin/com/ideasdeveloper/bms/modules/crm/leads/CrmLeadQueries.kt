package com.ideasdeveloper.bms.modules.crm.leads

import com.ideasdeveloper.bms.modules.crm.CrmRepository.LeadColumns
import com.ideasdeveloper.bms.modules.crm.CrmRepository.LeadFrom
import com.ideasdeveloper.bms.modules.crm.CrmRepository.count
import java.sql.Connection
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.CrmAssignees
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmLeadFilter
import com.ideasdeveloper.bms.modules.crm.api.CrmScope
import com.ideasdeveloper.bms.modules.crm.archivedSql
import com.ideasdeveloper.bms.modules.crm.unqualifiedSql
import com.ideasdeveloper.bms.modules.crm.CrmRepository.bind
import com.ideasdeveloper.bms.modules.crm.CrmRepository.lead

/** Lo que antes eran miembros privados de [CrmRepository]: se movio sin cambiar su comportamiento (CRM_EXTENSION_API.md C1.4). */
internal object CrmLeadQueries {
    internal fun where(scope: CrmScope, filter: CrmLeadFilter): Pair<String, List<Any>> {
        val (visible, params) = scope.sqlCondition(filter.withMentions)
        val parts = mutableListOf(visible)
        archivedSql(filter)?.let { parts += it }
        val values = params.toMutableList()
        if (scope.interestsEnabled) {
            if (filter.withoutInterest) parts += "l.interest_id IS NULL"
            filter.interestId?.let { parts += "l.interest_id = ?"; values += it }
        }
        if (filter.unqualified) parts += unqualifiedSql(scope.interestsEnabled)
        filter.ownerUserId?.let { parts += CrmAssignees.OfUserSql; values += it }
        if (filter.unassigned) parts += CrmAssignees.NoneSql
        filter.stageId?.let { parts += "l.stage_id = ?"; values += it }
        if (filter.openOnly) parts += "l.closed_at IS NULL"
        val search = filter.search.trim().lowercase()
        if (search.isNotEmpty()) {
            val pattern = "%" + search.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
            parts += "(lower(c.display_name) LIKE ? OR lower(c.primary_email) LIKE ? OR c.primary_phone LIKE ? OR lower(l.source) LIKE ? OR lower(l.message) LIKE ? OR lower(l.text_original->'message'->>'o') LIKE ? OR lower(l.text_original->'details'->>'o') LIKE ?)"
            repeat(7) { values += pattern }
        }
        return parts.joinToString(" AND ") to values
    }
    // The most recently moved [perStage] leads of each stage and the total per stage.
    fun board(tenant: Connection, scope: CrmScope, filter: CrmLeadFilter, perStage: Int): Pair<Map<UUID, List<CrmLead>>, Map<UUID, Int>> {
        val (condition, params) = where(scope, filter)
        val leads = tenant.prepareStatement(
            """
            SELECT * FROM (
                SELECT $LeadColumns, row_number() OVER (PARTITION BY l.stage_id ORDER BY l.stage_changed_at DESC) AS position
                $LeadFrom WHERE $condition
            ) ranked WHERE position <= ?
            """.trimIndent()
        ).use { query ->
            query.bind(tenant, params + perStage)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.lead()) } }
        }
        val totals = tenant.prepareStatement("SELECT l.stage_id, count(*) $LeadFrom WHERE $condition GROUP BY l.stage_id").use { query ->
            query.bind(tenant, params)
            query.executeQuery().use { rows -> buildMap { while (rows.next()) put(rows.getObject(1, UUID::class.java), rows.getInt(2)) } }
        }
        return leads.groupBy { it.stageId } to totals
    }
}
