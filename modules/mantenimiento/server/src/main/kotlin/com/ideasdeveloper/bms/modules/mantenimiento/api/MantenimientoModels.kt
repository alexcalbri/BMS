package com.ideasdeveloper.bms.modules.mantenimiento.api

import com.ideasdeveloper.bms.server.i18n.msg
import java.util.UUID

/** Tipo de orden: preventiva (por plan), correctiva (avería o a mano) o proyecto (con aprobación). */
enum class OrderKind(val id: String, val label: String) {
    Preventive("preventive", msg("Preventiva")),
    Corrective("corrective", msg("Correctiva")),
    Project("project", msg("Proyecto"));

    companion object {
        fun fromId(id: String?): OrderKind? = entries.firstOrNull { it.id == id?.trim()?.lowercase() }

        /** Acepta la etiqueta visible (sin importar mayúsculas) y, por comodidad, el código. */
        fun fromLabel(label: String?): OrderKind? {
            val text = label?.trim().orEmpty()
            return entries.firstOrNull { it.label.equals(text, ignoreCase = true) } ?: fromId(text)
        }
    }
}

/** Estados fijos de una orden: filtros, tablero y agentes dependen de ellos. */
enum class OrderStatus(val id: String, val label: String) {
    Requested("requested", msg("Pendiente de aprobación")),
    Quoting("quoting", msg("En cotización")),
    Open("open", msg("Abierta")),
    InProgress("in_progress", msg("En curso")),
    OnHold("on_hold", msg("En espera")),
    Done("done", msg("Completada")),
    Rejected("rejected", msg("Rechazada")),
    Cancelled("cancelled", msg("Cancelada"));

    /** Sigue necesitando trabajo o decisión: ni completada, ni rechazada, ni cancelada. */
    val isActive: Boolean get() = this != Done && this != Rejected && this != Cancelled

    /** Estados de trabajo: la orden ya fue aprobada (o no lo necesita) y no está cerrada. */
    val isWorking: Boolean get() = this == Open || this == InProgress || this == OnHold

    companion object {
        fun fromId(id: String?): OrderStatus? = entries.firstOrNull { it.id == id?.trim()?.lowercase() }

        fun fromLabel(label: String?): OrderStatus? {
            val text = label?.trim().orEmpty()
            return entries.firstOrNull { it.label.equals(text, ignoreCase = true) } ?: fromId(text)
        }
    }
}

enum class OrderPriority(val id: String, val label: String) {
    Urgent("urgent", msg("Urgente")),
    High("high", msg("Alta")),
    Medium("medium", msg("Media")),
    Low("low", msg("Baja"));

    companion object {
        fun fromId(id: String?): OrderPriority? = entries.firstOrNull { it.id == id?.trim()?.lowercase() }

        fun fromLabel(label: String?): OrderPriority? {
            val text = label?.trim().orEmpty()
            return entries.firstOrNull { it.label.equals(text, ignoreCase = true) } ?: fromId(text)
        }
    }
}

enum class PlanFrequency(val id: String, val label: String) {
    Monthly("monthly", msg("Mensual")),
    Quarterly("quarterly", msg("Trimestral")),
    Yearly("yearly", msg("Anual")),
    EveryNDays("every_n_days", msg("Cada cierto número de días"));

    companion object {
        fun fromId(id: String?): PlanFrequency? = entries.firstOrNull { it.id == id?.trim()?.lowercase() }

        fun fromLabel(label: String?): PlanFrequency? {
            val text = label?.trim().orEmpty()
            return entries.firstOrNull { it.label.equals(text, ignoreCase = true) } ?: fromId(text)
        }
    }
}

/** Un usuario asignable: [label] es lo que ven pantallas y agentes (único dentro de la lista). */
data class MantenimientoUser(val id: UUID, val label: String, val email: String?)
