package com.ideasdeveloper.bms.modules.compras.api

import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.ui.UiTone
import java.util.UUID

/** Error de validacion o de regla de negocio: el mensaje (en espanol) se muestra tal cual al usuario. */
class ComprasValidationException(message: String) : RuntimeException(message)

/** Estados de una solicitud; [id] es el valor guardado en `compras_requests.status`. */
enum class RequestStatus(val id: String, val label: String, val tone: String) {
    Draft("draft", msg("Borrador"), UiTone.Neutral),
    Quoting("quoting", msg("En cotizacion"), UiTone.Info),
    PendingApproval("pending_approval", msg("Pendiente de aprobacion"), UiTone.Warning),
    Approved("approved", msg("Aprobada"), UiTone.Success),
    Rejected("rejected", msg("Rechazada"), UiTone.Danger),
    InProgress("in_progress", msg("Comprada / en progreso"), UiTone.Info),
    Completed("completed", msg("Completada"), UiTone.Success),
    Cancelled("cancelled", msg("Cancelada"), UiTone.Neutral);

    /** Completada o cancelada: ya no se edita ni siquiera con manage. */
    val terminal: Boolean get() = this == Completed || this == Cancelled

    /** Cuenta como abierta en el informe de altas y criticas. */
    val open: Boolean get() = this != Completed && this != Cancelled && this != Rejected

    companion object {
        fun fromId(id: String?): RequestStatus? = entries.firstOrNull { it.id == id }

        /** Estados que cuentan como compra aprobada en los totales. */
        val Approvals: Set<RequestStatus> = setOf(Approved, InProgress, Completed)
    }
}

/** Prioridad de una solicitud; [rank] mayor = mas urgente. */
enum class Priority(val id: String, val label: String, val tone: String, val rank: Int) {
    Low("low", msg("Baja"), UiTone.Neutral, 0),
    Medium("medium", msg("Media"), UiTone.Info, 1),
    High("high", msg("Alta"), UiTone.Warning, 2),
    Critical("critical", msg("Critica"), UiTone.Danger, 3);

    companion object {
        fun fromId(id: String?): Priority? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Quien hace la operacion: [name] para el historial propio del modulo; [activity] para el registro de actividad de
 * la empresa (persona, agente, importacion...), que es el que se escribe en cada cambio.
 */
data class Actor(val userId: UUID?, val name: String, val permissions: ModulePermissions, val activity: ActivityActor) {
    val isOwner: Boolean get() = permissions.businessOwner || permissions.serverOwner

    fun can(permission: String): Boolean = isOwner || permissions.has(permission)

    /** Es [id] el propio actor (false si alguno es nulo). */
    fun isUser(id: UUID?): Boolean = userId != null && userId == id
}
