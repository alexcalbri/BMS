package com.ideasdeveloper.bms.modules.tareas.api

import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import java.util.UUID

/** Fixed task states: filters, kanban columns and the AI agent rely on them. */
enum class TaskStatus(val code: String, val label: String) {
    Pending("pending", msg("Pendiente")),
    InProgress("in_progress", msg("En curso")),
    Review("review", msg("En revisión")),
    Done("done", msg("Hecha")),
    Cancelled("cancelled", msg("Cancelada"));

    /** A task that still needs work: neither done nor cancelled. */
    val isOpen: Boolean get() = this != Done && this != Cancelled

    companion object {
        fun fromCode(code: String?): TaskStatus? = entries.firstOrNull { it.code == code?.trim()?.lowercase() }

        /** Accepts the visible label (any case) and, for convenience, the code. */
        fun fromLabel(label: String?): TaskStatus? {
            val text = label?.trim().orEmpty()
            return entries.firstOrNull { it.label.equals(text, ignoreCase = true) } ?: fromCode(text)
        }
    }
}

enum class TaskPriority(val code: String, val label: String) {
    Urgent("urgent", msg("Urgente")),
    High("high", msg("Alta")),
    Medium("medium", msg("Media")),
    Low("low", msg("Baja"));

    /** The label as shown to the viewer (the module's own catalog: "Alta" is "High" here); the posted value stays [label]. */
    fun text(): String = tr(label)

    companion object {
        fun fromCode(code: String?): TaskPriority? = entries.firstOrNull { it.code == code?.trim()?.lowercase() }

        fun fromLabel(label: String?): TaskPriority? {
            val text = label?.trim().orEmpty()
            return entries.firstOrNull { it.label.equals(text, ignoreCase = true) } ?: fromCode(text)
        }
    }
}

/** Raised for a rule of the module (limits, unknown references); the message is shown to the user. */
class TareasValidationException(message: String) : Exception(message)

/** A user that can be assigned: [label] is what screens and agents show (unique among the list). */
data class TareasUser(val id: UUID, val label: String, val email: String)
