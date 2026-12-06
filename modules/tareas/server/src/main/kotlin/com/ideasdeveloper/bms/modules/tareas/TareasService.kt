package com.ideasdeveloper.bms.modules.tareas

import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.activity.ActivityChanges
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.texts.RecordTextForm
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.ui.UiFileRef
import java.sql.Connection
import java.util.UUID
import com.ideasdeveloper.bms.modules.tareas.api.TareasModule
import com.ideasdeveloper.bms.modules.tareas.api.TareasValidationException
import com.ideasdeveloper.bms.modules.tareas.api.TaskStatus

data class CreateResult(val id: UUID, val created: Boolean)

data class StatusResult(val task: Task, val applied: TaskStatus, val redirectedToReview: Boolean)

/**
 * Business operations shared by the screens and the MCP tools, so the rules live in one place. Each one loads the scope,
 * checks permission and visibility, writes inside a transaction (with the activity row) and, after the commit, sends the
 * notices and the customer event. A task the user cannot see is reported as not found.
 *
 * Columns that reference users (author, creator, uploader...) receive [TareasScope.userId], which is null for a server
 * owner (a central user that is not in the company's users).
 */
object TareasService {
    private val TaskNotFound = msg("Tarea no encontrada.")
    private val BoardNotFound = msg("Tablero no encontrado.")
    private val Archived = msg("La tarea está archivada.")

    fun scope(tenant: Connection, permissions: ModulePermissions): TareasScope =
        TareasScope.from(permissions, TareasRepository.memberships(tenant, permissions.userId?.takeUnless { permissions.serverOwner }))

    /** The task when the scope sees it. An archived task is seen only by admins (read only: writes say it is archived). */
    fun visibleTask(tenant: Connection, scope: TareasScope, id: UUID): Task =
        TareasRepository.get(tenant, id)?.takeIf { scope.seesTask(it) && (it.archivedAt == null || scope.admin) } ?: throw TareasValidationException(tr(TaskNotFound))

    /** Whether the user may link customers: holds clientes.view (null: no access to Clientes). */
    fun canSeeCustomers(permissionsForClientes: ModulePermissions?): Boolean = permissionsForClientes?.has("clientes.view") == true

    private fun active(task: Task): Task = if (task.archivedAt != null) throw TareasValidationException(tr(Archived)) else task

    private fun actorName(tenant: Connection, access: ModuleAccessService, permissions: ModulePermissions): String =
        access.userIdentity(tenant, permissions)?.name ?: "Usuario"

    private fun requireUsers(tenant: Connection, ids: Collection<UUID>) {
        if (ids.isEmpty()) return
        val allowed = TareasRepository.users(tenant).map { it.id }.toSet()
        if (ids.any { it !in allowed }) throw TareasValidationException(tr("Hay personas que no pueden usar Tareas: elige solo usuarios de la lista."))
    }

    // ---- tasks ----

    /** [canSeeCustomers] false: the customer of [input] is ignored. A task with the same external reference in the board is returned untouched. */
    fun createTask(
        tenant: Connection,
        access: ModuleAccessService,
        permissions: ModulePermissions,
        input: TaskInput,
        groupName: String? = null,
        source: String = "manual",
        externalRef: String? = null,
        checklist: List<String> = emptyList(),
        canSeeCustomers: Boolean = false,
    ): CreateResult {
        val scope = scope(tenant, permissions)
        if (!scope.canManage) throw TareasValidationException(tr("No tienes permiso para crear tareas."))
        if (!ExternalTaskRequest.SourcePattern.matches(source)) throw TareasValidationException(tr("Origen de tarea no válido."))
        if (externalRef != null && (externalRef.isBlank() || externalRef.length > ExternalTaskRequest.MaxExternalRef)) {
            throw TareasValidationException(tr("La referencia externa debe tener entre 1 y {0} caracteres.", ExternalTaskRequest.MaxExternalRef))
        }
        val board = TareasRepository.getBoard(tenant, input.boardId)?.takeIf { scope.seesBoard(it) } ?: throw TareasValidationException(tr(BoardNotFound))
        if (externalRef != null) {
            // The board is visible to the user, so is its task with that reference.
            TareasRepository.findByExternalRef(tenant, board.id, source, externalRef)?.let { return CreateResult(it.id, false) }
        }
        requireUsers(tenant, input.assignees + listOfNotNull(input.reviewerId))
        val name = actorName(tenant, access, permissions)
        val safeInput = if (canSeeCustomers) input else input.copy(customerId = null)
        val result = TareasRepository.transaction(tenant) {
            val groupId = safeInput.groupId ?: groupName?.takeIf { it.isNotBlank() }?.let { wanted ->
                if (scope.admin) {
                    TareasLog.findOrCreateGroup(tenant, permissions.activityActor, board.id, wanted)
                } else {
                    TareasRepository.listGroups(tenant, board.id).firstOrNull { it.name.equals(wanted.trim(), ignoreCase = true) }?.id
                        ?: throw TareasValidationException(tr("El grupo \"{0}\" no existe en el tablero.", wanted.trim()))
                }
            }
            val created = TareasRepository.createIfAbsent(tenant, safeInput.copy(groupId = groupId), scope.userId, source, externalRef)
            if (created.created) {
                val items = checklist.map { it.trim() }.filter { it.isNotEmpty() }.take(TareasRepository.MaxChecklistItems)
                items.forEach { TareasRepository.addChecklistItem(tenant, created.id, it) }
                TareasRepository.addActivity(tenant, created.id, "created", msg("Tarea creada"), name)
                val actor = permissions.activityActor
                TareasRepository.get(tenant, created.id)?.let { task ->
                    TareasLog.taskCreated(tenant, actor, task, source, listOfNotNull(items.takeIf { it.isNotEmpty() }?.let { ActivityChange.of("checklist", "Lista de comprobacion", null, it) }))
                }
            }
            created
        }
        if (result.created) {
            TareasRepository.get(tenant, result.id)?.let { task ->
                TareasNotify.assigned(tenant, access.notificationsFor(TareasModule.id), task, task.assignees, scope.userId)
            }
        }
        return result
    }

    /** [canSeeCustomers] false: the customer already on the task is kept whatever [input] says. */
    fun updateTask(
        tenant: Connection,
        access: ModuleAccessService,
        permissions: ModulePermissions,
        id: UUID,
        input: TaskInput,
        status: TaskStatus? = null,
        canSeeCustomers: Boolean = false,
    ): Task {
        val scope = scope(tenant, permissions)
        val task = active(visibleTask(tenant, scope, id))
        if (!scope.canEditTask(task)) throw TareasValidationException(tr("No tienes permiso para editar esta tarea."))
        if (input.boardId != task.boardId) {
            TareasRepository.getBoard(tenant, input.boardId)?.takeIf { scope.seesBoard(it) } ?: throw TareasValidationException(tr(BoardNotFound))
        }
        val safeInput = if (canSeeCustomers) input else input.copy(customerId = task.customerId)
        // Only people newly chosen are checked: someone already on the task may have lost access since.
        requireUsers(tenant, safeInput.assignees.filter { it !in task.assignees } + listOfNotNull(safeInput.reviewerId?.takeIf { it != task.reviewerId }))
        val name = actorName(tenant, access, permissions)
        val added = TareasRepository.transaction(tenant) {
            if (!TareasRepository.update(tenant, id, safeInput)) throw TareasValidationException(tr(TaskNotFound))
            val newcomers = TareasRepository.setAssignees(tenant, id, safeInput.assignees)
            TareasRepository.addActivity(tenant, id, "updated", msg("Tarea editada"), name)
            // The activity log keeps what the module's own history does not: what changed, old -> new.
            TareasRepository.get(tenant, id)?.let { after -> TareasLog.taskUpdated(tenant, permissions.activityActor, task, after) }
            newcomers
        }
        val updated = TareasRepository.get(tenant, id) ?: throw TareasValidationException(tr(TaskNotFound))
        TareasNotify.assigned(tenant, access.notificationsFor(TareasModule.id), updated, added, scope.userId)
        if (status != null && status != updated.status) return changeStatus(tenant, access, permissions, id, status).task
        return updated
    }

    fun changeStatus(tenant: Connection, access: ModuleAccessService, permissions: ModulePermissions, id: UUID, requested: TaskStatus): StatusResult {
        val scope = scope(tenant, permissions)
        val task = active(visibleTask(tenant, scope, id))
        val applied: TransitionResult.Apply = when (val result = TaskTransitions.resolve(task, requested, scope)) {
            is TransitionResult.Reject -> throw TareasValidationException(result.message)
            TransitionResult.Unchanged -> return StatusResult(task, task.status, false)
            is TransitionResult.Apply -> result
        }
        val name = actorName(tenant, access, permissions)
        val previous = TareasRepository.transaction(tenant) {
            val before = TareasRepository.setStatus(tenant, id, applied.status, scope.userId) ?: throw TareasValidationException(tr(TaskNotFound))
            val note = if (applied.redirectedToReview) " (enviada a revisión)" else ""
            TareasRepository.addActivity(tenant, id, "status", "${before.label} → ${applied.status.label}$note", name)
            TareasLog.record(
                tenant, permissions.activityActor, TareasLog.Task, id, task.title, ActivityActions.StatusChanged,
                "Cambio la tarea ${task.title} de ${before.label} a ${applied.status.label}${if (applied.redirectedToReview) " (necesita revision)" else ""}.",
                listOf(ActivityChange.of("status", "Estado", before.label, applied.status.label)),
            )
            before
        }
        val updated = TareasRepository.get(tenant, id) ?: throw TareasValidationException(tr(TaskNotFound))
        val notifier = access.notificationsFor(TareasModule.id)
        when {
            applied.status == TaskStatus.Review -> TareasNotify.sentToReview(tenant, notifier, updated, scope.userId)
            previous == TaskStatus.Review && applied.status == TaskStatus.InProgress -> TareasNotify.returned(tenant, notifier, updated, scope.userId)
            previous == TaskStatus.Review && applied.status == TaskStatus.Done -> TareasNotify.approved(tenant, notifier, updated, scope.userId)
        }
        return StatusResult(updated, applied.status, applied.redirectedToReview)
    }

    fun complete(tenant: Connection, access: ModuleAccessService, permissions: ModulePermissions, id: UUID): StatusResult =
        changeStatus(tenant, access, permissions, id, TaskStatus.Done)

    fun archive(tenant: Connection, access: ModuleAccessService, permissions: ModulePermissions, id: UUID) {
        val scope = scope(tenant, permissions)
        val task = active(visibleTask(tenant, scope, id))
        if (!scope.canEditTask(task)) throw TareasValidationException(tr("No tienes permiso para archivar esta tarea."))
        val name = actorName(tenant, access, permissions)
        TareasRepository.transaction(tenant) {
            if (TareasRepository.archive(tenant, id)) {
                TareasRepository.addActivity(tenant, id, "archived", msg("Tarea archivada"), name)
                TareasLog.record(tenant, permissions.activityActor, TareasLog.Task, id, task.title, ActivityActions.Archived, "Archivo la tarea ${task.title}.")
            }
        }
    }

    fun comment(tenant: Connection, access: ModuleAccessService, permissions: ModulePermissions, id: UUID, body: String): UUID {
        val scope = scope(tenant, permissions)
        val task = active(visibleTask(tenant, scope, id))
        if (!scope.canWorkOnTask(task)) throw TareasValidationException(tr("No tienes permiso para comentar esta tarea."))
        val name = actorName(tenant, access, permissions)
        val commentId = TareasRepository.transaction(tenant) {
            TareasRepository.addComment(tenant, id, scope.userId, name, body).also { commentId ->
                TareasLog.record(
                    tenant, permissions.activityActor, TareasLog.Comment, commentId, task.title, ActivityActions.Commented, "Comento la tarea ${task.title}.",
                    listOf(ActivityChange.of("body", "Comentario", null, RecordTextForm.lengthOf(body))),
                )
            }
        }
        TareasNotify.commented(tenant, access.notificationsFor(TareasModule.id), task, scope.userId, name, body)
        return commentId
    }

    // ---- checklist ----

    private fun workableTask(tenant: Connection, permissions: ModulePermissions, taskId: UUID): Pair<TareasScope, Task> {
        val scope = scope(tenant, permissions)
        val task = active(visibleTask(tenant, scope, taskId))
        if (!scope.canWorkOnTask(task)) throw TareasValidationException(tr("No tienes permiso para cambiar esta tarea."))
        return scope to task
    }

    private fun itemOf(tenant: Connection, itemId: UUID): ChecklistItem =
        TareasRepository.getChecklistItem(tenant, itemId) ?: throw TareasValidationException(tr("Elemento de la lista no encontrado."))

    fun addChecklistItem(tenant: Connection, permissions: ModulePermissions, taskId: UUID, text: String): UUID {
        val (_, task) = workableTask(tenant, permissions, taskId)
        return TareasRepository.transaction(tenant) {
            TareasRepository.addChecklistItem(tenant, taskId, text).also { itemId ->
                TareasLog.record(
                    tenant, permissions.activityActor, TareasLog.ChecklistItem, itemId, text.trim(), ActivityActions.Created, "Agrego un elemento a la lista de la tarea ${task.title}.",
                    listOf(ActivityChange.of("text", "Elemento", null, text.trim()), ActivityChange.of("task", "Tarea", null, task.title)),
                )
            }
        }
    }

    fun toggleChecklistItem(tenant: Connection, permissions: ModulePermissions, itemId: UUID, done: Boolean) {
        val item = itemOf(tenant, itemId)
        val (scope, task) = workableTask(tenant, permissions, item.taskId)
        TareasRepository.transaction(tenant) {
            if (TareasRepository.toggleChecklistItem(tenant, itemId, done, scope.userId) && item.done != done) {
                TareasLog.record(
                    tenant, permissions.activityActor, TareasLog.ChecklistItem, itemId, item.text, ActivityActions.Updated,
                    "${if (done) "Marco" else "Desmarco"} un elemento de la lista de la tarea ${task.title}.",
                    listOf(ActivityChange.of("done", "Hecho", item.done, done), ActivityChange.of("task", "Tarea", null, task.title)),
                )
            }
        }
    }

    fun removeChecklistItem(tenant: Connection, permissions: ModulePermissions, itemId: UUID) {
        val item = itemOf(tenant, itemId)
        val scope = scope(tenant, permissions)
        val task = active(visibleTask(tenant, scope, item.taskId))
        if (!scope.canEditTask(task)) throw TareasValidationException(tr("No tienes permiso para editar esta tarea."))
        TareasRepository.transaction(tenant) {
            // The row goes first: the item is gone right after.
            TareasLog.record(
                tenant, permissions.activityActor, TareasLog.ChecklistItem, itemId, item.text, ActivityActions.Deleted,
                "Quito un elemento de la lista de la tarea ${task.title}.",
                listOf(ActivityChange.of("text", "Elemento", item.text, null), ActivityChange.of("done", "Hecho", item.done, null), ActivityChange.of("task", "Tarea", task.title, null)),
            )
            TareasRepository.removeChecklistItem(tenant, itemId)
        }
    }

    // ---- files ----

    /** Links the uploads of this user to the task and returns their names (nothing for a server owner: no user to own the files). */
    fun attachFiles(tenant: Connection, permissions: ModulePermissions, taskId: UUID, refs: List<UiFileRef>): List<String> {
        val (scope, task) = workableTask(tenant, permissions, taskId)
        val ids = refs.mapNotNull { runCatching { UUID.fromString(it.id) }.getOrNull() }
        return TareasRepository.transaction(tenant) {
            val before = TareasRepository.listAttachments(tenant, taskId).map { it.id }.toSet()
            val names = TareasRepository.attach(tenant, taskId, ids, scope.userId)
            // Name and size of each file, never its content.
            TareasRepository.listAttachments(tenant, taskId).filter { it.id !in before }.forEach { file ->
                TareasLog.record(
                    tenant, permissions.activityActor, TareasLog.Attachment, file.id, file.name, ActivityActions.AttachmentAdded,
                    "Adjunto el archivo ${file.name} a la tarea ${task.title}.",
                    listOf(ActivityChange.of("file", "Archivo", null, "${file.name} (${TareasLog.size(file.size)})"), ActivityChange.of("task", "Tarea", null, task.title)),
                )
            }
            names
        }
    }

    fun removeFiles(tenant: Connection, permissions: ModulePermissions, taskId: UUID, ids: Collection<UUID>): Int {
        val (_, task) = workableTask(tenant, permissions, taskId)
        return TareasRepository.transaction(tenant) {
            val wanted = ids.toSet()
            TareasRepository.listAttachments(tenant, taskId).filter { it.id in wanted }.forEach { file ->
                TareasLog.record(
                    tenant, permissions.activityActor, TareasLog.Attachment, file.id, file.name, ActivityActions.AttachmentRemoved,
                    "Quito el archivo ${file.name} de la tarea ${task.title}.",
                    listOf(ActivityChange.of("file", "Archivo", "${file.name} (${TareasLog.size(file.size)})", null), ActivityChange.of("task", "Tarea", task.title, null)),
                )
            }
            TareasRepository.markDeleted(tenant, taskId, ids)
        }
    }

    // ---- boards (tareas.boards, business owner or server owner) ----

    private fun adminScope(tenant: Connection, permissions: ModulePermissions): TareasScope {
        val scope = scope(tenant, permissions)
        if (!scope.admin) throw TareasValidationException(tr("Solo quien administra tableros puede hacer esto."))
        return scope
    }

    /** Refuses whoever does not administer boards: a route checks it before it reads the board it saves. */
    fun requireBoardAdmin(tenant: Connection, permissions: ModulePermissions) {
        adminScope(tenant, permissions)
    }

    fun createBoard(tenant: Connection, permissions: ModulePermissions, name: String, description: String, visibility: BoardVisibility, members: Collection<UUID>): UUID {
        val scope = adminScope(tenant, permissions)
        requireUsers(tenant, members)
        return TareasRepository.transaction(tenant) {
            TareasRepository.createBoard(tenant, name, description, visibility, members, scope.userId).also { id ->
                TareasRepository.getBoard(tenant, id)?.let { board ->
                    TareasLog.record(
                        tenant, permissions.activityActor, TareasLog.Board, id, board.name, ActivityActions.Created, "Creo el tablero ${board.name}.",
                        TareasLog.boardCreated(TareasLog.boardValues(board, TareasRepository.users(tenant))),
                    )
                }
            }
        }
    }

    fun updateBoard(tenant: Connection, permissions: ModulePermissions, id: UUID, name: String, description: String, visibility: BoardVisibility, members: Collection<UUID>) {
        adminScope(tenant, permissions)
        val current = TareasRepository.getBoard(tenant, id) ?: throw TareasValidationException(tr(BoardNotFound))
        requireUsers(tenant, members.filter { it !in current.members })
        TareasRepository.transaction(tenant) {
            if (TareasRepository.updateBoard(tenant, id, name, description, visibility, members)) {
                val users = TareasRepository.users(tenant)
                TareasRepository.getBoard(tenant, id)?.let { after ->
                    val changes = TareasLog.boardChanges(TareasLog.boardValues(current, users), TareasLog.boardValues(after, users))
                    if (changes.isNotEmpty()) {
                        TareasLog.record(tenant, permissions.activityActor, TareasLog.Board, id, after.name, ActivityActions.Updated, "Modifico el tablero ${after.name}.", changes)
                    }
                }
            }
        }
    }

    fun archiveBoard(tenant: Connection, permissions: ModulePermissions, id: UUID) {
        adminScope(tenant, permissions)
        TareasRepository.transaction(tenant) {
            val board = TareasRepository.getBoard(tenant, id)
            if (!TareasRepository.archiveBoard(tenant, id)) throw TareasValidationException(tr(BoardNotFound))
            TareasLog.record(tenant, permissions.activityActor, TareasLog.Board, id, board?.name.orEmpty(), ActivityActions.Archived, "Archivo el tablero ${board?.name.orEmpty()}.")
        }
    }

    fun addGroup(tenant: Connection, permissions: ModulePermissions, boardId: UUID, name: String): UUID {
        adminScope(tenant, permissions)
        val board = TareasRepository.getBoard(tenant, boardId) ?: throw TareasValidationException(tr(BoardNotFound))
        return TareasRepository.transaction(tenant) {
            TareasRepository.addGroup(tenant, boardId, name).also { id ->
                val group = TareasRepository.getGroup(tenant, id)
                TareasLog.record(
                    tenant, permissions.activityActor, TareasLog.Group, id, group?.name ?: name.trim(), ActivityActions.Created, "Creo el grupo ${group?.name ?: name.trim()} en el tablero ${board.name}.",
                    listOf(ActivityChange.of("board", "Tablero", null, board.name), ActivityChange.of("name", "Nombre", null, group?.name ?: name.trim())),
                )
            }
        }
    }

    private fun groupOf(tenant: Connection, boardId: UUID, groupId: UUID): BoardGroup =
        TareasRepository.getGroup(tenant, groupId)?.takeIf { it.boardId == boardId } ?: throw TareasValidationException(tr("Grupo no encontrado."))

    fun renameGroup(tenant: Connection, permissions: ModulePermissions, boardId: UUID, groupId: UUID, name: String) {
        adminScope(tenant, permissions)
        val group = groupOf(tenant, boardId, groupId)
        TareasRepository.transaction(tenant) {
            if (TareasRepository.renameGroup(tenant, groupId, name)) {
                val renamed = TareasRepository.getGroup(tenant, groupId)?.name ?: name.trim()
                if (renamed != group.name) {
                    TareasLog.record(
                        tenant, permissions.activityActor, TareasLog.Group, groupId, renamed, ActivityActions.Updated, "Renombro el grupo ${group.name} a $renamed.",
                        listOf(ActivityChange.of("name", "Nombre", group.name, renamed)),
                    )
                }
            }
        }
    }

    fun moveGroup(tenant: Connection, permissions: ModulePermissions, boardId: UUID, groupId: UUID, up: Boolean) {
        adminScope(tenant, permissions)
        val group = groupOf(tenant, boardId, groupId)
        TareasRepository.transaction(tenant) {
            if (TareasRepository.moveGroup(tenant, groupId, up)) {
                val moved = TareasRepository.getGroup(tenant, groupId)
                TareasLog.record(
                    tenant, permissions.activityActor, TareasLog.Group, groupId, group.name, ActivityActions.Updated,
                    "Movio el grupo ${group.name} hacia ${if (up) "arriba" else "abajo"}.",
                    listOf(ActivityChange.of("position", "Posicion", group.position, moved?.position)),
                )
            }
        }
    }

    fun archiveGroup(tenant: Connection, permissions: ModulePermissions, boardId: UUID, groupId: UUID) {
        adminScope(tenant, permissions)
        val group = groupOf(tenant, boardId, groupId)
        TareasRepository.transaction(tenant) {
            if (TareasRepository.archiveGroup(tenant, groupId)) {
                TareasLog.record(tenant, permissions.activityActor, TareasLog.Group, groupId, group.name, ActivityActions.Archived, "Archivo el grupo ${group.name}.")
            }
        }
    }
}
