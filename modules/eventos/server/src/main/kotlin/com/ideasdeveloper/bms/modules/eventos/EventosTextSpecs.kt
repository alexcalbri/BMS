package com.ideasdeveloper.bms.modules.eventos

import com.ideasdeveloper.bms.modules.eventos.api.EventosModule
import com.ideasdeveloper.bms.server.texts.RecordTextSpec
import com.ideasdeveloper.bms.server.texts.RecordValues

/**
 * The free text of Eventos in the common mechanism of the Core (TRADUCCION_FASES_FINALES.md F-E): the description, the notes and the reason of cancellation of an
 * event, and the note of a registration. The titles, series, spaces, hosts, the note of a payment and the activity are never translated. The job `text-intake`
 * runs [all]. What is hidden from the translator before a text goes out is the data of the customer (the one that hires the event or the one registered), the
 * title and the names of the people involved (one query for the whole batch).
 */
object EventosTextSpecs {
    // The people registered in the event: the notes of the event may name them. More than RecordValues.MaxItems: the event is never sent (RecordValues.complete).
    private const val Registrants = "ARRAY(SELECT rc.display_name FROM eventos_registrations rr JOIN customers rc ON rc.id = rr.customer_id WHERE rr.event_id = e.id LIMIT ${RecordValues.Cut})"

    val Event: RecordTextSpec = RecordTextSpec(
        moduleId = EventosModule.id, entity = "event", table = "eventos_events", columns = listOf("description", "notes", "cancel_reason"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT e.id, c.display_name, e.host_name, e.created_by, responsible.display_name, $Registrants, c.primary_email, c.primary_phone, c.customer_code, e.title, e.series, e.space " +
                    "FROM eventos_events e LEFT JOIN customers c ON c.id = e.client_customer_id LEFT JOIN application_users responsible ON responsible.id = e.responsible_user_id WHERE e.id = ANY(?)",
                ids, nameColumns = 5,
            )
        },
    )

    val Registration: RecordTextSpec = RecordTextSpec(
        moduleId = EventosModule.id, entity = "registration", table = "eventos_registrations", columns = listOf("note"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT r.id, c.display_name, r.attended_by, r.created_by, e.host_name, responsible.display_name, client.display_name, " +
                    "c.primary_email, c.primary_phone, c.customer_code, e.title " +
                    "FROM eventos_registrations r JOIN customers c ON c.id = r.customer_id JOIN eventos_events e ON e.id = r.event_id " +
                    "LEFT JOIN application_users responsible ON responsible.id = e.responsible_user_id LEFT JOIN customers client ON client.id = e.client_customer_id WHERE r.id = ANY(?)",
                ids, nameColumns = 6,
            )
        },
    )

    /** What the job `text-intake` of Eventos evaluates. */
    val all: List<RecordTextSpec> = listOf(Event, Registration)
}
