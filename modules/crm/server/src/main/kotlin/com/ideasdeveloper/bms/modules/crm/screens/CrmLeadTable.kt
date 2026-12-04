package com.ideasdeveloper.bms.modules.crm.screens

import com.ideasdeveloper.bms.modules.crm.CrmAssignees
import com.ideasdeveloper.bms.modules.crm.CrmFields
import com.ideasdeveloper.bms.modules.crm.CrmForms
import com.ideasdeveloper.bms.modules.crm.CrmMentions
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.modules.crm.CrmScreens
import com.ideasdeveloper.bms.modules.crm.CrmStageColors
import com.ideasdeveloper.bms.modules.crm.CrmStay
import com.ideasdeveloper.bms.modules.crm.actions.CrmBoardActions
import com.ideasdeveloper.bms.modules.crm.actions.CrmBulkActions
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmStage
import com.ideasdeveloper.bms.modules.crm.api.StageKind
import com.ideasdeveloper.bms.modules.crm.followUpState
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiBadge
import com.ideasdeveloper.bms.ui.UiCellEdit
import com.ideasdeveloper.bms.ui.UiColumnKind
import com.ideasdeveloper.bms.ui.UiDataCell
import com.ideasdeveloper.bms.ui.UiDataColumn
import com.ideasdeveloper.bms.ui.UiDataGroup
import com.ideasdeveloper.bms.ui.UiDataRow
import com.ideasdeveloper.bms.ui.UiGroupedTable
import com.ideasdeveloper.bms.ui.UiLabelColor
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiPerson
import com.ideasdeveloper.bms.ui.UiRequest
import com.ideasdeveloper.bms.ui.UiStatusOption
import com.ideasdeveloper.bms.ui.UiText
import com.ideasdeveloper.bms.ui.UiTextStyle
import com.ideasdeveloper.bms.ui.UiTone
import java.time.ZoneId

/**
 * The list view of "Leads" as a grouped table (UiGroupedTable, app 0.16.0): one group per stage (the first [PerGroup] leads of each, "Ver mas"
 * asks the rest), or, with a stage chosen in the filters, that stage alone with the page of the list and its pager. The permissions are the
 * ones of the list before it: what the user may not see is not in the query, what they only see through a mention is read-only (no
 * editable stage, no selection), and the stage is changed and the bulk actions run through the same routes and checks as the pipeline.
 */
internal object CrmLeadTable {
    /** Leads each stage group sends at first (the table shows them in pages of the same size). */
    const val PerGroup = 25

    /** The "Archivados" option of the stage filter (only with "Mostrar archivados"): every archived lead, paginated. */
    val ArchivedOption = msg("Archivados")

    private const val ArchivedGroup = "archived"

    fun body(context: CrmScreens.Context, params: Map<String, String>, showArchived: Boolean): List<UiNode> {
        val filter = CrmScreens.filter(context, params).copy(withMentions = true)
        // "Mostrar archivados", or a text search (it also finds the archived ones that match, even with the checkbox off).
        val archivedInList = CrmScreens.archivedInList(params, showArchived)
        val onlyArchived = archivedInList && filter.stageId == null && params["fStage"] == ArchivedOption
        return if (filter.stageId != null || onlyArchived) single(context, params, showArchived, archivedInList, onlyArchived) else grouped(context, params, showArchived, archivedInList)
    }

    // ---- The two shapes ----

    private fun grouped(context: CrmScreens.Context, params: Map<String, String>, showArchived: Boolean, archivedInList: Boolean): List<UiNode> {
        // The stage filter is the table's: here every stage is a group. Archived leads are left out of the stages (their own group below).
        val filter = CrmScreens.filter(context, params - "fStage").copy(withMentions = true)
        val (byStage, totals) = CrmRepository.board(context.tenant, context.scope, filter, PerGroup)
        val keep = CrmScreens.filterParams(params) - "fStage" + (CrmScreens.ShowArchivedKey to showArchived.toString())
        fun more(stage: String) = UiNavigate("leads", keep + (CrmScreens.ViewKey to CrmScreens.ViewList) + ("fStage" to stage))
        val shown = mutableListOf<CrmLead>()
        val groups = context.stages.map { stage ->
            val leads = byStage[stage.id].orEmpty()
            val total = totals[stage.id] ?: 0
            shown += leads
            UiDataGroup(
                id = stage.id.toString(), title = context.stageLabel(stage.name), color = CrmStageColors.of(stage),
                rows = leads.map { row(context, it, keep) }, total = total,
                more = more(stage.name).takeIf { total > leads.size },
            )
        } + listOfNotNull(
            // After the last stage: the archived leads, as the pipeline does.
            if (!archivedInList) null else {
                val archived = filter.copy(archived = true)
                val total = CrmRepository.count(context.tenant, context.scope, archived)
                val leads = CrmRepository.leads(context.tenant, context.scope, archived, PerGroup, 0)
                shown += leads
                // Found only by the search (checkbox off): no empty "Archivados" group when nothing archived matches.
                if (!showArchived && total == 0) null else UiDataGroup(
                    id = ArchivedGroup, title = tr("Archivados"), color = UiLabelColor.Gray,
                    rows = leads.map { row(context, it, keep) }, total = total,
                    more = more(ArchivedOption).takeIf { total > leads.size },
                )
            },
        )
        val total = groups.sumOf { it.total ?: it.rows.size }
        // Without a single lead the table says so (and the groups, empty, are not sent).
        return table(context, if (total == 0) emptyList() else groups, columns(context, keep), keep, shown, total, showArchived, pageSize = PerGroup, pager = null)
    }

    private fun single(context: CrmScreens.Context, params: Map<String, String>, showArchived: Boolean, archivedInList: Boolean, onlyArchived: Boolean): List<UiNode> {
        val base = CrmScreens.filter(context, params).copy(withMentions = true)
        // A stage: its leads (the archived ones of that stage mixed in with "Mostrar archivados", marked "Archivado"); "Archivados": all of them.
        val filter = if (onlyArchived) base.copy(archived = true) else base.copy(includeArchived = archivedInList)
        val total = CrmRepository.count(context.tenant, context.scope, filter)
        val pages = maxOf(1, (total + CrmScreens.PageSize - 1) / CrmScreens.PageSize)
        val page = (params["page"]?.toIntOrNull() ?: 1).coerceIn(1, pages)
        val leads = CrmRepository.leads(context.tenant, context.scope, filter, CrmScreens.PageSize, (page - 1) * CrmScreens.PageSize)
        val keep = CrmScreens.filterParams(params) + (CrmScreens.ShowArchivedKey to showArchived.toString()) + ("page" to page.toString())
        val stage = filter.stageId?.let { context.stage(it) }
        val group = UiDataGroup(
            id = stage?.id?.toString() ?: ArchivedGroup,
            title = stage?.let { context.stageLabel(it.name) } ?: tr("Archivados"),
            color = stage?.let { CrmStageColors.of(it) } ?: UiLabelColor.Gray,
            rows = leads.map { row(context, it, keep) }, total = total,
        )
        return table(
            context, if (total == 0) emptyList() else listOf(group), columns(context, keep), keep, leads, total, showArchived,
            // One page of the list is already in the group: all of it is shown.
            pageSize = CrmScreens.PageSize,
            pager = CrmScreens.pager("leads", params, page, total, mapOf(CrmScreens.ViewKey to CrmScreens.ViewList)),
        )
    }

    private fun table(
        context: CrmScreens.Context, groups: List<UiDataGroup>, columns: List<UiDataColumn>, keep: Map<String, String>, shown: List<CrmLead>,
        total: Int, showArchived: Boolean, pageSize: Int, pager: UiNode?,
    ): List<UiNode> {
        return listOfNotNull(
            UiText(tr("{0} lead(s)", total), UiTextStyle.Caption),
            UiGroupedTable(
                columns = columns,
                groups = groups,
                pageSize = pageSize,
                actions = CrmBoardActions.declared(
                    context, keep + ("from" to "list"), archivedColumn = showArchived || shown.any { it.archivedAt != null },
                    removeOwnerOptions = context.users + CrmBulkActions.legacyOf(context, shown),
                ),
                emptyText = tr("No hay leads con estos filtros."),
            ),
            pager,
        )
    }

    // ---- Columns and rows ----

    private fun columns(context: CrmScreens.Context, keep: Map<String, String>): List<UiDataColumn> {
        val stageEdit = UiCellEdit(
            request = UiRequest(CrmScreens.UiRoute + "/pipeline", params = keep + ("op" to "move") + ("from" to "list")),
            options = context.stages.map { UiStatusOption(it.id.toString(), context.stageLabel(it.name), CrmStageColors.of(it)) },
            rowParam = "card", valueParam = "column",
        ).takeIf { context.permissions.has(CrmScreens.Manage) }
        val stay = CrmStay.effective(context.stay, context.fields)
        return listOf(
            UiDataColumn("name", tr("Lead"), UiColumnKind.Text, width = 240),
            UiDataColumn("stage", tr("Etapa"), UiColumnKind.Status, width = 150, edit = stageEdit),
            UiDataColumn("owners", tr("Responsables"), UiColumnKind.People, width = 130),
            UiDataColumn("interest", if (context.interestsEnabled) tr("Interes") else tr("Mensaje"), UiColumnKind.Text, width = 200),
            UiDataColumn("source", tr("Origen"), UiColumnKind.Text, width = 130),
            UiDataColumn("language", tr("Idioma"), UiColumnKind.Text, width = 90),
            UiDataColumn("created", tr("Alta"), UiColumnKind.Date, width = 110),
            UiDataColumn("followUp", tr("Seguimiento"), UiColumnKind.Date, width = 130),
            UiDataColumn("value", tr("Valor estimado"), UiColumnKind.Money, width = 130),
        ) + listOf(stay.startKey, stay.endKey).mapNotNull { key ->
            context.fields.firstOrNull { it.key == key }?.let { UiDataColumn(stayKey(key), it.label, UiColumnKind.Date, width = 130) }
        }
    }

    private fun stayKey(fieldKey: String) = "stay:$fieldKey"

    private fun row(context: CrmScreens.Context, lead: CrmLead, keep: Map<String, String>): UiDataRow {
        val access = context.readAccess(lead)
        val stage = context.stage(lead.stageId)
        val stay = CrmStay.effective(context.stay, context.fields)
        val cells = mutableMapOf(
            "name" to UiDataCell(lead.name, badges = nameBadges(context, lead, access)),
            "stage" to UiDataCell(
                stage?.let { context.stageLabel(it.name) }.orEmpty(), color = CrmStageColors.of(stage),
                // An archived lead stays put, and one seen through a mention is read-only: the app does not open the menu for them.
                editable = lead.archivedAt == null && access.canWrite,
            ),
            "owners" to UiDataCell(people = lead.ownerUserIds.filter { context.names.knows(it) }.map { id -> context.names.user(id).let { UiPerson(id.toString(), it, CrmAssignees.initials(it)) } }),
            "interest" to interest(context, lead),
            "source" to UiDataCell(lead.source),
            "language" to UiDataCell(lead.language),
            "created" to UiDataCell(lead.createdAt.atZone(ZoneId.systemDefault()).toLocalDate().toString()),
            "followUp" to followUp(context, lead, stage),
            "value" to UiDataCell(lead.estimatedValue?.toPlainString().orEmpty()),
        )
        listOf(stay.startKey, stay.endKey).filter { key -> context.fields.any { it.key == key } }
            .forEach { key -> cells[stayKey(key)] = UiDataCell(CrmFields.display(lead.customFields[key])) }
        return UiDataRow(
            id = lead.id.toString(), cells = cells, action = UiNavigate("lead", mapOf("id" to lead.id.toString())),
            // The batch actions never touch the leads seen only through a mention.
            selectable = access.canWrite,
        )
    }

    private fun nameBadges(context: CrmScreens.Context, lead: CrmLead, access: CrmMentions.LeadAccess): List<UiBadge> = buildList {
        if (lead.reviewReason.isNotEmpty()) add(UiBadge(tr("Por revisar"), UiTone.Danger))
        lead.suggestedOwnerUserId?.let { add(UiBadge(tr("Sugerido: {0}", context.names.user(it)), UiTone.Info)) }
        if (lead.archivedAt != null) add(UiBadge(tr("Archivado"), UiTone.Neutral))
        // Seen only because of a mention (not inside the user's scope): read and notes.
        if (access == CrmMentions.LeadAccess.ReadNotes) add(UiBadge(tr(CrmScreens.MentionedBadge), UiTone.Info))
    }

    private fun interest(context: CrmScreens.Context, lead: CrmLead): UiDataCell = when {
        !context.interestsEnabled -> UiDataCell(lead.message.replace('\n', ' ').let { if (it.length > 90) it.take(87) + "..." else it })
        lead.interestId == null -> UiDataCell(tr(CrmForms.NoInterest), tone = UiTone.Warning)
        else -> UiDataCell(context.names.interest(lead.interestId))
    }

    // Overdue (danger) or today (warning) while the stage is open; upcoming ones carry the date with no tone.
    private fun followUp(context: CrmScreens.Context, lead: CrmLead, stage: CrmStage?): UiDataCell {
        val on = lead.followUpOn ?: return UiDataCell()
        val tone = if (stage?.kind == StageKind.Open) followUpState(on, context.today)?.second?.takeIf { it == UiTone.Danger || it == UiTone.Warning } else null
        return UiDataCell(on.toString(), tone = tone)
    }
}
