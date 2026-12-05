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
) {
    /**
     * CRM 0.44.2: la persona que cambio la etapa en pantalla ya vio y confirmo el aviso de [CrmActionProvider.preflight] de esta accion.
     * Solo es true en ese caso; los agentes, las cadenas de automatizaciones, las importaciones y las fechas la dejan en false.
     */
    var confirmed: Boolean = false
        internal set
}

/**
 * Implementado por extensiones del CRM (p. ej. la extension de reservas) para aportar la ejecucion de acciones de
 * automatizacion sin que el CRM dependa de su codigo.
 */
interface CrmActionProvider {
    fun actionSpecs(): List<CrmActionSpec>
    fun execute(kind: String, context: CrmActionContext): CrmActionResult

    /**
     * CRM 0.44.2, comprobacion previa: antes de que una persona cambie la etapa de [lead] en pantalla, el CRM pregunta a la accion [kind] si
     * necesita un aviso. Devuelve el texto del aviso (el CRM lo muestra con continuar/cancelar) o null si no hay nada que avisar. Con la
     * confirmacion, [execute] recibe [CrmActionContext.confirmed] = true; sin ella (origenes no interactivos) la accion debe negarse sola.
     * No debe escribir nada ni llamar a sistemas externos.
     */
    fun preflight(kind: String, lead: CrmLead): String? = null
}





