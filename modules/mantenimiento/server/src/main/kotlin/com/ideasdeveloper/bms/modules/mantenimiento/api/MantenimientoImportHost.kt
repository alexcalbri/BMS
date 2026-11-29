package com.ideasdeveloper.bms.modules.mantenimiento.api

import com.ideasdeveloper.bms.modules.mantenimiento.MantenimientoImportApply
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.storage.ModuleFiles
import java.io.InputStream
import java.sql.Connection
import java.time.LocalDate
import java.util.UUID

/**
 * Lo que las fuentes de importacion de las extensiones usan del resto del modulo. Solo delega, con las mismas reglas que usa el
 * modulo para sus propias pantallas. Lo demas del modulo sigue siendo interno.
 */
object MantenimientoImportHost {
    /** Usuarios activos a los que se puede asignar una orden o un plan. */
    fun assignableUsers(tenant: Connection): List<MantenimientoUser> = MantenimientoImportApply.assignableUsers(tenant)

    /** Lo que haria importar [rows] como planes, para la vista previa. Pura. */
    fun summarizePlans(rows: List<ImportedPlan>, users: List<MantenimientoUser>, files: Int = 0): ImportSummary =
        MantenimientoImportApply.summarizePlans(rows, users, files)

    /** Lo que haria importar [rows] como ordenes o proyectos, para la vista previa. Pura. */
    fun summarizeOrders(rows: List<ImportedOrder>, users: List<MantenimientoUser>, files: Int = 0): ImportSummary =
        MantenimientoImportApply.summarizeOrders(rows, users, files)

    /**
     * Crea o actualiza el plan de [row] por su clave de origen, en una transaccion y sin avisos. [activity]: quien importa (la importacion
     * en nombre de quien la inicio), para el registro de actividad.
     */
    fun applyPlan(
        tenant: Connection,
        row: ImportedPlan,
        users: List<MantenimientoUser>,
        actorId: UUID?,
        today: LocalDate,
        activity: ActivityActor = ActivityActor.import(null),
    ): ImportOutcome = MantenimientoImportApply.applyPlan(tenant, row, users, actorId, today, activity)

    /** Crea o actualiza la orden o el proyecto de [row] por su clave de origen, en una transaccion y sin avisos. */
    fun applyOrder(
        tenant: Connection,
        row: ImportedOrder,
        users: List<MantenimientoUser>,
        actorId: UUID?,
        today: LocalDate,
        activity: ActivityActor = ActivityActor.import(null),
    ): ImportOutcome = MantenimientoImportApply.applyOrder(tenant, row, users, actorId, today, activity)

    /** Guarda un archivo de la orden [orderId] con su clave de origen; false si ya estaba. */
    fun attachFile(
        tenant: Connection,
        files: ModuleFiles,
        orderId: UUID,
        importKey: String,
        name: String,
        contentType: String,
        content: InputStream,
        actorId: UUID?,
        activity: ActivityActor = ActivityActor.import(null),
    ): Boolean = MantenimientoImportApply.attachFile(tenant, files, orderId, importKey, name, contentType, content, actorId, activity)
}
