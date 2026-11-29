package com.ideasdeveloper.bms.modules.eventos.api

import java.util.UUID

/** State of an event. A private event shows Published as "Confirmado" and Draft as "Tentativo" (see EventosRules.statusLabel). */
enum class EventStatus(val code: String) {
    Draft("borrador"),
    Published("publicado"),
    Full("lleno"),
    Done("realizado"),
    Cancelled("cancelado"),
    ;

    companion object {
        fun fromCode(code: String?): EventStatus? {
            val wanted = code?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.code == wanted }
        }
    }
}

/** An active user of the company that can use the module (owner or holder of an eventos.* permission). */
data class EventosUser(val id: UUID, val name: String, val email: String)
