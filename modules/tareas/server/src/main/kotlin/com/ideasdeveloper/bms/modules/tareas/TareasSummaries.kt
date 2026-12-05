package com.ideasdeveloper.bms.modules.tareas

import com.ideasdeveloper.bms.modules.tareas.api.TareasModule
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModuleSummaries
import com.ideasdeveloper.bms.server.modules.ModuleSummaryDefinition
import com.ideasdeveloper.bms.server.modules.ModuleSummaryValue
import com.ideasdeveloper.bms.server.modules.UserModuleAccess
import com.ideasdeveloper.bms.ui.UiLabelColor
import com.ideasdeveloper.bms.ui.UiNavigate
import java.sql.Connection

/**
 * Tareas in the summaries of the main view of the app: "Tareas que vencen esta semana" (open tasks of the user due from today to 7 days ahead, the
 * "Proximos 7 dias" of the module) and "Tareas vencidas" (open tasks of the user past their due date). Both need tareas.view and count the tasks the
 * user is responsible for AND the scope lets them see (boards of the company, boards they belong to, archived ones never); both lead to "Mis tareas".
 * A session that is not a user of the company (the server owner) has no tasks: 0.
 */
object TareasSummaries : ModuleSummaries {
    const val DueWeek = "due_week"
    const val Overdue = "overdue"

    override fun definitions(access: UserModuleAccess): List<ModuleSummaryDefinition> {
        if (access.permissions(TareasModule.id)?.has(TareasModule.View) != true) return emptyList()
        return listOf(
            ModuleSummaryDefinition(DueWeek, tr("Tareas que vencen esta semana"), default = true, color = UiLabelColor.Orange),
            ModuleSummaryDefinition(Overdue, tr("Tareas vencidas"), default = true, color = UiLabelColor.Red),
        )
    }

    override fun values(tenant: Connection, access: UserModuleAccess, ids: Set<String>): List<ModuleSummaryValue> {
        val permissions = access.permissions(TareasModule.id)?.takeIf { it.has(TareasModule.View) } ?: return emptyList()
        if (DueWeek !in ids && Overdue !in ids) return emptyList()
        val scope = TareasService.scope(tenant, permissions)
        val (week, overdue) = scope.userId?.let { counts(tenant, scope, it) } ?: (0L to 0L)
        val mine = UiNavigate("mine")
        return buildList {
            if (DueWeek in ids) add(ModuleSummaryValue(DueWeek, week, mine))
            if (Overdue in ids) add(ModuleSummaryValue(Overdue, overdue, mine))
        }
    }

    /** (due from today to 7 days ahead, overdue) among the open tasks of [userId] inside [scope]. */
    private fun counts(tenant: Connection, scope: TareasScope, userId: java.util.UUID): Pair<Long, Long> {
        val today = TareasRepository.today()
        val params = mutableListOf<Any?>(today, today.plusDays(7), today, userId)
        val visible = TareasRepository.visibleTasks(tenant, scope, params)
        val sql = """
            SELECT count(*) FILTER (WHERE t.due_date BETWEEN ? AND ?), count(*) FILTER (WHERE t.due_date < ?)
            FROM tareas_tasks t
            JOIN tareas_boards b ON b.id = t.board_id
            WHERE t.archived_at IS NULL AND b.archived = FALSE AND t.status NOT IN ${TareasRepository.OpenStatuses}
              AND EXISTS (SELECT 1 FROM tareas_task_assignees mine WHERE mine.task_id = t.id AND mine.user_id = ?)
              AND $visible
        """.trimIndent()
        return tenant.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { rows -> rows.next(); rows.getLong(1) to rows.getLong(2) }
        }
    }
}
