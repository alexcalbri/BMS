package com.ideasdeveloper.bms.modules.membresia

import com.ideasdeveloper.bms.modules.membresia.api.MembresiaModule
import com.ideasdeveloper.bms.server.texts.RecordTextSpec
import com.ideasdeveloper.bms.server.texts.RecordValues

/**
 * The free text of Membresia in the common mechanism of the Core (TRADUCCION_FASES_FINALES.md F-E): the description of a plan, the notes and the reason of cancellation of
 * a membership and the note of a visit. The names of the plans, the host, the guest, the unit and the sources are never translated. The job `text-intake` runs [all].
 * What is hidden from the translator before a text goes out are the data of the member, of the host and of the guest (one query for the whole batch).
 */
object MembresiaTextSpecs {
    val Plan: RecordTextSpec = RecordTextSpec(
        moduleId = MembresiaModule.Id, entity = "plan", table = "membresia_plans", columns = listOf("description"),
        values = { tenant, ids -> RecordValues.read(tenant, "SELECT p.id, p.name FROM membresia_plans p WHERE p.id = ANY(?)", ids, nameColumns = 0) },
    )

    val Membership: RecordTextSpec = RecordTextSpec(
        moduleId = MembresiaModule.Id, entity = "membership", table = "membresia_memberships", columns = listOf("notes", "cancel_reason"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT m.id, c.display_name, m.host_name, m.created_by, ARRAY(SELECT v.guest_name FROM membresia_visits v WHERE v.membership_id = m.id AND v.guest_name <> '' LIMIT ${RecordValues.Cut}), " +
                    "c.primary_email, c.primary_phone, c.customer_code, m.plan_name, m.unit, m.source " +
                    "FROM membresia_memberships m JOIN customers c ON c.id = m.customer_id WHERE m.id = ANY(?)",
                ids, nameColumns = 4,
            )
        },
    )

    val Visit: RecordTextSpec = RecordTextSpec(
        moduleId = MembresiaModule.Id, entity = "visit", table = "membresia_visits", columns = listOf("note"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT v.id, c.display_name, v.guest_name, v.recorded_by, m.host_name, c.primary_email, c.primary_phone, c.customer_code, m.plan_name, m.unit " +
                    "FROM membresia_visits v JOIN customers c ON c.id = v.customer_id JOIN membresia_memberships m ON m.id = v.membership_id WHERE v.id = ANY(?)",
                ids, nameColumns = 4,
            )
        },
    )

    /** What the job `text-intake` of Membresia evaluates. */
    val all: List<RecordTextSpec> = listOf(Plan, Membership, Visit)
}
