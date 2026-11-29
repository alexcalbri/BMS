package com.ideasdeveloper.bms.modules.tareas.api

import com.ideasdeveloper.bms.modules.tareas.TareasImportApply
import com.ideasdeveloper.bms.modules.tareas.TareasLog
import com.ideasdeveloper.bms.modules.tareas.TareasRepository
import com.ideasdeveloper.bms.modules.tareas.TareasService
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.storage.ModuleFiles
import java.io.InputStream
import java.sql.Connection
import java.time.LocalDate
import java.util.UUID

/** Un tablero de Tareas como lo ofrece una fuente de importacion: su id y su nombre. */
data class TareasImportBoard(val id: UUID, val name: String)

/**
 * Lo que las fuentes de importacion de las extensiones usan del resto del modulo. Solo delega, con las mismas reglas que usa el
 * modulo para sus propias pantallas. Lo demas del modulo sigue siendo interno.
 */
object TareasImportHost {
    /** Tipo de entidad de las filas del registro de actividad de una importacion. */
    const val ImportEntityType = TareasLog.Import

    /** Hoy, en la zona del servidor. */
    fun today(): LocalDate = TareasRepository.today()

    /** Ejecuta [block] en una transaccion de la empresa: confirma si termina, revierte si lanza. */
    fun <T> transaction(tenant: Connection, block: () -> T): T = TareasRepository.transaction(tenant, block)

    /** Usuarios activos que pueden usar el modulo. */
    fun users(tenant: Connection): List<TareasUser> = TareasRepository.users(tenant)

    // ---- Permisos de quien importa ----

    /** Tableros de Tareas que quien importa ve (los mismos que ve en la app), sin los archivados. */
    fun visibleBoards(tenant: Connection, permissions: ModulePermissions): List<TareasImportBoard> =
        TareasRepository.listBoards(tenant, TareasService.scope(tenant, permissions)).filter { !it.archived }.map { TareasImportBoard(it.id, it.name) }

    /**
     * Destinos de quien importa: si puede crear un tablero nuevo (administra tableros) y los existentes donde puede editar tareas y que ve
     * (los mismos permisos que tendria al crear las tareas a mano).
     */
    fun destinations(tenant: Connection, permissions: ModulePermissions): Pair<Boolean, List<TareasImportBoard>> {
        val scope = TareasService.scope(tenant, permissions)
        val boards = if (scope.canManage) TareasRepository.listBoards(tenant, scope).filter { !it.archived && scope.seesBoard(it) } else emptyList()
        return scope.admin to boards.map { TareasImportBoard(it.id, it.name) }
    }

    /** Si quien importa administra los tableros de Tareas. */
    fun canAdministerBoards(tenant: Connection, permissions: ModulePermissions): Boolean = TareasService.scope(tenant, permissions).admin

    // ---- Registro de actividad ----

    /** El actor de una importacion: [startedBy] (quien la empezo) o, para trabajos viejos, el actor guardado [stored]; sin usuario, una importacion anonima. */
    fun importer(tenant: Connection, startedBy: UUID?, stored: String? = null): ActivityActor = TareasLog.importer(tenant, startedBy, stored)

    /** Una fila del registro de actividad de Tareas. */
    fun record(
        tenant: Connection,
        actor: ActivityActor,
        entityType: String,
        entityId: Any?,
        label: String,
        action: String,
        summary: String,
        changes: List<ActivityChange> = emptyList(),
    ) = TareasLog.record(tenant, actor, entityType, entityId, label, action, summary, changes)

    /** La fila unica de una importacion terminada (quien la empezo, el origen y los totales); [ok] false: la importacion fallo. */
    fun recordImport(
        tenant: Connection,
        actor: ActivityActor,
        source: String,
        boardName: String,
        jobId: Any?,
        created: Int,
        updated: Int,
        skipped: Int,
        failed: Int,
        files: Int,
        filesFailed: Int,
        ok: Boolean = true,
    ) = TareasImportApply.recordImport(tenant, actor, source, boardName, jobId, created, updated, skipped, failed, files, filesFailed, ok)

    // ---- Escritura ----

    /** Lo que haria una importacion, para la vista previa. Pura. */
    fun summary(rows: List<ImportedTask>, users: List<TareasUser>, files: Int = 0): ImportSummary = TareasImportApply.summary(rows, users, files)

    /**
     * El tablero donde importar: [targetBoardId] si viene (debe existir y no estar archivado); si no, el que ya tiene la clave de origen
     * [importKey]; si no, uno nuevo llamado [name].
     */
    fun ensureBoard(tenant: Connection, importKey: String, name: String, targetBoardId: UUID?, actorId: UUID?, actor: ActivityActor = ActivityActor.import(null)): UUID =
        TareasImportApply.ensureBoard(tenant, importKey, name, targetBoardId, actorId, actor)

    /** Crea o actualiza la tarea de [row] por su clave de origen, en una transaccion y sin avisos. */
    fun apply(
        tenant: Connection,
        source: String,
        boardId: UUID,
        row: ImportedTask,
        users: List<TareasUser>,
        actorId: UUID?,
        today: LocalDate,
        actor: ActivityActor = ActivityActor.import(null),
    ): ImportOutcome = TareasImportApply.apply(tenant, source, boardId, row, users, actorId, today, actor)

    /** Guarda un archivo de la tarea [taskId] con su clave de origen; false si ya estaba. */
    fun attachFile(
        tenant: Connection,
        files: ModuleFiles,
        taskId: UUID,
        importKey: String,
        name: String,
        contentType: String,
        content: InputStream,
        actorId: UUID?,
        actor: ActivityActor = ActivityActor.import(null),
    ): Boolean = TareasImportApply.attachFile(tenant, files, taskId, importKey, name, contentType, content, actorId, actor)
}
