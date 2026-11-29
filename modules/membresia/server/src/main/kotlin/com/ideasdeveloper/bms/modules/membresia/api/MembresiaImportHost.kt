package com.ideasdeveloper.bms.modules.membresia.api

import com.ideasdeveloper.bms.modules.membresia.MembresiaImportApply
import com.ideasdeveloper.bms.modules.membresia.MembresiaRepository
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import java.sql.Connection
import java.time.LocalDate
import java.util.UUID

/**
 * Lo que las fuentes de importacion de las extensiones usan del resto del modulo. Solo delega, con las mismas reglas que usa el
 * modulo para sus propias pantallas. Lo demas del modulo sigue siendo interno.
 */
object MembresiaImportHost {
    /** Los planes de la empresa (con [includeInactive], tambien los inactivos). */
    fun plans(tenant: Connection, includeInactive: Boolean = false): List<Plan> = MembresiaRepository.plans(tenant, includeInactive)

    /** Lo que haria importar [rows] con los planes [existing], para la vista previa. Pura. */
    fun summary(rows: List<ImportedMember>, existing: List<Plan>): ImportSummary = MembresiaImportApply.summary(rows, existing)

    /** Crea los planes propuestos que aun no existen y devuelve todos por nombre normalizado. */
    fun ensurePlans(tenant: Connection, proposals: List<ImportPlanProposal>, activity: ActivityActor = ActivityActor.import(null)): Map<String, Plan> =
        MembresiaImportApply.ensurePlans(tenant, proposals, activity)

    /** Crea los campos personalizados de Clientes que falten y devuelve etiqueta -> field_key y las etiquetas omitidas. */
    fun ensureCustomerFields(tenant: Connection, labels: Collection<String>, activity: ActivityActor = ActivityActor.import(null)): CustomerFieldsResult =
        MembresiaImportApply.ensureCustomerFields(tenant, labels, activity)

    /**
     * El actor de una importacion: [startedBy] (el usuario de la empresa que la empezo) con su nombre actual; [stored] es el actor guardado
     * con el trabajo cuando empezo (un agente, el dueno del servidor...).
     */
    fun importActor(tenant: Connection, startedBy: UUID?, stored: String? = null): ActivityActor = MembresiaImportApply.importActor(tenant, startedBy, stored)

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
    ) = MembresiaImportApply.recordImportTotal(tenant, activity, jobId, source, board, created, updated, skipped, failed, outcome)

    /** Crea o actualiza la membresia de [row] por su clave de origen, con sus visitas, en una transaccion y sin avisos. */
    fun apply(
        access: ModuleAccessService,
        tenant: Connection,
        row: ImportedMember,
        plans: Map<String, Plan>,
        fieldKeys: Map<String, String>,
        author: String,
        today: LocalDate,
        activity: ActivityActor = ActivityActor.import(null),
    ): ImportOutcome = MembresiaImportApply.apply(access, tenant, row, plans, fieldKeys, author, today, activity)
}
