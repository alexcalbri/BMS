package com.ideasdeveloper.bms.modules.crm.api

import com.ideasdeveloper.bms.server.extensions.ServerExtension
import com.ideasdeveloper.bms.server.outbound.OutboundSink
import java.sql.Connection
import java.time.LocalDate
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.UUID

/** Una accion de automatizacion que aporta un proveedor: su id (el que se guarda en la regla) y su texto. */
data class CrmActionSpec(val id: String, val label: String)

/** Lo que una accion dejo hecho: el texto para la nota de la ejecucion. */
data class CrmActionResult(val message: String, val warning: Boolean = false)

/**
 * Lo que un proveedor necesita para ejecutar una accion sobre un lead.
 * [values] va vacio en las acciones que no piden datos (p. ej. las de fecha).
 */
class CrmActionContext(
    val tenant: Connection,
    val leadId: UUID,
    val lead: CrmLead,
    val stages: List<CrmStage>,
    val actor: CrmActor,
    val values: Map<String, String> = emptyMap(),
)

/**
 * Implementado por extensiones del CRM (p. ej. la extension de reservas) para aportar la ejecucion de acciones de
 * automatizacion sin que el CRM dependa de su codigo.
 */
interface CrmActionProvider {
    fun actionSpecs(): List<CrmActionSpec>
    fun execute(kind: String, context: CrmActionContext): CrmActionResult
}





