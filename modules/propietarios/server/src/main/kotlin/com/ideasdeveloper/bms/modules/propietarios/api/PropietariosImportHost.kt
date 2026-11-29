package com.ideasdeveloper.bms.modules.propietarios.api

import com.ideasdeveloper.bms.modules.propietarios.PropietariosImportApply
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.storage.ModuleFiles
import java.io.InputStream
import java.sql.Connection
import java.time.LocalDate
import java.util.UUID

/**
 * Lo que las fuentes de importacion de las extensiones usan del resto del modulo. Solo delega, con las mismas reglas que usa el
 * modulo para sus propias pantallas. Lo demas del modulo sigue siendo interno.
 */
object PropietariosImportHost {
    /** Que haria una importacion, para la vista previa. Pura. */
    fun summary(rows: List<ImportedLot>): LotImportSummary = PropietariosImportApply.summary(rows)

    /**
     * El desarrollo donde importar: [targetDevelopmentId] si viene (debe existir y no estar archivado); si no, el que ya tiene [importKey];
     * si no, el sin archivar con el mismo nombre (se le pone la clave); si no, uno nuevo llamado [name].
     */
    fun ensureDevelopment(
        tenant: Connection,
        importKey: String,
        name: String,
        targetDevelopmentId: UUID?,
        actorId: UUID?,
        activity: ActivityActor = ActivityActor.import(null),
    ): UUID = PropietariosImportApply.ensureDevelopment(tenant, importKey, name, targetDevelopmentId, actorId, activity)

    /** Crea o actualiza el lote de [row] por su clave de origen, con su titular, en una transaccion y sin avisos. */
    fun apply(
        tenant: Connection,
        access: ModuleAccessService,
        developmentId: UUID,
        row: ImportedLot,
        author: String,
        actorId: UUID?,
        today: LocalDate,
        activity: ActivityActor = ActivityActor.import(null),
    ): LotImportOutcome = PropietariosImportApply.apply(tenant, access, developmentId, row, author, actorId, today, activity)

    /** Guarda un archivo del lote [lotId] con su clave de origen; false si ya estaba. */
    fun attachFile(
        tenant: Connection,
        files: ModuleFiles,
        lotId: UUID,
        importKey: String,
        name: String,
        contentType: String,
        content: InputStream,
        actorId: UUID?,
        activity: ActivityActor = ActivityActor.import(null),
    ): Boolean = PropietariosImportApply.attachFile(tenant, files, lotId, importKey, name, contentType, content, actorId, activity)
}
