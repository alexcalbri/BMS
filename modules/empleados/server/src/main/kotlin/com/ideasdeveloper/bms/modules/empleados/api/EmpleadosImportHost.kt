package com.ideasdeveloper.bms.modules.empleados.api

import com.ideasdeveloper.bms.modules.empleados.EmpleadosImportApply
import com.ideasdeveloper.bms.modules.empleados.EmpleadosScheduleText
import com.ideasdeveloper.bms.server.activity.ActivityActor
import java.sql.Connection
import java.time.LocalTime
import java.util.UUID

/**
 * Lo que las fuentes de importacion de las extensiones usan del resto del modulo. Solo delega, con las mismas reglas que usa el
 * modulo para sus propias pantallas. Lo demas del modulo sigue siendo interno.
 */
object EmpleadosImportHost {
    /** La vista previa: cuantas fichas, que sedes y departamentos se crearian, a quien se enlazaria y que filas tienen problemas. */
    fun summary(rows: List<ImportedEmployee>, userEmails: Set<String>): EmpleadosImportSummary = EmpleadosImportApply.summary(rows, userEmails)

    /** Usuarios activos por correo en minusculas; un correo que usan varios usuarios no se ofrece. */
    fun userEmails(tenant: Connection): Map<String, UUID> = EmpleadosImportApply.userEmails(tenant)

    /**
     * Crea o actualiza una ficha por su clave de origen, con su sede, departamento y horario habitual, en una transaccion. No enlaza
     * usuarios ni envia avisos. [activity]: quien importa; cada fila del registro lo lleva como actor.
     */
    fun apply(
        tenant: Connection,
        row: ImportedEmployee,
        users: Map<String, UUID>,
        actorId: UUID?,
        activity: ActivityActor = ActivityActor.import(null),
    ): EmpleadosImportOutcome = EmpleadosImportApply.apply(tenant, row, users, actorId, activity)

    /**
     * El actor de una importacion: [startedBy] (usuario de la empresa que la empezo) con su nombre actual; [stored] es el actor guardado
     * con el trabajo cuando empezo (un agente, el dueno del servidor...).
     */
    fun importActor(tenant: Connection, startedBy: UUID?, stored: String? = null): ActivityActor = EmpleadosImportApply.importActor(tenant, startedBy, stored)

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
    ) = EmpleadosImportApply.recordImportTotal(tenant, activity, jobId, source, board, created, updated, skipped, failed, outcome)

    /** Dias ISO (1 lunes ... 7 domingo) de un texto como "Lun-Vie", "L, X, V", "Mon-Fri" o "Fines de semana"; null si no lo entiende. */
    fun parseDays(text: String): Set<Int>? = EmpleadosScheduleText.parseDays(text)

    /** Hora de inicio y de fin de un texto como "8:00-17:00", "8am - 5pm" o "08:00 - 16:00"; null si no lo entiende. */
    fun parseHours(text: String): Pair<LocalTime, LocalTime>? = EmpleadosScheduleText.parseHours(text)
}
