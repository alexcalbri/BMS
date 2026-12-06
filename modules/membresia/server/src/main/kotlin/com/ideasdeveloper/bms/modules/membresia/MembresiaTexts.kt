package com.ideasdeveloper.bms.modules.membresia

import com.ideasdeveloper.bms.modules.membresia.api.Plan
import com.ideasdeveloper.bms.server.texts.RecordTextForm
import com.ideasdeveloper.bms.server.texts.RecordTextShown
import com.ideasdeveloper.bms.server.texts.RecordTextSpec
import com.ideasdeveloper.bms.server.texts.RecordTexts
import java.sql.Connection
import java.util.UUID

/**
 * What the screens of Membresia show of its free texts (TRADUCCION_FASES_FINALES.md F-E): the description of a plan, the notes of a membership and the note of a visit as the
 * reader sees them (the original of the client or its translation, from the cache) and the way the forms that come back keep the Spanish a text was saved in. The reason of
 * cancellation is written once, from a form without a saved text, and no screen shows it.
 */
object MembresiaTexts {
    /** The common mechanism of the Core and the code of the company the screens read for. */
    class Reader(val records: RecordTexts, val companyCode: String)

    private fun only(field: String, value: String): Map<String, String> = mapOf(field to value).filterValues { it.isNotBlank() }

    fun plan(reader: Reader, tenant: Connection, plan: Plan): RecordTextForm.View =
        RecordTextForm.view(reader.records, reader.companyCode, tenant, MembresiaTextSpecs.Plan, plan.id, only("description", plan.description), opening = true)

    fun membership(reader: Reader, tenant: Connection, membership: Membership): RecordTextForm.View =
        RecordTextForm.view(reader.records, reader.companyCode, tenant, MembresiaTextSpecs.Membership, membership.id, only("notes", membership.notes), opening = true)

    /** [visits] with the note as the reader sees it; a list reads the cache only and never calls the provider. */
    fun visits(reader: Reader, tenant: Connection, visits: List<Visit>): List<Visit> {
        val notes = visits.filter { it.note.isNotBlank() && !it.override }.associate { it.id to it.note }
        if (notes.isEmpty()) return visits
        val shown: Map<UUID, String> = reader.records.listShown(tenant, MembresiaTextSpecs.Visit, "note", notes)
        return visits.map { visit -> shown[visit.id]?.let { visit.copy(note = it) } ?: visit }
    }

    fun resolve(reader: Reader, tenant: Connection, spec: RecordTextSpec, id: UUID, field: String, saved: String, params: Map<String, String>, values: Map<String, String>): RecordTextShown.Resolved =
        RecordTextForm.resolve(reader.records, reader.companyCode, tenant, spec, id, only(field, saved), params, values)
}
