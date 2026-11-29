package com.ideasdeveloper.bms.modules.empleados.api

import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.ui.UiNode
import java.sql.Connection
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

/**
 * Un lugar desde donde se pueden importar datos (por ejemplo Monday). Las extensiones del modulo lo implementan: Empleados
 * lista las activas en la pantalla "Importar", ejecuta su trabajo pendiente en el job `import-runner` y ofrece sus
 * herramientas para agentes.
 */
interface EmpleadosImportSource {
    /** El id de la extension, por ejemplo "empleados_monday". */
    val sourceId: String

    /** Lo que ve el usuario, por ejemplo "Monday". */
    val title: String

    /**
     * El prefijo de las claves que esta fuente da a sus fichas y a lo que crea alrededor ("monday" en "monday:<itemId>"): con el se
     * ponen las claves de origen de las sedes que crea. Sin prefijo, esas sedes se crean sin clave de origen.
     */
    val catalogKeyPrefix: String? get() = null

    fun enabled(tenant: Connection, companyCode: String): Boolean

    /** El cuerpo de la pantalla de importacion de esta fuente ([params] son los parametros de la pantalla). */
    fun screen(context: EmpleadosImportContext, params: Map<String, String>): List<UiNode>

    /** Una operacion de la pantalla (POST); [values] es lo que envio el formulario. */
    fun action(context: EmpleadosImportContext, op: String, values: Map<String, String>): EmpleadosImportReply

    /** Herramientas para agentes (permiso empleados.import); Empleados las suma a las suyas. */
    val mcpTools: List<McpTool> get() = emptyList()

    /** Avanza la lectura y la aplicacion y devuelve las filas procesadas. Corto, idempotente y con errores registrados. */
    fun runPending(context: EmpleadosImportJobContext, budget: Duration): Int
}

class EmpleadosImportContext(
    val access: ModuleAccessService,
    val tenant: Connection,
    val companyCode: String,
    val permissions: ModulePermissions,
    val author: String,
    val today: LocalDate,
)

class EmpleadosImportJobContext(
    val access: ModuleAccessService,
    val tenant: Connection,
    val companyCode: String,
    val today: LocalDate,
)

/** La respuesta a una accion: el aviso que se muestra, si es un error y los parametros de la pantalla siguiente. */
data class EmpleadosImportReply(val notice: String, val error: Boolean = false, val params: Map<String, String> = emptyMap())

/** Una franja del horario habitual que trae la fuente (dia ISO 1..7). */
data class ImportedSlot(val weekday: Int, val start: LocalTime, val end: LocalTime)

data class ImportedEmployee(
    /** La clave en la fuente ("monday:<itemId>"): es el import_key de la ficha. */
    val key: String,
    val fullName: String,
    val jobTitle: String = "",
    val department: String? = null,
    val site: String? = null,
    val phone: String = "",
    val email: String = "",
    val availability: String = "",
    val notes: String = "",
    /** Vacio: no se toca el horario habitual existente. */
    val weekly: List<ImportedSlot> = emptyList(),
    val active: Boolean = true,
)

data class EmpleadosImportSummary(
    val employees: Int,
    val sites: List<String>,
    val departments: List<String>,
    val withSchedule: Int,
    val linkedUsers: List<String>,
    val problems: List<String>,
)

sealed class EmpleadosImportOutcome {
    /** [warning]: algo no se pudo aplicar pero la ficha se guardo (por ejemplo una sede que no cupo). */
    data class Created(val id: UUID, val warning: String? = null) : EmpleadosImportOutcome()

    data class Updated(val id: UUID, val warning: String? = null) : EmpleadosImportOutcome()

    data class Skipped(val reason: String) : EmpleadosImportOutcome()
}
