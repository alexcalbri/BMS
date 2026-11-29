package com.ideasdeveloper.bms.modules.tareas.api

import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.storage.ModuleFiles
import com.ideasdeveloper.bms.ui.UiNode
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * A place data can be imported from (for example Monday). Extensions of the module implement it: Tareas lists the active
 * ones in the "Importar" screen, runs their pending work in the `import-runner` job and offers their agent tools.
 */
interface TareasImportSource {
    /** The extension id, for example "tareas_monday". */
    val sourceId: String

    /** What the user sees, for example "Monday". */
    val title: String

    fun enabled(tenant: Connection, companyCode: String): Boolean

    /** The body of the import screen for this source ([params] are the query parameters of the screen). */
    fun screen(context: TareasImportContext, params: Map<String, String>): List<UiNode>

    /** An operation of the screen (POST); [values] are what the form sent. */
    fun action(context: TareasImportContext, op: String, values: Map<String, String>): TareasImportReply

    /** Tools for agents (permission tareas.import); Tareas adds them to its own. */
    val mcpTools: List<McpTool> get() = emptyList()

    /** Moves reading and applying forward and returns the rows processed. Short, idempotent, errors logged. */
    fun runPending(context: TareasImportJobContext, budget: Duration): Int
}

class TareasImportContext(
    val access: ModuleAccessService,
    val tenant: Connection,
    val companyCode: String,
    val permissions: ModulePermissions,
    val author: String,
    val today: LocalDate,
)

class TareasImportJobContext(
    val access: ModuleAccessService,
    val tenant: Connection,
    val companyCode: String,
    val files: ModuleFiles,
    val today: LocalDate,
)

/** The answer to an action: the notice shown, whether it is an error, and the parameters of the screen shown next. */
data class TareasImportReply(val notice: String, val error: Boolean = false, val params: Map<String, String> = emptyMap())

data class ImportedCheck(val key: String, val text: String, val done: Boolean)

data class ImportedComment(val key: String, val author: String, val at: Instant?, val body: String)

data class ImportedTask(
    /** The id of the item in the source: it is the task's external_ref. */
    val key: String,
    val title: String,
    val detail: String = "",
    val groupName: String? = null,
    val status: TaskStatus = TaskStatus.Pending,
    val priority: TaskPriority = TaskPriority.Medium,
    val dueDate: LocalDate? = null,
    val assigneeEmails: List<String> = emptyList(),
    /** People that came without an email. */
    val assigneeNames: List<String> = emptyList(),
    val reviewerEmail: String? = null,
    val reviewerName: String? = null,
    val checklist: List<ImportedCheck> = emptyList(),
    val comments: List<ImportedComment> = emptyList(),
)

data class ImportSummary(
    val tasks: Int,
    val groups: List<String>,
    val checklistItems: Int,
    val comments: Int,
    val files: Int,
    val matchedPeople: List<String>,
    val unmatchedPeople: List<String>,
    val problems: List<String>,
)

sealed class ImportOutcome {
    data class Created(val taskId: UUID) : ImportOutcome()
    data class Updated(val taskId: UUID) : ImportOutcome()
    data class Skipped(val reason: String) : ImportOutcome()
}
