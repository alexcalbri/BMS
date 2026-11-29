package com.ideasdeveloper.bms.modules.mantenimiento.api

import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.storage.ModuleFiles
import com.ideasdeveloper.bms.ui.UiNode
import java.math.BigDecimal
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Un lugar desde donde importar datos (por ejemplo Monday). Las extensiones del módulo lo implementan: Mantenimiento lista las activas
 * en la pantalla "Importar", ejecuta su trabajo pendiente en `import-runner` y ofrece sus herramientas a los agentes.
 */
interface MantenimientoImportSource {
    /** El id de la extensión, por ejemplo "mantenimiento_monday". */
    val sourceId: String

    /** Lo que ve el usuario, por ejemplo "Monday". */
    val title: String

    fun enabled(tenant: Connection, companyCode: String): Boolean

    /** El cuerpo de la pantalla de importación de esta fuente ([params] son los parámetros de la pantalla). */
    fun screen(context: MantenimientoImportContext, params: Map<String, String>): List<UiNode>

    /** Una operación de la pantalla (POST); [values] es lo que envió el formulario. */
    fun action(context: MantenimientoImportContext, op: String, values: Map<String, String>): MantenimientoImportReply

    /** Herramientas para agentes (permiso mantenimiento.import); Mantenimiento las suma a las suyas. */
    val mcpTools: List<McpTool> get() = emptyList()

    /** Avanza la lectura y la aplicación y devuelve las filas procesadas. Corto, idempotente, errores registrados. */
    fun runPending(context: MantenimientoImportJobContext, budget: Duration): Int
}

class MantenimientoImportContext(
    val access: ModuleAccessService,
    val tenant: Connection,
    val companyCode: String,
    val permissions: ModulePermissions,
    val author: String,
    val today: LocalDate,
)

class MantenimientoImportJobContext(
    val access: ModuleAccessService,
    val tenant: Connection,
    val companyCode: String,
    val files: ModuleFiles,
    val today: LocalDate,
)

/** La respuesta a una acción: el aviso que se muestra, si es un error y los parámetros de la pantalla siguiente. */
data class MantenimientoImportReply(val notice: String, val error: Boolean = false, val params: Map<String, String> = emptyMap())

data class ImportedCheck(val key: String, val text: String, val done: Boolean = false)

data class ImportedNote(val key: String, val author: String, val at: Instant?, val body: String)

data class ImportedPlan(
    /** El id del elemento en la fuente (por ejemplo `monday:<itemId>`): es el import_key del plan. */
    val key: String,
    val title: String,
    val description: String = "",
    val propertyName: String? = null,
    val assetName: String? = null,
    val frequency: PlanFrequency,
    val intervalDays: Int? = null,
    val nextDue: LocalDate? = null,
    val priority: OrderPriority = OrderPriority.Medium,
    val assigneeEmail: String? = null,
    val assigneeName: String? = null,
    val checklist: List<ImportedCheck> = emptyList(),
)

data class ImportedOrder(
    /** El id del elemento en la fuente (por ejemplo `monday:<itemId>`): es el import_key de la orden. */
    val key: String,
    val kind: OrderKind,
    val status: OrderStatus,
    val title: String,
    val description: String = "",
    val propertyName: String? = null,
    val assetName: String? = null,
    val department: String = "",
    val priority: OrderPriority = OrderPriority.Medium,
    val dueDate: LocalDate? = null,
    val assigneeEmail: String? = null,
    val assigneeName: String? = null,
    val quoteAmount: BigDecimal? = null,
    val quoteCurrency: String = "USD",
    val quotedBy: String = "",
    val costAmount: BigDecimal? = null,
    val requestedByName: String = "",
    val checklist: List<ImportedCheck> = emptyList(),
    val notes: List<ImportedNote> = emptyList(),
)

data class ImportSummary(
    val plans: Int,
    val orders: Int,
    val properties: List<String>,
    val assets: List<String>,
    val checklistItems: Int,
    val notes: Int,
    val files: Int,
    val matchedPeople: List<String>,
    val unmatchedPeople: List<String>,
    val problems: List<String>,
)

sealed class ImportOutcome {
    data class Created(val id: UUID) : ImportOutcome()
    data class Updated(val id: UUID) : ImportOutcome()
    data class Skipped(val reason: String) : ImportOutcome()
}
