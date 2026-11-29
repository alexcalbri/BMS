package com.ideasdeveloper.bms.extensions.propietarios_monday

import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.modules.propietarios.api.ImportedLot
import com.ideasdeveloper.bms.server.extensions.ExtensionStatus
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.security.SecretBox
import com.ideasdeveloper.bms.server.security.SecretDecryptionException
import com.ideasdeveloper.bms.server.security.SecretsUnavailableException
import kotlinx.serialization.json.Json
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.util.UUID

/** Id de la extension (el mismo de extension.json y de PropietariosImportSource.sourceId). */
const val PropietariosMondayId = "propietarios_monday"

/** Permiso del modulo Propietarios que exige la pantalla Importar y las herramientas MCP de esta fuente. */
const val PropietariosImportPermission = "propietarios.import"

/**
 * Error con un mensaje que se le puede mostrar al usuario o al agente tal cual (nunca lleva el token). [transient] marca
 * los fallos pasajeros de monday (red, tiempo agotado, 429, 5xx): el trabajo reintenta en vez de fallar.
 */
class PropietariosMondayException(message: String, val transient: Boolean = false, kind: MondayErrorKind? = null) : Exception(message) {
    /** Clase del fallo (ver [MondayReading.classify]); sin indicarla, pasajero si [transient] y permanente si no. */
    val kind: MondayErrorKind = kind ?: if (transient) MondayErrorKind.Transient else MondayErrorKind.Permanent
}

/**
 * Persistencia del token de monday en la tabla propia de la extension (ext_propietarios_monday__settings, fila id = 1).
 * El token se guarda sellado con la llave de la empresa; jamas se registra ni se devuelve a una pantalla o herramienta:
 * lo unico que se muestra es si esta configurado.
 */
object PropietariosMondaySettings {
    const val Table = "ext_propietarios_monday__settings"
    val UnavailableMessage = msg("No se pueden guardar secretos: falta la llave maestra del servidor (BMS_MASTER_KEY). Avisa al dueno del servidor.")

    /** La extension esta activa en la empresa (tenant_extensions.status = enabled); sin la tabla o la fila, no. */
    fun extensionEnabled(tenant: Connection): Boolean = try {
        tenant.prepareStatement("SELECT status FROM tenant_extensions WHERE extension_id = ?").use { query ->
            query.setString(1, PropietariosMondayId)
            query.executeQuery().use { it.next() && it.getString(1) == ExtensionStatus.Enabled }
        }
    } catch (failure: SQLException) {
        false
    }

    /** Hay un token guardado (no dice si se puede abrir). */
    fun configured(tenant: Connection): Boolean =
        tenant.prepareStatement("SELECT 1 FROM $Table WHERE id = 1 AND coalesce(token, '') <> ''").use { query ->
            query.executeQuery().use { it.next() }
        }

    /** El token ya abierto, o null si no hay o no se puede abrir (llave maestra ausente o distinta): no debe enviarse a monday. */
    fun loadToken(secrets: SecretBox, tenant: Connection): String? {
        val stored = tenant.prepareStatement("SELECT token FROM $Table WHERE id = 1").use { query ->
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }?.takeIf { it.isNotBlank() } ?: return null
        return try {
            secrets.open(tenant, stored).takeIf { it.isNotBlank() }
        } catch (failure: SecretsUnavailableException) {
            null
        } catch (failure: SecretDecryptionException) {
            null
        }
    }

    /** Guarda el token sellado (upsert); null o vacio lo borra. Sin llave maestra no guarda nada en claro. */
    fun saveToken(secrets: SecretBox, tenant: Connection, token: String?) {
        val clean = token?.trim()?.takeIf { it.isNotEmpty() }
        val sealed = clean?.let {
            try {
                secrets.seal(tenant, it)
            } catch (failure: SecretsUnavailableException) {
                throw PropietariosMondayException(tr(UnavailableMessage))
            }
        }
        tenant.prepareStatement(
            """
            INSERT INTO $Table (id, token) VALUES (1, ?)
            ON CONFLICT (id) DO UPDATE SET token = EXCLUDED.token, updated_at = CURRENT_TIMESTAMP
            """.trimIndent(),
        ).use { update ->
            update.setString(1, sealed)
            update.executeUpdate()
        }
    }
}

object MondayJobStatus {
    const val Reading = "reading"
    const val Preview = "preview"
    const val Applying = "applying"
    const val Done = "done"
    const val Failed = "failed"
    const val Cancelled = "cancelled"
}

/** Una importacion de un tablero. [applied] cuenta las filas ya procesadas (con cualquier resultado). */
data class MondayJob(
    val id: UUID,
    val boardId: String,
    val boardName: String,
    val targetDevelopmentId: UUID?,
    val status: String,
    val cursor: String?,
    val pages: Int,
    val retries: Int,
    val summary: MondaySummaryDto?,
    val mapping: MondayMapping,
    val total: Int,
    val applied: Int,
    val created: Int,
    val updated: Int,
    val skipped: Int,
    val failed: Int,
    val filesDone: Int,
    val filesFailed: Int,
    val message: String,
    val createdBy: UUID?,
    val createdAt: Instant,
    /** Tamano de pagina vigente de la lectura (baja ante complejidad y se conserva entre corridas). */
    val pageSize: Int = 50,
    /** Relecturas desde cero por cursor vencido; vuelve a 0 cuando una pagina se lee bien. */
    val restarts: Int = 0,
    val updatedAt: Instant = createdAt,
    /** Agente de IA que inicio la importacion (null: una persona en la pantalla, o una importacion anterior a la columna). */
    val createdByAgent: String? = null,
    /** ActivityActor.toStoredJson de quien empezo la importacion (null en las anteriores a la columna). */
    val startedActor: String? = null,
) {
    val active: Boolean get() = status == MondayJobStatus.Reading || status == MondayJobStatus.Applying

    /** Abierta: ocupa el unico lugar por empresa (tambien la que espera revision). */
    val open: Boolean get() = active || status == MondayJobStatus.Preview
}

/** Fila que no se pudo importar del todo (omitida, con error o con archivos que fallaron), para el resumen final. */
data class MondayRowProblem(val rowNo: Int, val title: String, val outcome: String, val message: String)

/** Fila pendiente: sin aplicar ([outcome] nulo) o ya aplicada con archivos por bajar ([lotId]). */
class MondayPendingRow(val rowNo: Int, val payload: String, val files: String, val outcome: String?, val lotId: UUID?)

/** Tablas y consultas de los trabajos de importacion (todo con parametros; los textos de monday nunca van en el SQL). */
object PropietariosMondayJobs {
    const val JobsTable = "ext_propietarios_monday__jobs"
    const val RowsTable = "ext_propietarios_monday__rows"
    val OpenJobMessage = msg("Ya hay una importacion en curso o por revisar; aplicala, cancelala o espera a que termine.")
    private val json = Json { ignoreUnknownKeys = true }

    // ---- Cola ----

    /** Pone en cola la lectura de un tablero. Solo hay una importacion en curso a la vez. */
    fun queueRead(
        tenant: Connection,
        boardId: String,
        boardName: String,
        targetDevelopmentId: UUID?,
        mapping: MondayMapping,
        createdBy: UUID?,
        createdByAgent: String? = null,
        starter: ActivityActor? = null,
    ): UUID {
        if (!PropietariosMondayClient.isBoardId(boardId)) throw PropietariosMondayException(tr("El id del tablero debe ser un numero."))
        if (recent(tenant, 20).any { it.open }) throw PropietariosMondayException(tr(OpenJobMessage))
        val id = UUID.randomUUID()
        try {
            tenant.prepareStatement(
                "INSERT INTO $JobsTable (id, board_id, board_name, target_development_id, status, mapping, created_by, created_by_agent, started_actor) VALUES (?, ?, ?, ?, 'reading', CAST(? AS jsonb), ?, ?, ?)",
            ).use { insert ->
                insert.setObject(1, id)
                insert.setString(2, boardId)
                insert.setString(3, boardName.take(200))
                insert.setObject(4, targetDevelopmentId)
                insert.setString(5, json.encodeToString(MondayMapping.serializer(), mapping))
                insert.setObject(6, createdBy)
                insert.setString(7, createdByAgent?.take(200))
                insert.setString(8, starter?.toStoredJson())
                insert.executeUpdate()
            }
        } catch (failure: SQLException) {
            // El indice unico parcial deja una sola importacion abierta por empresa (dos peticiones a la vez).
            if (failure.sqlState == "23505") throw PropietariosMondayException(tr(OpenJobMessage))
            throw failure
        }
        return id
    }

    /** Pasa de "preview" a "applying"; false si el trabajo ya no esta en revision. */
    fun requestApply(tenant: Connection, id: UUID): Boolean = changeStatus(tenant, id, MondayJobStatus.Applying, "", from = listOf(MondayJobStatus.Preview))

    /** Cancela un trabajo que aun no termino; false si ya habia terminado. */
    fun cancel(tenant: Connection, id: UUID): Boolean =
        changeStatus(tenant, id, MondayJobStatus.Cancelled, msg("Cancelada por el usuario."), from = listOf(MondayJobStatus.Reading, MondayJobStatus.Preview, MondayJobStatus.Applying))

    fun changeStatus(tenant: Connection, id: UUID, status: String, message: String, from: List<String>): Boolean =
        tenant.prepareStatement(
            "UPDATE $JobsTable SET status = ?, message = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ? AND status = ANY (?)",
        ).use { update ->
            update.setString(1, status)
            update.setString(2, message.take(500))
            update.setObject(3, id)
            update.setArray(4, tenant.createArrayOf("varchar", from.toTypedArray()))
            update.executeUpdate() > 0
        }

    // ---- Consultas ----

    private const val JobColumns =
        "id, board_id, board_name, target_development_id, status, cursor, pages, retries, summary::text, mapping::text, total, applied, created, updated, skipped, failed, " +
            "files_done, files_failed, message, created_by, created_at, page_size, restarts, updated_at, created_by_agent, started_actor"

    private fun toJob(rows: ResultSet) = MondayJob(
        id = rows.getObject(1, UUID::class.java),
        boardId = rows.getString(2),
        boardName = rows.getString(3),
        targetDevelopmentId = rows.getObject(4, UUID::class.java),
        status = rows.getString(5),
        cursor = rows.getString(6),
        pages = rows.getInt(7),
        retries = rows.getInt(8),
        summary = rows.getString(9)?.let { runCatching { json.decodeFromString(MondaySummaryDto.serializer(), it) }.getOrNull() },
        mapping = runCatching { json.decodeFromString(MondayMapping.serializer(), rows.getString(10)) }.getOrDefault(MondayMapping()),
        total = rows.getInt(11),
        applied = rows.getInt(12),
        created = rows.getInt(13),
        updated = rows.getInt(14),
        skipped = rows.getInt(15),
        failed = rows.getInt(16),
        filesDone = rows.getInt(17),
        filesFailed = rows.getInt(18),
        message = rows.getString(19).orEmpty(),
        createdBy = rows.getObject(20, UUID::class.java),
        createdAt = rows.getTimestamp(21).toInstant(),
        pageSize = rows.getInt(22),
        restarts = rows.getInt(23),
        updatedAt = rows.getTimestamp(24).toInstant(),
        createdByAgent = rows.getString(25),
        startedActor = rows.getString(26),
    )

    fun find(tenant: Connection, id: UUID): MondayJob? =
        tenant.prepareStatement("SELECT $JobColumns FROM $JobsTable WHERE id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { if (it.next()) toJob(it) else null }
        }

    fun recent(tenant: Connection, limit: Int): List<MondayJob> =
        tenant.prepareStatement("SELECT $JobColumns FROM $JobsTable ORDER BY created_at DESC LIMIT ?").use { query ->
            query.setInt(1, limit)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(toJob(rows)) } }
        }

    fun withStatus(tenant: Connection, status: String): List<MondayJob> =
        tenant.prepareStatement("SELECT $JobColumns FROM $JobsTable WHERE status = ? ORDER BY created_at").use { query ->
            query.setString(1, status)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(toJob(rows)) } }
        }

    fun statusOf(tenant: Connection, id: UUID): String? =
        tenant.prepareStatement("SELECT status FROM $JobsTable WHERE id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { if (it.next()) it.getString(1) else null }
        }

    const val LotsBatch = 500

    /**
     * Todas las filas del trabajo como lotes (hasta 5 000), para calcular el resumen de la vista previa con los duplicados
     * entre filas (el resumen necesita verlas todas). Se leen de [LotsBatch] en [LotsBatch] por numero de fila: nunca hay
     * un resultado de base de datos ni un texto JSON gigante en memoria, solo los lotes ya decodificados.
     */
    fun allLots(tenant: Connection, jobId: UUID): List<ImportedLot> {
        val lots = mutableListOf<ImportedLot>()
        var after = 0
        while (true) {
            var last = after
            var count = 0
            tenant.prepareStatement("SELECT row_no, payload::text FROM $RowsTable WHERE job_id = ? AND row_no > ? ORDER BY row_no LIMIT ?").use { query ->
                query.setObject(1, jobId)
                query.setInt(2, after)
                query.setInt(3, LotsBatch)
                query.executeQuery().use { rows ->
                    while (rows.next()) {
                        last = rows.getInt(1)
                        count++
                        runCatching { MondayRowDto.decode(rows.getString(2)) }.getOrNull()?.let { lots += it }
                    }
                }
            }
            if (count < LotsBatch) return lots
            after = last
        }
    }

    /** Cuantos archivos hay por descargar en las filas del trabajo. */
    fun fileCount(tenant: Connection, jobId: UUID): Int =
        tenant.prepareStatement("SELECT coalesce(sum(jsonb_array_length(files)), 0) FROM $RowsTable WHERE job_id = ?").use { query ->
            query.setObject(1, jobId)
            query.executeQuery().use { if (it.next()) it.getInt(1) else 0 }
        }

    /** Filas omitidas, con error o con algun mensaje (archivos que fallaron): las primeras [limit]. */
    fun problems(tenant: Connection, jobId: UUID, limit: Int): List<MondayRowProblem> =
        tenant.prepareStatement(
            "SELECT row_no, coalesce(payload->>'lotNumber', ''), coalesce(outcome, ''), message FROM $RowsTable " +
                "WHERE job_id = ? AND (outcome IN ('skipped', 'failed') OR message <> '') ORDER BY row_no LIMIT ?",
        ).use { query ->
            query.setObject(1, jobId)
            query.setInt(2, limit)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(MondayRowProblem(rows.getInt(1), rows.getString(2), rows.getString(3), rows.getString(4).orEmpty())) } }
        }

    /** Filas por trabajar: las sin aplicar y las aplicadas a las que aun les faltan archivos. */
    fun pending(tenant: Connection, jobId: UUID, limit: Int): List<MondayPendingRow> =
        tenant.prepareStatement(
            "SELECT row_no, payload::text, files::text, outcome, lot_id FROM $RowsTable WHERE job_id = ? AND (outcome IS NULL OR files_pending) ORDER BY row_no LIMIT ?",
        ).use { query ->
            query.setObject(1, jobId)
            query.setInt(2, limit)
            query.executeQuery().use { rows ->
                buildList { while (rows.next()) add(MondayPendingRow(rows.getInt(1), rows.getString(2), rows.getString(3).orEmpty(), rows.getString(4), rows.getObject(5, UUID::class.java))) }
            }
        }

    // ---- Lectura: una pagina por paso ----

    /**
     * Guarda las filas de una pagina, el cursor y el contador de paginas, juntos. Repetir la pagina no duplica filas
     * (indice por elemento). Un trabajo cancelado mientras se leia no se toca. Al leer la ultima pagina el cursor queda
     * vacio y el trabajo sigue en "reading" hasta que se calcule el resumen ([moveToPreview]).
     */
    fun savePage(tenant: Connection, jobId: UUID, rows: List<Triple<String, String, String>>, nextCursor: String): Boolean =
        inTransaction(tenant) {
            if (statusOf(tenant, jobId) != MondayJobStatus.Reading) return@inTransaction false
            tenant.prepareStatement(
                "INSERT INTO $RowsTable (job_id, row_no, item_id, payload, files) " +
                    "VALUES (?, (SELECT coalesce(max(row_no), 0) + 1 FROM $RowsTable WHERE job_id = ?), ?, CAST(? AS jsonb), CAST(? AS jsonb)) " +
                    "ON CONFLICT (job_id, item_id) DO NOTHING",
            ).use { insert ->
                // Una por una: cada fila toma el siguiente numero libre (las repetidas se descartan por elemento).
                rows.forEach { (itemId, payload, files) ->
                    insert.setObject(1, jobId)
                    insert.setObject(2, jobId)
                    insert.setString(3, itemId)
                    insert.setString(4, payload)
                    insert.setString(5, files)
                    insert.executeUpdate()
                }
            }
            tenant.prepareStatement(
                "UPDATE $JobsTable SET cursor = ?, total = (SELECT count(*) FROM $RowsTable WHERE job_id = ?), pages = pages + 1, retries = 0, restarts = 0, " +
                    "message = '', updated_at = CURRENT_TIMESTAMP WHERE id = ? AND status = 'reading'",
            ).use { update ->
                update.setString(1, nextCursor)
                update.setObject(2, jobId)
                update.setObject(3, jobId)
                update.executeUpdate()
            }
            true
        }

    /** Pasa un trabajo que termino de leer a revision, con su resumen guardado; false si ya no esta leyendo. */
    fun moveToPreview(tenant: Connection, jobId: UUID, summary: MondaySummaryDto): Boolean =
        tenant.prepareStatement(
            "UPDATE $JobsTable SET status = 'preview', summary = CAST(? AS jsonb), message = '', retries = 0, updated_at = CURRENT_TIMESTAMP WHERE id = ? AND status = 'reading'",
        ).use { update ->
            update.setString(1, json.encodeToString(MondaySummaryDto.serializer(), summary))
            update.setObject(2, jobId)
            update.executeUpdate() > 0
        }

    const val RetentionDays = 30
    const val PurgeLimit = 5

    /**
     * Borra trabajos terminados, fallidos o cancelados con mas de [RetentionDays] dias (hasta [PurgeLimit] por pasada); sus filas se van por
     * FK en cascada. Cada trabajo queda antes en el registro de actividad, en la misma transaccion que el borrado.
     */
    fun purgeOld(tenant: Connection): Int = inTransaction(tenant) {
        val due = tenant.prepareStatement(
            "SELECT id, board_name, status FROM $JobsTable WHERE status IN ('done', 'failed', 'cancelled') " +
                "AND updated_at < CURRENT_TIMESTAMP - make_interval(days => ?) ORDER BY updated_at LIMIT ? FOR UPDATE SKIP LOCKED",
        ).use { query ->
            query.setInt(1, RetentionDays)
            query.setInt(2, PurgeLimit)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(PropietariosMondayActivity.PurgedJob(rows.getObject(1, UUID::class.java), rows.getString(2), rows.getString(3))) } }
        }
        due.forEach { PropietariosMondayActivity.purged(tenant, it, RetentionDays) }
        if (due.isEmpty()) return@inTransaction 0
        tenant.prepareStatement("DELETE FROM $JobsTable WHERE id = ANY (?)").use { delete ->
            val ids = tenant.createArrayOf("uuid", due.map { it.id }.toTypedArray())
            try {
                delete.setArray(1, ids)
                delete.executeUpdate()
            } finally {
                ids.free()
            }
        }
    }

    /**
     * Relee el tablero desde cero (cursor vencido): primero cambia el trabajo (solo si sigue leyendo, y cuenta la relectura)
     * y solo entonces borra las filas leidas. false si el trabajo ya no estaba leyendo.
     */
    fun restartReading(tenant: Connection, jobId: UUID): Boolean = inTransaction(tenant) {
        val changed = tenant.prepareStatement(
            "UPDATE $JobsTable SET cursor = NULL, pages = 0, total = 0, retries = 0, restarts = restarts + 1, message = 'Se relee el tablero desde el inicio.', updated_at = CURRENT_TIMESTAMP WHERE id = ? AND status = 'reading'",
        ).use { update ->
            update.setObject(1, jobId)
            update.executeUpdate()
        }
        if (changed != 1) return@inTransaction false
        tenant.prepareStatement("DELETE FROM $RowsTable WHERE job_id = ?").use { delete ->
            delete.setObject(1, jobId)
            delete.executeUpdate()
        }
        true
    }

    /** Guarda el tamano de pagina vigente para las siguientes corridas. */
    fun savePageSize(tenant: Connection, jobId: UUID, pageSize: Int) {
        tenant.prepareStatement("UPDATE $JobsTable SET page_size = ? WHERE id = ? AND status = 'reading'").use { update ->
            update.setInt(1, pageSize)
            update.setObject(2, jobId)
            update.executeUpdate()
        }
    }

    /** Suma un reintento por un error temporal y deja el mensaje; devuelve los reintentos seguidos. */
    fun bumpRetries(tenant: Connection, jobId: UUID, message: String): Int =
        tenant.prepareStatement("UPDATE $JobsTable SET retries = retries + 1, message = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ? RETURNING retries").use { update ->
            update.setString(1, message.take(500))
            update.setObject(2, jobId)
            update.executeQuery().use { if (it.next()) it.getInt(1) else 0 }
        }

    fun resetRetries(tenant: Connection, jobId: UUID) {
        tenant.prepareStatement("UPDATE $JobsTable SET retries = 0 WHERE id = ? AND retries <> 0").use { update ->
            update.setObject(1, jobId)
            update.executeUpdate()
        }
    }

    // ---- Aplicacion ----

    /** Guarda el resultado de aplicar el lote de una fila, con su id; [filesPending] deja los archivos para despues. */
    fun saveApplied(tenant: Connection, jobId: UUID, rowNo: Int, outcome: String, message: String, lotId: UUID?, filesPending: Boolean) {
        tenant.prepareStatement("UPDATE $RowsTable SET outcome = ?, message = ?, lot_id = ?, files_pending = ? WHERE job_id = ? AND row_no = ?").use { update ->
            update.setString(1, outcome)
            update.setString(2, message.take(500))
            update.setObject(3, lotId)
            update.setBoolean(4, filesPending)
            update.setObject(5, jobId)
            update.setInt(6, rowNo)
            update.executeUpdate()
        }
    }

    /** Cierra los archivos de una fila (con el aviso de los que fallaron, si los hay). */
    fun finishFiles(tenant: Connection, jobId: UUID, rowNo: Int, message: String) {
        tenant.prepareStatement("UPDATE $RowsTable SET files_pending = false, message = CASE WHEN ? = '' THEN message ELSE ? END WHERE job_id = ? AND row_no = ?").use { update ->
            update.setString(1, message)
            update.setString(2, message.take(500))
            update.setObject(3, jobId)
            update.setInt(4, rowNo)
            update.executeUpdate()
        }
    }

    /** Claves de importacion ya guardadas como adjuntos del lote, para no volver a bajar esos archivos. */
    fun attachedKeys(tenant: Connection, lotId: UUID, keys: Collection<String>): Set<String> = try {
        tenant.prepareStatement("SELECT import_key FROM propietarios_attachments WHERE lot_id = ? AND import_key = ANY (?)").use { query ->
            query.setObject(1, lotId)
            query.setArray(2, tenant.createArrayOf("varchar", keys.toTypedArray()))
            query.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
        }
    } catch (failure: SQLException) {
        // Sin esa consulta se descarga de mas; attachFile no duplica un adjunto con la misma clave.
        emptySet()
    }

    fun addFiles(tenant: Connection, jobId: UUID, done: Int, failed: Int) {
        if (done == 0 && failed == 0) return
        tenant.prepareStatement("UPDATE $JobsTable SET files_done = files_done + ?, files_failed = files_failed + ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?").use { update ->
            update.setInt(1, done)
            update.setInt(2, failed)
            update.setObject(3, jobId)
            update.executeUpdate()
        }
    }

    /** Recuenta los resultados de las filas del trabajo (idempotente: siempre sale de las filas, no de sumas). */
    fun recount(tenant: Connection, jobId: UUID) {
        fun count(outcome: String?) =
            "(SELECT count(*) FROM $RowsTable r WHERE r.job_id = j.id AND " + (if (outcome == null) "r.outcome IS NOT NULL)" else "r.outcome = '$outcome')")
        tenant.prepareStatement(
            "UPDATE $JobsTable j SET applied = ${count(null)}, created = ${count("created")}, updated = ${count("updated")}, " +
                "skipped = ${count("skipped")}, failed = ${count("failed")}, updated_at = CURRENT_TIMESTAMP WHERE j.id = ?",
        ).use { update ->
            update.setObject(1, jobId)
            update.executeUpdate()
        }
    }

    /** Cancela con un mensaje propio (por ejemplo, perdida de permiso); false si el trabajo ya habia terminado. */
    fun cancelWithMessage(tenant: Connection, id: UUID, message: String): Boolean =
        changeStatus(tenant, id, MondayJobStatus.Cancelled, message, from = listOf(MondayJobStatus.Reading, MondayJobStatus.Preview, MondayJobStatus.Applying))

    fun <T> inTransaction(tenant: Connection, block: () -> T): T {
        // Si quien llama ya abrio una transaccion, esa transaccion es suya: no se confirma ni se revierte aqui.
        if (!tenant.autoCommit) return block()
        tenant.autoCommit = false
        try {
            val result = block()
            tenant.commit()
            return result
        } catch (failure: Throwable) {
            runCatching { tenant.rollback() }.onFailure(failure::addSuppressed)
            throw failure
        } finally {
            tenant.autoCommit = true
        }
    }
}
