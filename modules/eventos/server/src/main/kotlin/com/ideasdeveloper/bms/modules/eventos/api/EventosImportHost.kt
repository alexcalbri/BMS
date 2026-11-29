package com.ideasdeveloper.bms.modules.eventos.api

import com.ideasdeveloper.bms.modules.eventos.EventosImportApply
import com.ideasdeveloper.bms.modules.eventos.EventosRepository
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import java.sql.Connection
import java.time.LocalDate
import java.util.UUID

/**
 * Lo que las fuentes de importacion de las extensiones usan del resto del modulo. Solo delega, con las mismas reglas que usa el
 * modulo para sus propias pantallas. Lo demas del modulo sigue siendo interno.
 */
object EventosImportHost {
    /** Usuarios activos que pueden usar el modulo: el dueno del negocio o quien tenga algun permiso eventos.*. */
    fun users(tenant: Connection): List<EventosUser> = EventosRepository.users(tenant)

    /** Lo que haria una importacion, para la vista previa. Pura. [existingEmails] son los correos (en cualquier caso) de clientes que ya existen. */
    fun summary(rows: List<ImportedEvent>, users: List<EventosUser>, existingEmails: Set<String> = emptySet()): ImportSummary =
        EventosImportApply.summary(rows, users, existingEmails)

    /**
     * El actor de una importacion: [startedBy] (el usuario de la empresa que la empezo) con su nombre actual; [stored] es el actor guardado
     * con el trabajo cuando empezo (un agente, el dueno del servidor...).
     */
    fun importActor(tenant: Connection, startedBy: UUID?, stored: String? = null): ActivityActor = EventosImportApply.importActor(tenant, startedBy, stored)

    /** La fila unica de una importacion terminada; el llamador la escribe en la misma transaccion que cierra el trabajo. */
    fun recordImportTotal(
        tenant: Connection,
        activity: ActivityActor,
        jobId: UUID?,
        source: String,
        board: String,
        created: Int,
        updated: Int,
        skipped: Int,
        failed: Int,
        outcome: String = "",
    ) = EventosImportApply.recordImportTotal(tenant, activity, jobId, source, board, created, updated, skipped, failed, outcome)

    /**
     * Crea o actualiza el evento privado de [row] (una transaccion, mismo resultado si se repite) con su cliente y anade los abonos que
     * aun no estan. No envia avisos. [activity]: quien importa; cada fila del registro lo lleva como actor.
     */
    fun apply(
        access: ModuleAccessService,
        tenant: Connection,
        row: ImportedEvent,
        users: List<EventosUser>,
        author: String,
        today: LocalDate,
        activity: ActivityActor = ActivityActor.import(null),
    ): ImportOutcome = EventosImportApply.apply(access, tenant, row, users, author, today, activity)
}
