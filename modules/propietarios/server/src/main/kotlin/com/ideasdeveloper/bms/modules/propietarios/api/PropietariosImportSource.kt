package com.ideasdeveloper.bms.modules.propietarios.api

import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.storage.ModuleFiles
import com.ideasdeveloper.bms.ui.UiNode
import java.math.BigDecimal
import java.sql.Connection
import java.time.Duration
import java.time.LocalDate
import java.util.UUID

/**
 * Un lugar desde donde se pueden importar datos (por ejemplo Monday). Las extensiones del modulo lo implementan: Propietarios lista
 * las activas en la pantalla "Importar", corre su trabajo pendiente en el trabajo `import-runner` y ofrece sus herramientas a los agentes.
 */
interface PropietariosImportSource {
    /** El id de la extension, por ejemplo "propietarios_monday". */
    val sourceId: String

    /** Lo que ve el usuario, por ejemplo "Monday". */
    val title: String

    fun enabled(tenant: Connection, companyCode: String): Boolean

    /** El cuerpo de la pantalla de importacion de esta fuente ([params] son los parametros de la pantalla). */
    fun screen(context: PropietariosImportContext, params: Map<String, String>): List<UiNode>

    /** Una operacion de la pantalla (POST); [values] es lo que envio el formulario. */
    fun action(context: PropietariosImportContext, op: String, values: Map<String, String>): PropietariosImportReply

    /** Herramientas para agentes (permiso propietarios.import); Propietarios las suma a las suyas. */
    val mcpTools: List<McpTool> get() = emptyList()

    /** Adelanta la lectura y la aplicacion y devuelve las filas procesadas. Corto, idempotente, errores al registro. */
    fun runPending(context: PropietariosImportJobContext, budget: Duration): Int
}

class PropietariosImportContext(
    val access: ModuleAccessService,
    val tenant: Connection,
    val companyCode: String,
    val permissions: ModulePermissions,
    val author: String,
    val today: LocalDate,
)

class PropietariosImportJobContext(
    val access: ModuleAccessService,
    val tenant: Connection,
    val companyCode: String,
    val files: ModuleFiles,
    val today: LocalDate,
)

/** La respuesta a una accion: el aviso que se muestra, si es un error y los parametros de la pantalla que sigue. */
data class PropietariosImportReply(val notice: String, val error: Boolean = false, val params: Map<String, String> = emptyMap())

/** Un propietario de una fila importada. El correo, el telefono, el porcentaje y la fecha de inicio son opcionales. */
data class ImportedOwner(
    val name: String,
    val email: String = "",
    val phone: String = "",
    val sharePercent: BigDecimal? = null,
    val startsOn: LocalDate? = null,
)

/** Un lote de la fuente. [key] es el id del elemento en la fuente: es la import_key del lote. */
data class ImportedLot(
    val key: String,
    val lotNumber: String,
    val developmentName: String? = null,
    val registerNumber: String = "",
    val propertyName: String = "",
    val propertyType: String = "",
    val status: LotStatus? = null,
    val areaM2: BigDecimal? = null,
    val latitude: BigDecimal? = null,
    val longitude: BigDecimal? = null,
    val mapUrl: String = "",
    val notes: String = "",
    val owners: List<ImportedOwner> = emptyList(),
)

/** Lo que haria una importacion, para la vista previa. */
data class LotImportSummary(
    val lots: Int,
    val developments: List<String>,
    val owners: Int,
    val ownersWithoutEmail: List<String>,
    val totalAreaM2: BigDecimal,
    val duplicateLots: List<String>,
    val problems: List<String>,
)

sealed class LotImportOutcome {
    data class Created(val lotId: UUID) : LotImportOutcome()
    data class Updated(val lotId: UUID) : LotImportOutcome()
    data class Skipped(val reason: String) : LotImportOutcome()
}
