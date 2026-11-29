package com.ideasdeveloper.bms.extensions.cloudbeds

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

// Tipos de la integracion con Cloudbeds: son de esta extension (el CRM ya no los conoce).

data class CrmCloudbedsSettings(
    val enabled: Boolean,
    val apiKey: String?,
    val propertyId: String?,
    val paymentMethod: String,
    val welcomeEnabled: Boolean,
    val welcomeTemplateId: UUID?,
    val welcomeDaysBefore: Int,
    val welcomeHour: Int,
    val archiveOnCheckout: Boolean,
    val lastError: String,
    // ISO code (e.g. "US") sent when the reservation does not say the guest's country; Cloudbeds requires one.
    val defaultCountry: String = "",
) {
    val ready get() = enabled && !apiKey.isNullOrBlank()

    // Nunca imprimir la API key (este objeto viaja al facade y puede acabar en logs).
    override fun toString(): String =
        "CrmCloudbedsSettings(enabled=$enabled, apiKey=${if (apiKey.isNullOrBlank()) "null" else "***"}, propertyId=$propertyId, " +
            "paymentMethod=$paymentMethod, welcomeEnabled=$welcomeEnabled, welcomeTemplateId=$welcomeTemplateId, " +
            "welcomeDaysBefore=$welcomeDaysBefore, welcomeHour=$welcomeHour, archiveOnCheckout=$archiveOnCheckout, " +
            "lastError=$lastError, defaultCountry=$defaultCountry)"
}

// A free room for the asked dates, with the best total rate of its type for those guests.
data class CbRoom(
    val roomId: String,
    val roomName: String,
    val roomTypeId: String,
    val roomTypeName: String,
    val maxGuests: Int,
    val total: BigDecimal?,
    val rateId: String?,
)

// A room of a reservation: the room and the guests staying in it.
data class CbRoomRequest(val roomId: String, val roomTypeId: String, val adults: Int, val children: Int)

data class CbGuest(val firstName: String, val lastName: String, val email: String, val phone: String, val country: String, val zip: String)

class CrmCloudbedsException(message: String) : Exception(message)

/**
 * Algo que el usuario debe cambiar antes de que la accion siga. [warning] marca una regla (no un dato mal escrito), que las pantallas
 * muestran como advertencia en vez de como error. Es de esta extension: quien la recibe (pantallas, herramientas, automatizaciones)
 * tambien lo es, y en la frontera con el CRM se convierte en un [com.ideasdeveloper.bms.modules.crm.api.CrmValidationException].
 */
class CloudbedsNotice(message: String, val warning: Boolean = false) : Exception(message)

/** Lo que dejo una asignacion de habitacion o una reserva: el mensaje y si el usuario debe revisar algo en Cloudbeds. */
data class CloudbedsReservation(val message: String, val warning: Boolean)
