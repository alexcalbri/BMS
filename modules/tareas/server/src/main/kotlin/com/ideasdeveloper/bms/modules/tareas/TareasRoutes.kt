package com.ideasdeveloper.bms.modules.tareas

import com.ideasdeveloper.bms.server.i18n.localizedFor
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.ModulePermissionLookup
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.texts.RecordTextForm
import com.ideasdeveloper.bms.server.texts.RecordTexts
import com.ideasdeveloper.bms.server.modules.requireModuleAccess
import com.ideasdeveloper.bms.ui.UiButton
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiRow
import com.ideasdeveloper.bms.ui.UiScreen
import com.ideasdeveloper.bms.ui.UiText
import com.ideasdeveloper.bms.ui.UiTextStyle
import com.ideasdeveloper.bms.ui.UiTone
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.util.UUID
import com.ideasdeveloper.bms.modules.tareas.api.TareasImportContext
import com.ideasdeveloper.bms.modules.tareas.api.TareasImportReply
import com.ideasdeveloper.bms.modules.tareas.api.TareasModule
import com.ideasdeveloper.bms.modules.tareas.api.TareasValidationException
import com.ideasdeveloper.bms.modules.tareas.api.TaskStatus

/**
 * Native screens of the module: GET and POST of each screen under /modules/tareas/ui. The literal routes (/files,
 * /files/{id}, /suggest/customers) are registered by TareasServerModule and win over "/{screen}".
 */
object TareasRoutes {
    private val log = LoggerFactory.getLogger(TareasRoutes::class.java)
    private val ScreenIds = setOf("mine", "boards", "board", "task", "new-task", "admin", "board-edit", ImportScreen)

    /** The screen to show next, with the query parameters it keeps. */
    private class Outcome(val screen: String, val params: Map<String, String>, val notice: UiNotice)

    private fun success(screen: String, params: Map<String, String>, text: String, tone: String = UiTone.Success) = Outcome(screen, params, UiNotice(text, tone))

    fun screens(route: Route, access: ModuleAccessService) {
        route.get("/{screen}") {
            val permissions = call.requireModuleAccess(access, TareasModule.id) ?: return@get
            val screen = call.parameters["screen"].orEmpty()
            // "importar" needs tareas.import (checked before the connection opens); every other screen needs tareas.view.
            if (!permissions.has(if (screen == ImportScreen) TareasModule.Import else TareasModule.View)) return@get call.forbidden()
            if (screen !in ScreenIds) return@get call.respond(HttpStatusCode.NotFound)
            val params = call.request.queryParameters.entries().associate { it.key to it.value.firstOrNull().orEmpty() }
            if (screen == ImportScreen) {
                return@get call.respondTareas(access, UiScreen.serializer()) { tenant -> importScreen(tenant, access, permissions, params, null) }
            }
            val customers = if (screen == "task" || screen == "new-task") canSeeCustomers(access, call) else false
            call.respondTareas(access, UiScreen.serializer()) { tenant ->
                open(tenant, access, permissions, customers, screen, params, null, null)
            }
        }

        route.post("/{screen}") {
            val permissions = call.requireModuleAccess(access, TareasModule.id) ?: return@post
            val screen = call.parameters["screen"].orEmpty()
            if (screen !in ScreenIds) return@post call.respond(HttpStatusCode.NotFound)
            val params = call.request.queryParameters.entries().associate { it.key to it.value.firstOrNull().orEmpty() }
            // The minimum permission is checked before the connection opens; the service applies the fine rules after.
            if (!permissions.has(TareasActions.requiredPermission(screen, params["op"]))) return@post call.forbidden()
            val length = call.request.headers["Content-Length"]?.toLongOrNull()
            val values = try {
                if (length != null && length > 1_000_000L) throw TareasValidationException(tr(TareasActions.InvalidForm))
                TareasActions.formValues(call.receiveText())
            } catch (failure: TareasValidationException) {
                return@post call.respond(HttpStatusCode.BadRequest, TareasErrorResponse("invalid_request", failure.message.orEmpty()))
            }
            if (screen == ImportScreen) {
                return@post call.respondTareas(access, UiScreen.serializer()) { tenant -> importAct(tenant, access, permissions, params, values) }
            }
            val customers = if (screen == "task" || screen == "new-task") canSeeCustomers(access, call) else false
            call.respondTareas(access, UiScreen.serializer()) { tenant ->
                act(tenant, access, permissions, customers, screen, params, values)
            }
        }
    }

    private suspend fun ApplicationCall.forbidden() =
        respond(HttpStatusCode.Forbidden, TareasErrorResponse("missing_permission", tr("No tienes permiso para esta accion.")))

    /** Customers appear in the task form only for who may see them (clientes.view). */
    private suspend fun canSeeCustomers(access: ModuleAccessService, call: ApplicationCall): Boolean {
        val lookup = withContext(Dispatchers.IO) {
            try {
                access.permissions(call, "clientes")
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                log.warn("No se pudo leer el permiso de clientes ({}).", failure.javaClass.simpleName)
                null
            }
        }
        return lookup is ModulePermissionLookup.Granted && lookup.permissions.has("clientes.view")
    }

    // ---- loading screens ----

    private fun context(tenant: Connection, permissions: ModulePermissions, customers: Boolean) = TareasScreens.Context(
        scope = TareasService.scope(tenant, permissions),
        users = TareasRepository.users(tenant, cached = true),
        today = TareasRepository.today(),
        canSeeCustomers = customers,
        importEnabled = permissions.has(TareasModule.Import) && TareasImportSources.enabled(tenant, permissions.companyCode).isNotEmpty(),
    )

    // ---- import screen (the sources are extensions: see TareasImportSource) ----

    private const val ImportScreen = "importar"

    private fun importContext(tenant: Connection, access: ModuleAccessService, permissions: ModulePermissions) = TareasImportContext(
        access, tenant, permissions.companyCode, permissions, access.userIdentity(tenant, permissions)?.name ?: "Usuario", TareasRepository.today(),
    )

    private fun errorBody(text: String) = listOf<UiNode>(UiText(text, UiTextStyle.Body, UiTone.Danger))

    /** "Importar": one source's screen, or the buttons to choose among several. Needs tareas.import (checked by the route). */
    private fun importScreen(tenant: Connection, access: ModuleAccessService, permissions: ModulePermissions, params: Map<String, String>, notice: UiNotice?): UiScreen {
        val scope = TareasService.scope(tenant, permissions)
        val sources = TareasImportSources.enabled(tenant, permissions.companyCode)
        fun screen(body: List<UiNode>) = UiScreen(
            title = tr("Importar"),
            navigation = TareasScreens.navigation(scope, ImportScreen, import = sources.isNotEmpty()),
            notice = notice,
            body = body,
        )
        if (sources.isEmpty()) {
            return screen(listOf(UiText(tr("No hay fuentes de importación activas. Instala y activa una extensión de importación de Tareas y vuelve aquí."))))
        }
        val chosen = sources.firstOrNull { it.sourceId == params["source"] } ?: sources.singleOrNull()
        val picker = if (sources.size > 1) {
            listOf<UiNode>(UiRow(sources.map { UiButton(it.title, UiNavigate(ImportScreen, mapOf("source" to it.sourceId)), style = if (it === chosen) "primary" else "secondary") }))
        } else {
            emptyList()
        }
        if (chosen == null) return screen(picker + UiText(tr("Elige desde dónde quieres importar."), UiTextStyle.Caption))
        val body = try {
            localizedFor(chosen, TareasImportSources.guarded(chosen, "screen", emptyList()) { chosen.screen(importContext(tenant, access, permissions), params) })
        } catch (failure: TareasValidationException) {
            errorBody(failure.message.orEmpty())
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            log.warn("No se pudo mostrar la fuente de importación {} ({}).", chosen.sourceId, failure.javaClass.simpleName)
            errorBody(tr("No se pudo mostrar esta fuente de importación."))
        }
        return screen(picker + body)
    }

    private fun importAct(tenant: Connection, access: ModuleAccessService, permissions: ModulePermissions, params: Map<String, String>, values: Map<String, String>): UiScreen {
        val source = TareasImportSources.enabled(tenant, permissions.companyCode).firstOrNull { it.sourceId == params["source"] }
            ?: return importScreen(tenant, access, permissions, emptyMap(), UiNotice(tr("Esa fuente de importación no está disponible."), UiTone.Danger))
        val reply = try {
            TareasImportSources.guarded(source, "action", TareasImportReply(tr("No se pudo completar la operación."), error = true)) {
                source.action(importContext(tenant, access, permissions), params["op"].orEmpty(), values)
            }
        } catch (failure: TareasValidationException) {
            TareasImportReply(failure.message.orEmpty(), error = true)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            log.warn("Falló una operación de importación de {} ({}).", source.sourceId, failure.javaClass.simpleName)
            TareasImportReply(tr("No se pudo completar la operación."), error = true)
        }
        return importScreen(tenant, access, permissions, reply.params + ("source" to source.sourceId), UiNotice(reply.notice, if (reply.error) UiTone.Danger else UiTone.Success))
    }

    private fun uuid(params: Map<String, String>, key: String): UUID? = TareasActions.uuid(params[key])

    private fun missing(what: String) = TareasValidationException(what)

    /** Builds [screen]. A rule that fails (a task that no longer exists, a screen the user cannot open) shows "Mis tareas" with the message. */
    private fun open(
        tenant: Connection,
        access: ModuleAccessService,
        permissions: ModulePermissions,
        customers: Boolean,
        screen: String,
        params: Map<String, String>,
        notice: UiNotice?,
        submitted: Map<String, String>?,
        loaded: TareasScreens.Context? = null,
    ): UiScreen {
        val context = loaded ?: context(tenant, permissions, customers)
        return try {
            build(tenant, access, permissions, context, screen, params, notice, submitted)
        } catch (failure: TareasValidationException) {
            build(tenant, access, permissions, context, "mine", emptyMap(), UiNotice(failure.message.orEmpty(), UiTone.Danger), null)
        }
    }

    /**
     * Board and group names are configuration written by the company: shown translated through the dynamic translation
     * (one batched lookup per screen); the values the app posts back stay the originals.
     */
    private fun withNames(
        context: TareasScreens.Context,
        access: ModuleAccessService,
        tenant: Connection,
        permissions: ModulePermissions,
        names: Collection<String?>,
    ): TareasScreens.Context {
        val texts = names.filterNotNull().filter { it.isNotBlank() }.distinct()
        if (texts.isEmpty()) return context
        val translated = runCatching { access.textTranslation.translate(permissions.companyCode, tenant, texts) }.getOrNull() ?: return context
        return context.copy(nameLabels = texts.zip(translated).filter { (original, shown) -> original != shown }.toMap())
    }

    /** The description of each board as the viewer reads it, from the cache (never the provider): one extra query per page. */
    private fun withDescriptions(context: TareasScreens.Context, access: ModuleAccessService, tenant: Connection, boards: List<Board>): TareasScreens.Context {
        val texts = boards.filter { it.description.isNotBlank() }.associate { it.id to it.description }
        if (texts.isEmpty()) return context
        val shown = access.textTranslation.records.listShown(tenant, TareasTextSpecs.Board, "description", texts)
        return if (shown.isEmpty()) context else context.copy(descriptions = shown)
    }

    private fun build(
        tenant: Connection,
        access: ModuleAccessService,
        permissions: ModulePermissions,
        context: TareasScreens.Context,
        screen: String,
        params: Map<String, String>,
        notice: UiNotice?,
        submitted: Map<String, String>?,
    ): UiScreen {
        val scope = context.scope
        fun visibleBoard(key: String): Board =
            uuid(params, key)?.let { TareasRepository.getBoard(tenant, it) }?.takeIf { scope.seesBoard(it) } ?: throw missing(tr("Tablero no encontrado."))
        return when (screen) {
            "boards" -> TareasRepository.listBoards(tenant, scope).let { boards ->
                TareasScreens.boards(withDescriptions(withNames(context, access, tenant, permissions, boards.map { it.name }), access, tenant, boards), boards, notice)
            }
            "board" -> {
                val board = visibleBoard("id")
                val view = TareasScreens.viewOf(params)
                val filter = TareasActions.filter(params, context.users, board.id, TareasScreens.ListLimit + 1)
                val groups = TareasRepository.listGroups(tenant, board.id)
                val data = when (view) {
                    TareasScreens.ViewKanban -> TareasScreens.BoardData(
                        board, groups,
                        columns = TaskStatus.entries.associateWith { status ->
                            TareasRepository.list(tenant, scope, filter.copy(status = status, limit = TareasScreens.KanbanLimit + 1, closedRecentFirst = true))
                        },
                    )
                    TareasScreens.ViewWorkload -> TareasScreens.BoardData(board, groups, workload = TareasRepository.workload(tenant, scope, board.id))
                    else -> TareasScreens.BoardData(board, groups, tasks = TareasRepository.list(tenant, scope, filter))
                }
                val shownTasks = data.tasks + data.columns.values.flatten()
                val named = withNames(
                    context, access, tenant, permissions,
                    listOf(board.name) + groups.map { it.name } + shownTasks.map { it.groupName } + shownTasks.map { it.boardName },
                )
                TareasScreens.board(withDescriptions(named, access, tenant, listOf(board)), data, params, notice)
            }
            "task" -> {
                val task = TareasService.visibleTask(tenant, scope, uuid(params, "id") ?: throw missing(tr("Tarea no encontrada.")))
                val customerName = task.customerId?.takeIf { context.canSeeCustomers }?.let { TareasRepository.customerName(tenant, it) }
                val groups = TareasRepository.listGroups(tenant, task.boardId)
                val comments = TareasRepository.listComments(tenant, task.id)
                TareasScreens.task(
                    withNames(context, access, tenant, permissions, listOf(task.boardName, task.groupName) + groups.map { it.name }),
                    TareasScreens.TaskDetail(
                        task = task,
                        groups = groups,
                        checklist = TareasRepository.listChecklist(tenant, task.id),
                        comments = comments,
                        activity = TareasRepository.listActivity(tenant, task.id),
                        attachments = TareasRepository.listAttachments(tenant, task.id),
                        customerName = customerName,
                        // The detail and the comments as the reader sees them (the original of the client or its translation, from the cache; TRADUCCION_FASES_FINALES.md F-E).
                        texts = RecordTextForm.view(access.textTranslation.records, permissions.companyCode, tenant, TareasTextSpecs.Task, task.id, mapOf("detail" to task.detail), opening = true),
                        thread = access.textTranslation.records.thread(
                            permissions.companyCode, tenant, TareasTextSpecs.Comment, "body", comments.associate { it.id to it.body },
                            RecordTexts.originals(tenant, TareasTextSpecs.Comment, comments.map { it.id }),
                        ),
                    ),
                    notice, submitted,
                )
            }
            "new-task" -> {
                if (!scope.canManage) throw missing(tr("No tienes permiso para crear tareas."))
                val board = visibleBoard("board")
                val groups = TareasRepository.listGroups(tenant, board.id)
                TareasScreens.newTask(withNames(context, access, tenant, permissions, listOf(board.name) + groups.map { it.name }), board, groups, uuid(params, "group"), notice, submitted)
            }
            "admin" -> {
                if (!scope.admin) throw missing(tr("Solo quien administra tableros puede abrir esa pantalla."))
                TareasRepository.listBoards(tenant, scope, includeArchived = true).let { boards ->
                    TareasScreens.admin(withNames(context, access, tenant, permissions, boards.map { it.name }), boards, notice)
                }
            }
            "board-edit" -> {
                if (!scope.admin) throw missing(tr("Solo quien administra tableros puede abrir esa pantalla."))
                val board = uuid(params, "id")?.let { TareasRepository.getBoard(tenant, it) ?: throw missing(tr("Tablero no encontrado.")) }
                TareasScreens.boardEdit(
                    withNames(context, access, tenant, permissions, listOf(board?.name)), board, board?.let { TareasRepository.listGroups(tenant, it.id) }.orEmpty(), notice, submitted,
                    texts = board?.let { RecordTextForm.view(access.textTranslation.records, permissions.companyCode, tenant, TareasTextSpecs.Board, it.id, mapOf("description" to it.description), opening = true) },
                )
            }
            else -> mineTasks(tenant, context).let { tasks ->
                TareasScreens.mine(withNames(context, access, tenant, permissions, tasks.map { it.boardName } + tasks.map { it.groupName }), tasks, notice)
            }
        }
    }

    /** Tasks the user is responsible for plus the ones waiting for their review (one extra row over the limit tells it was cut). */
    private fun mineTasks(tenant: Connection, context: TareasScreens.Context): List<Task> {
        val me = context.scope.userId ?: return emptyList()
        val own = TareasRepository.list(tenant, context.scope, TaskFilter(assignee = me, limit = TareasScreens.ListLimit + 1))
        return own + TareasRepository.reviewing(tenant, me, TareasScreens.ListLimit + 1)
    }

    // ---- actions ----

    /** Query parameters each screen keeps after an action (the rest belongs to the operation that just ran). */
    private fun keep(screen: String, params: Map<String, String>): Map<String, String> {
        val keys = when (screen) {
            "board" -> setOf("id", "view", "q", "assignee", "status", "due")
            "task", "board-edit" -> setOf("id")
            "new-task" -> setOf("board", "group")
            else -> emptySet()
        }
        return params.filterKeys { it in keys }
    }

    private fun act(
        tenant: Connection,
        access: ModuleAccessService,
        permissions: ModulePermissions,
        customers: Boolean,
        screen: String,
        params: Map<String, String>,
        values: Map<String, String>,
    ): UiScreen {
        val context = context(tenant, permissions, customers)
        val outcome = try {
            perform(tenant, access, permissions, context, screen, params, values)
        } catch (failure: TareasValidationException) {
            // The same screen again with the message and what the user typed.
            return open(tenant, access, permissions, customers, screen, keep(screen, params), UiNotice(failure.message.orEmpty(), UiTone.Danger), values, context)
        }
        return open(tenant, access, permissions, customers, outcome.screen, outcome.params, outcome.notice, null, context)
    }

    private fun perform(
        tenant: Connection,
        access: ModuleAccessService,
        permissions: ModulePermissions,
        context: TareasScreens.Context,
        screen: String,
        params: Map<String, String>,
        values: Map<String, String>,
    ): Outcome {
        val customers = context.canSeeCustomers
        val op = params["op"].orEmpty()
        val users = context.users
        fun requireId(key: String): UUID = uuid(params, key) ?: throw missing(tr("Falta el elemento sobre el que actuar."))
        val same = keep(screen, params)
        fun taskOutcome(id: UUID, text: String, tone: String = UiTone.Success) = success("task", mapOf("id" to id.toString()), text, tone)
        fun statusOutcome(result: StatusResult, id: UUID): Outcome =
            if (result.redirectedToReview) {
                taskOutcome(id, tr("La tarea necesita revisión: pasó a En revisión."), UiTone.Info)
            } else {
                taskOutcome(id, tr("Estado: {0}.", tr(result.applied.label)))
            }

        return when (screen) {
            "board" -> when (op) {
                "move" -> {
                    val id = requireId("card")
                    val target = TaskStatus.fromCode(params["column"]) ?: throw missing(tr("Estado no válido."))
                    val result = TareasService.changeStatus(tenant, access, permissions, id, target)
                    val text = if (result.redirectedToReview) tr("La tarea necesita revisión: pasó a En revisión.") else tr("Tarea movida a {0}.", tr(result.applied.label))
                    success("board", same, text, if (result.redirectedToReview) UiTone.Info else UiTone.Success)
                }
                else -> throw missing(tr("Acción no disponible."))
            }

            "task" -> {
                val id = requireId("id")
                when (op) {
                    "save" -> {
                        val scope = TareasService.scope(tenant, permissions)
                        val task = TareasService.visibleTask(tenant, scope, id)
                        val groups = TareasRepository.listGroups(tenant, task.boardId)
                        // A detail shown in the reader's language and not touched stays as saved; one the person changed is theirs (its entry of text_original goes).
                        val texts = RecordTextForm.resolve(access.textTranslation.records, permissions.companyCode, tenant, TareasTextSpecs.Task, id, mapOf("detail" to task.detail), params, values.filterKeys { it == "detail" })
                        val input = TareasActions.taskInput(task.boardId, values + texts.values, users, groups, customers, task)
                        TareasRepository.transaction(tenant) {
                            TareasService.updateTask(tenant, access, permissions, id, input, canSeeCustomers = customers)
                            RecordTextForm.reset(tenant, TareasTextSpecs.Task, id, texts.reset)
                            applyFiles(tenant, permissions, id, values)
                        }
                        taskOutcome(id, tr("Cambios guardados."))
                    }
                    "files" -> {
                        applyFiles(tenant, permissions, id, values)
                        taskOutcome(id, tr("Adjuntos actualizados."))
                    }
                    "status" -> statusOutcome(TareasService.changeStatus(tenant, access, permissions, id, TareasActions.status(params["status"])), id)
                    "archive" -> {
                        val boardId = TareasService.visibleTask(tenant, TareasService.scope(tenant, permissions), id).boardId
                        TareasService.archive(tenant, access, permissions, id)
                        success("board", mapOf("id" to boardId.toString(), "view" to TareasScreens.ViewList), tr("Tarea archivada."))
                    }
                    "comment" -> {
                        TareasService.comment(tenant, access, permissions, id, values["body"].orEmpty())
                        taskOutcome(id, tr("Comentario añadido."))
                    }
                    "check-add" -> {
                        TareasService.addChecklistItem(tenant, permissions, id, values["text"].orEmpty())
                        taskOutcome(id, tr("Elemento añadido."))
                    }
                    "check-toggle" -> {
                        TareasService.toggleChecklistItem(tenant, permissions, requireId("item"), params["done"].toBoolean())
                        taskOutcome(id, tr("Lista actualizada."))
                    }
                    "check-remove" -> {
                        TareasService.removeChecklistItem(tenant, permissions, requireId("item"))
                        taskOutcome(id, tr("Elemento quitado."))
                    }
                    else -> throw missing(tr("Acción no disponible."))
                }
            }

            "new-task" -> when (op) {
                "create" -> {
                    val boardId = requireId("board")
                    val scope = TareasService.scope(tenant, permissions)
                    val board = TareasRepository.getBoard(tenant, boardId)?.takeIf { scope.seesBoard(it) } ?: throw missing(tr("Tablero no encontrado."))
                    val input = TareasActions.taskInput(board.id, values, users, TareasRepository.listGroups(tenant, board.id), customers)
                    val created = TareasRepository.transaction(tenant) {
                        TareasService.createTask(tenant, access, permissions, input, canSeeCustomers = customers).also { applyFiles(tenant, permissions, it.id, values) }
                    }
                    taskOutcome(created.id, tr("Tarea creada."))
                }
                else -> throw missing(tr("Acción no disponible."))
            }

            "board-edit" -> {
                fun edited(id: UUID, text: String) = success("board-edit", mapOf("id" to id.toString()), text)
                when (op) {
                    "board-save" -> {
                        val id = uuid(params, "id")
                        // The permission first: the board is read (and its texts resolved) only for whoever may save it.
                        TareasService.requireBoardAdmin(tenant, permissions)
                        val texts = id?.let { board ->
                            val saved = TareasRepository.getBoard(tenant, board)?.description.orEmpty()
                            RecordTextForm.resolve(access.textTranslation.records, permissions.companyCode, tenant, TareasTextSpecs.Board, board, mapOf("description" to saved), params, values.filterKeys { it == "description" })
                        }
                        val form = TareasActions.boardForm(values + texts?.values.orEmpty(), users)
                        if (id == null) {
                            edited(TareasService.createBoard(tenant, permissions, form.name, form.description, form.visibility, form.members), tr("Tablero creado."))
                        } else {
                            TareasRepository.transaction(tenant) {
                                TareasService.updateBoard(tenant, permissions, id, form.name, form.description, form.visibility, form.members)
                                RecordTextForm.reset(tenant, TareasTextSpecs.Board, id, texts?.reset.orEmpty())
                            }
                            edited(id, tr("Tablero guardado."))
                        }
                    }
                    "board-archive" -> {
                        TareasService.archiveBoard(tenant, permissions, requireId("id"))
                        success("admin", emptyMap(), tr("Tablero archivado."))
                    }
                    "group-add" -> {
                        val id = requireId("id")
                        TareasService.addGroup(tenant, permissions, id, values["name"].orEmpty())
                        edited(id, tr("Grupo añadido."))
                    }
                    "group-rename" -> {
                        val id = requireId("id")
                        TareasService.renameGroup(tenant, permissions, id, requireId("group"), values["name"].orEmpty())
                        edited(id, tr("Grupo renombrado."))
                    }
                    "group-up", "group-down" -> {
                        val id = requireId("id")
                        TareasService.moveGroup(tenant, permissions, id, requireId("group"), up = op == "group-up")
                        edited(id, tr("Grupo movido."))
                    }
                    "group-archive" -> {
                        val id = requireId("id")
                        TareasService.archiveGroup(tenant, permissions, id, requireId("group"))
                        edited(id, tr("Grupo archivado."))
                    }
                    else -> throw missing(tr("Acción no disponible."))
                }
            }

            else -> throw missing(tr("Acción no disponible."))
        }
    }

    /** Links the new files of the form to the task and removes the ones the user took out. */
    private fun applyFiles(tenant: Connection, permissions: ModulePermissions, taskId: UUID, values: Map<String, String>) {
        val changes = TareasActions.fileChanges(values, TareasRepository.listAttachments(tenant, taskId))
        if (changes.added.isNotEmpty()) TareasService.attachFiles(tenant, permissions, taskId, changes.added)
        if (changes.removed.isNotEmpty()) TareasService.removeFiles(tenant, permissions, taskId, changes.removed)
    }
}
