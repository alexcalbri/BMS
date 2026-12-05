package com.ideasdeveloper.bms.extensions.cloudbeds

import com.ideasdeveloper.bms.modules.crm.api.CrmReservationResult
import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.api.CrmItem
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmLeadAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmStage
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.i18n.tr
import java.sql.Connection
import java.time.LocalDate
import java.util.UUID

/**
 * Lo que Cloudbeds hace sobre los items de un lead: asignar una habitacion libre y crear la reserva de las elegidas. Lo comparten las
 * pantallas, las herramientas MCP y las automatizaciones, para que todos sigan las mismas reglas. Lanzan [CloudbedsNotice].
 */
object CloudbedsItemActions {
    /**
     * Asigna una habitación libre al lead como elegida para una estadía. [params]: start, end, adults,
     * children (ver [CrmCloudbedsScreens.stay]), room, type, roomName, typeName, total, max.
     */
    fun assignRoom(host: CrmHost, tenant: Connection, lead: CrmLead, params: Map<String, String>, actor: CrmActor, today: LocalDate): CloudbedsReservation {
        host.extensionInactiveReason(tenant, CloudbedsExtensionId)?.let { throw CloudbedsNotice(it, warning = true) }
        val stay = try {
            CrmCloudbedsScreens.stay(lead, params, today)
        } catch (failure: CrmValidationException) {
            throw CloudbedsNotice(failure.message.orEmpty())
        }
        val room = params["room"].orEmpty().takeIf { it.isNotBlank() && it.length <= 60 } ?: throw CloudbedsNotice(tr("Habitacion invalida."))
        val chosenDates = host.chosenRooms(tenant, lead.id).map { it.startsOn to it.endsOn }.toSet()
        if (chosenDates.isNotEmpty() && chosenDates != setOf(stay.start to stay.end)) {
            throw CloudbedsNotice(tr("Las habitaciones de una reserva comparten fechas: quita las otras o busca con sus fechas."), warning = true)
        }
        val title = "${params["roomName"].orEmpty()} - ${params["typeName"].orEmpty()}".trim(' ', '-').ifEmpty { "Habitacion $room" }
        CrmAudit.atomically(tenant) {
            host.linkItem(
                tenant, lead.id, CrmCloudbedsStore.Source, room, title,
                subtitle = params["max"]?.toIntOrNull()?.takeIf { it > 0 }?.let { "Hasta $it personas" }.orEmpty(),
                price = params["total"]?.toBigDecimalOrNull(), status = "chosen", startsOn = stay.start, endsOn = stay.end,
                data = mapOf("roomTypeId" to params["type"].orEmpty(), "max" to params["max"].orEmpty(), "adults" to stay.adults.toString(), "children" to stay.children.toString()),
            )
            host.addActivity(
                tenant, lead.id, "item", "Habitacion asignada: $title, del ${stay.start} al ${stay.end}.", actor,
                CrmLeadAudit.Row(
                    ActivityActions.Updated, "Asigno la habitacion $title al lead {lead}.",
                    listOf(ActivityChange("room", "Habitacion", null, title), ActivityChange("stay", "Estadia", null, "${stay.start} al ${stay.end}")),
                ),
            )
        }
        return CloudbedsReservation(tr("{0} asignada a {1}.", title, lead.name), warning = false)
    }

    /**
     * Crea en Cloudbeds la reserva de las habitaciones elegidas del lead. [values]:
     * adults_<itemId>, children_<itemId>, country, zip, payment (etiqueta de [CrmCloudbedsStore.paymentLabels]).
     * [confirmedGenericEmail]: el usuario confirmo enviar el correo generico del lead como correo del huesped; sin ello un lead con correo generico no reserva.
     * Lanza [CloudbedsNotice]; mover el lead a ganado lo hace quien llama.
     */
    fun reserveForLead(host: CrmHost, tenant: Connection, lead: CrmLead, values: Map<String, String>, actor: CrmActor, confirmedGenericEmail: Boolean = false): CloudbedsReservation {
        val rooms = host.chosenRooms(tenant, lead.id)
        val start = rooms.firstOrNull()?.startsOn
        val end = rooms.firstOrNull()?.endsOn
        if (rooms.isEmpty() || start == null || end == null) throw CloudbedsNotice(tr("Asigna al menos una habitacion."), warning = true)
        if (rooms.any { it.startsOn != start || it.endsOn != end }) throw CloudbedsNotice(tr("Las habitaciones tienen fechas distintas; deja solo las de una estadia."), warning = true)
        val requests = rooms.map { room ->
            val adults = values["adults_${room.id}"]?.trim()?.toIntOrNull()?.takeIf { it in 1..50 } ?: throw CloudbedsNotice(tr("Cada habitacion necesita al menos un adulto ({0}).", room.title))
            val children = values["children_${room.id}"]?.trim()?.ifEmpty { "0" }?.toIntOrNull()?.takeIf { it in 0..50 } ?: 0
            val max = room.data["max"]?.toIntOrNull() ?: 0
            if (max > 0 && adults + children > max) throw CloudbedsNotice(tr("{0} admite hasta {1} personas.", room.title, max))
            CbRoomRequest(room.externalId, room.data["roomTypeId"].orEmpty().ifEmpty { throw CloudbedsNotice(tr("Vuelve a asignar {0}.", room.title)) }, adults, children)
        }
        // Cloudbeds rejects a reservation without the guest's country; the automations rely on the default of Integraciones.
        val country = values["country"].orEmpty().trim().uppercase().ifEmpty { CloudbedsSettingsStore.load(host, tenant).defaultCountry }
        if (country.isEmpty()) throw CloudbedsNotice(tr("Falta el pais del huesped: escribelo o pon un pais por defecto en Integraciones > Cloudbeds."), warning = true)
        if (!country.matches(CrmCloudbedsStore.CountryCode)) throw CloudbedsNotice(tr("El pais es un codigo de 2 letras, por ejemplo NI o US."))
        val (first, last) = host.splitName(lead.name)
        val email = CloudbedsGuestEmail.decide(host, lead.email, confirmedGenericEmail)
        if (email.needsConfirmation) throw CloudbedsNotice(CloudbedsGuestEmail.warning(lead.email.trim()), warning = true)
        val guest = CbGuest(first, last, email.send, host.normalizePhone(lead.phone), country, values["zip"].orEmpty().trim().take(20))
        val result = try {
            val payment = CrmCloudbedsStore.paymentLabels.entries.firstOrNull { it.value == values["payment"] }?.key
            CrmCloudbeds.reserve(host, tenant, lead.id, start, end, guest, requests, payment, lead.estimatedValue)
        } catch (failure: CrmCloudbedsException) {
            throw CloudbedsNotice(tr("La reserva no se creo: {0}", failure.message))
        } catch (failure: CrmValidationException) {
            throw CloudbedsNotice(failure.message.orEmpty())
        }
        saveReserved(host, tenant, lead, result, start, end, rooms, requests, actor, email.send)
        return if (result.unassigned > 0) {
            CloudbedsReservation(tr("Reserva {0} creada, pero Cloudbeds dejo {1} habitacion(es) sin asignar (puede que se ocupara o que la propiedad no permita elegir habitacion). Revisala en Cloudbeds.", result.reservationId, result.unassigned), warning = true)
        } else {
            CloudbedsReservation(tr("Reserva {0} creada en Cloudbeds.", result.reservationId), warning = false)
        }
    }

    /** The reservation Cloudbeds created, its rooms and its rows, saved together (the call to Cloudbeds already happened). */
    fun saveReserved(
        host: CrmHost, tenant: Connection, lead: CrmLead, result: CrmReservationResult, start: LocalDate, end: LocalDate,
        rooms: List<CrmItem>, requests: List<CbRoomRequest>, actor: CrmActor, sentEmail: String = host.externalEmail(lead.email),
    ) {
        val roomNames = rooms.joinToString { it.title }
        CrmAudit.atomically(tenant) {
            host.saveReservation(tenant, lead.id, result, start, end, roomNames, sentEmail)
            rooms.zip(requests).forEach { (room, request) ->
                host.setItemStatus(tenant, room, "booked")
                host.setItemData(tenant, room, room.data + mapOf("adults" to request.adults.toString(), "children" to request.children.toString(), "reservation" to result.reservationId))
            }
            host.addActivity(tenant, lead.id, "item", "Reserva ${result.reservationId} creada en Cloudbeds: $roomNames, del $start al $end${result.total?.let { " - total ${it.toPlainString()}" }.orEmpty()}.", actor, CrmLeadAudit.None)
            CrmAudit.record(
                tenant, actor.activity, "reservation", result.reservationId, "Reserva ${result.reservationId}", ActivityActions.Created,
                "Creo la reserva ${result.reservationId} en Cloudbeds para el lead ${lead.name}.",
                listOfNotNull(
                    ActivityChange("lead", "Lead", null, lead.name), ActivityChange("rooms", "Habitaciones", null, roomNames), ActivityChange("stay", "Estadia", null, "$start al $end"),
                    result.total?.let { ActivityChange("total", "Total", null, it.toPlainString()) },
                ),
            )
        }
    }

    /** Crea la reserva de las habitaciones elegidas y gana el lead (decision del CRM, no de Cloudbeds); [reserveForLead] sola no lo mueve de etapa. */
    fun reserve(
        host: CrmHost, tenant: Connection, stages: List<CrmStage>, lead: CrmLead, values: Map<String, String>, actor: CrmActor, confirmedGenericEmail: Boolean = false,
    ): CloudbedsReservation {
        val reservation = reserveForLead(host, tenant, lead, values, actor, confirmedGenericEmail)
        host.winLead(tenant, lead, stages, actor)
        return reservation
    }
}
