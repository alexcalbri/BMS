package com.ideasdeveloper.bms.modules.crm.summaries

import com.ideasdeveloper.bms.modules.crm.CrmModule
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.modules.crm.CrmScreens

import com.ideasdeveloper.bms.modules.crm.api.CrmLeadFilter
import com.ideasdeveloper.bms.modules.crm.CrmRepository.LeadFrom
import com.ideasdeveloper.bms.modules.crm.CrmRepository.bind
import com.ideasdeveloper.bms.modules.crm.leads.CrmLeadQueries
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModuleSummaries
import com.ideasdeveloper.bms.server.modules.ModuleSummaryDefinition
import com.ideasdeveloper.bms.server.modules.ModuleSummaryValue
import com.ideasdeveloper.bms.server.modules.UserModuleAccess
import com.ideasdeveloper.bms.ui.UiLabelColor
import com.ideasdeveloper.bms.ui.UiNavigate
import java.sql.Connection
import java.time.LocalDate

/**
 * The CRM in the summaries of the main view of the app: "Leads nuevos" (the leads in the first stage of the pipeline) and "Seguimientos
 * vencidos" (open leads whose follow-up date has passed). Both need crm.view and count only the leads inside the scope of the user (the same
 * one the lists they lead to apply: own leads, the team's or all).
 */
object CrmSummaries : ModuleSummaries {
    const val LeadsNew = "leads_new"
    const val FollowUpsOverdue = "followups_overdue"

    override fun definitions(access: UserModuleAccess): List<ModuleSummaryDefinition> {
        if (access.permissions(CrmModule.id)?.has(CrmScreens.View) != true) return emptyList()
        return listOf(
            ModuleSummaryDefinition(LeadsNew, tr("Leads nuevos"), default = true, color = UiLabelColor.Blue),
            ModuleSummaryDefinition(FollowUpsOverdue, tr("Seguimientos vencidos"), default = true, color = UiLabelColor.Red),
        )
    }

    override fun values(tenant: Connection, access: UserModuleAccess, ids: Set<String>): List<ModuleSummaryValue> {
        val permissions = access.permissions(CrmModule.id)?.takeIf { it.has(CrmScreens.View) } ?: return emptyList()
        val scope = CrmRepository.scope(tenant, permissions)
        return buildList {
            if (LeadsNew in ids) {
                // The first stage of the pipeline (the one new leads enter); the list opens filtered by its name, as its own filter does.
                CrmRepository.stages(tenant).firstOrNull()?.let { stage ->
                    val count = CrmRepository.count(tenant, scope, CrmLeadFilter(stageId = stage.id))
                    add(ModuleSummaryValue(LeadsNew, count.toLong(), UiNavigate("leads", mapOf("fStage" to stage.name))))
                }
            }
            if (FollowUpsOverdue in ids) {
                // The Seguimientos screen opens with its "Vencidos" group first.
                add(ModuleSummaryValue(FollowUpsOverdue, overdueFollowUps(tenant, scope, LocalDate.now()).toLong(), UiNavigate("followups")))
            }
        }
    }

    private fun overdueFollowUps(tenant: Connection, scope: com.ideasdeveloper.bms.modules.crm.api.CrmScope, today: LocalDate): Int {
        val (condition, params) = CrmLeadQueries.where(scope, CrmLeadFilter(openOnly = true))
        return tenant.prepareStatement("SELECT count(*) $LeadFrom WHERE $condition AND l.follow_up_on < ?").use { query ->
            query.bind(tenant, params + today)
            query.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
        }
    }
}
