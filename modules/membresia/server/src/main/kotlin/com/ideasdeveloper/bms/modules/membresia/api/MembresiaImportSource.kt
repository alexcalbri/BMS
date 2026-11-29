package com.ideasdeveloper.bms.modules.membresia.api

import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.ModuleJobContext
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.ui.UiNode
import java.math.BigDecimal
import java.sql.Connection
import java.time.LocalDate
import java.util.UUID

/**
 * Una extension que importa miembros desde otra herramienta (por ejemplo Monday). El modulo pone la pantalla Importar,
 * los permisos y las reglas de aplicacion ([MembresiaImportApply]); la extension lee el origen y entrega [ImportedMember].
 */
interface MembresiaImportSource {
    /** Id de la extension, por ejemplo "membresia_monday". */
    val sourceId: String

    /** Nombre para mostrar, por ejemplo "Monday". */
    val title: String

    fun enabled(tenant: Connection, companyCode: String): Boolean

    /** Piezas de la pantalla Importar de esta fuente. */
    fun screen(context: MembresiaImportContext, params: Map<String, String>): List<UiNode>

    /** Una accion de la pantalla (op); devuelve el aviso y los parametros para volver a la pantalla. */
    fun action(context: MembresiaImportContext, op: String, values: Map<String, String>): MembresiaImportReply

    /** Herramientas MCP de la fuente (permiso membresia.import); MembresiaMcpTools las suma. */
    val mcpTools: List<McpTool>
        get() = emptyList()

    /**
     * Trabajo pendiente de la fuente (leer un tablero, aplicar filas): el Core no programa los jobs de las extensiones,
     * asi que el modulo llama esto cada minuto por cada empresa que la tenga activa. Debe terminar dentro de [budget].
     */
    fun runPending(job: ModuleJobContext, budget: java.time.Duration) {}
}

class MembresiaImportContext(
    val access: ModuleAccessService,
    val tenant: Connection,
    val companyCode: String,
    val permissions: ModulePermissions,
    val author: String,
    val today: LocalDate,
) {
    /** Quien importa, para el registro de actividad: la importacion de quien la empezo (con "Agente de" si fue un agente). */
    val activity: ActivityActor get() = ActivityActor.import(permissions.activityActor)
}

data class MembresiaImportReply(val notice: String, val error: Boolean = false, val params: Map<String, String> = emptyMap())

data class ImportedVisit(val key: String, val date: LocalDate, val guestName: String? = null)

data class ImportedMember(
    val key: String,
    val name: String,
    val email: String = "",
    val phone: String = "",
    /** Etiqueta -> valor (Documento, Fecha de nacimiento, Contacto de emergencia, País): van a campos personalizados de Clientes. */
    val customerFields: Map<String, String> = emptyMap(),
    val planName: String,
    val startsOn: LocalDate?,
    val endsOn: LocalDate?,
    val amount: BigDecimal?,
    val guestPasses: Int? = null,
    val source: String = "",
    val hostName: String = "",
    val unit: String = "",
    val notes: String = "",
    val cancelled: Boolean = false,
    val visits: List<ImportedVisit> = emptyList(),
)

data class ImportPlanProposal(val name: String, val price: BigDecimal, val durationDays: Int, val guestPasses: Int)

data class ImportSummary(
    val members: Int,
    val newPlans: List<ImportPlanProposal>,
    val visits: Int,
    val customerFields: List<String>,
    val problems: List<String>,
)

sealed class ImportOutcome {
    data class Created(val membershipId: UUID) : ImportOutcome()
    data class Updated(val membershipId: UUID) : ImportOutcome()
    data class Skipped(val reason: String) : ImportOutcome()
}

/** Resultado de [MembresiaImportApply.ensureCustomerFields]: etiqueta -> field_key, y las etiquetas omitidas por no haber un campo compatible. */
data class CustomerFieldsResult(val keys: Map<String, String>, val skipped: List<String>)
