package com.ideasdeveloper.bms.modules.propietarios.api

import com.ideasdeveloper.bms.server.i18n.msg

/** Estados fijos de un lote: los filtros, los totales y los agentes dependen de estos codigos. */
enum class LotStatus(val code: String, val label: String) {
    Disponible("disponible", msg("Disponible")),
    Reservado("reservado", msg("Reservado")),
    Vendido("vendido", msg("Vendido")),
    EnConstruccion("en_construccion", msg("En construcción")),
    Construido("construido", msg("Construido"));

    companion object {
        fun fromCode(code: String?): LotStatus? = entries.firstOrNull { it.code == code?.trim()?.lowercase() }

        /** Acepta la etiqueta visible (sin distinguir mayusculas) y, por comodidad, el codigo. */
        fun fromLabel(label: String?): LotStatus? {
            val text = label?.trim().orEmpty()
            return entries.firstOrNull { it.label.equals(text, ignoreCase = true) } ?: fromCode(text)
        }
    }
}

/** Se lanza por una regla del modulo (limites, referencias que no existen); el mensaje se muestra al usuario. */
class PropietariosValidationException(message: String) : Exception(message)
