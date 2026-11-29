package com.ideasdeveloper.bms.modules.crm.api

import com.ideasdeveloper.bms.modules.crm.CrmImport
import com.ideasdeveloper.bms.modules.crm.CrmImportTargets
import com.ideasdeveloper.bms.server.activity.ActivityActor
import java.sql.Connection
import java.sql.PreparedStatement
import java.time.Duration
import java.time.LocalDate
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.importing.CrmImportParse

/**
 * Lo que las fuentes de importacion de las extensiones de fuentes externas usan del pipeline de importacion del CRM
 * (CRM_EXTENSION_API.md 2.3). Solo delega, con las mismas firmas que [CrmImport], CrmImportParse y CrmImportTargets; las constantes
 * son `const`: su valor no cambia nunca. El resto del pipeline sigue siendo interno.
 */
object CrmImportHost {
    // ---- Columnas especiales de las filas ----

    const val KeyColumn = CrmImport.KeyColumn
    const val NotesColumn = CrmImport.NotesColumn
    const val ListingsColumn = CrmImport.ListingsColumn

    // ---- Destinos de columna ----

    const val FilesTarget = CrmImportTargets.Files
    const val CrmTargetPrefix = CrmImportTargets.CrmPrefix

    /** Tope de filas de una importacion. */
    const val MaxRows = CrmImportParse.MaxRows

    // ---- Trabajos y filas ----

    /** Las notas de una fila como el JSON que se guarda en [NotesColumn]. */
    fun notesJson(notes: List<CrmImportNote>) = CrmImport.notesJson(notes)

    /** Guarda las filas de una fuente y adivina el mapeo. */
    fun create(tenant: Connection, source: String, name: String, table: CrmTable, userId: UUID?, actor: ActivityActor): UUID =
        CrmImport.create(tenant, source, name, table, userId, actor)

    fun jobCreated(tenant: Connection, actor: ActivityActor, id: UUID, name: String, source: String, rows: Int?) =
        CrmImport.jobCreated(tenant, actor, id, name, source, rows)

    /** Inserta un trabajo; [boards] son los ids de origen que la fuente aun tiene que leer (estado "reading"). */
    fun insertJob(
        tenant: Connection, id: UUID, source: String, name: String, status: String, boards: List<String>, userId: UUID?,
        starter: ActivityActor? = null,
    ) = CrmImport.insertJob(tenant, id, source, name, status, boards, userId, starter)

    fun storeRows(
        tenant: Connection,
        id: UUID,
        name: String,
        table: CrmTable,
        from: String = "mapping",
        refine: (List<String>, Map<String, String>) -> Map<String, String> = { _, guessed -> guessed },
        noProposal: Set<String> = emptySet(),
    ) = CrmImport.storeRows(tenant, id, name, table, from, refine, noProposal)

    fun jobQuery(tenant: Connection, tail: String, bind: (PreparedStatement) -> Unit = {}): List<CrmImportJob> = CrmImport.jobQuery(tenant, tail, bind)

    /** El actor de actividad de las filas que escribe un trabajo ("Importacion (Ana Ruiz)"). */
    fun activityOf(tenant: Connection, jobId: UUID): ActivityActor = CrmImport.activityOf(tenant, jobId)

    /** El lead importado con esa clave (import_key), si hay. */
    fun leadByKey(tenant: Connection, key: String): UUID? = CrmImport.leadByKey(tenant, key)

    fun runPending(
        tenant: Connection,
        limit: Int,
        today: LocalDate,
        budget: Duration = Duration.ofSeconds(50),
        accept: (CrmImportJob) -> Boolean = { true },
        label: (CrmImportJob) -> String = { "archivo" },
        // (trabajo, fila de la fuente, clave de importacion de la fila, estado, mensaje) -> mensaje que se guarda.
        afterRow: (CrmImportJob, Map<String, String>, String, String, String) -> String = { _, _, _, _, message -> message },
    ): Int = CrmImport.runPending(tenant, limit, today, budget, accept, label) { job, row, values, status, message -> afterRow(job, row, values.key, status, message) }

    fun <T> transaction(tenant: Connection, block: () -> T): T = CrmImport.transaction(tenant, block)

    // ---- Analisis de archivos ----

    fun parseDate(raw: String): LocalDate? = CrmImportParse.date(raw)

    fun parseHeader(records: List<List<String>>): Pair<Int, List<String>> = CrmImportParse.header(records)

    fun guessColumns(columns: List<String>): Map<String, String> = CrmImportParse.guess(columns)
}
