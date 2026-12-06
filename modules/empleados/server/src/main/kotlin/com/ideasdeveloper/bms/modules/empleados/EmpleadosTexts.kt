package com.ideasdeveloper.bms.modules.empleados

import com.ideasdeveloper.bms.server.texts.RecordTextForm
import com.ideasdeveloper.bms.server.texts.RecordTexts
import java.sql.Connection
import java.util.UUID

/**
 * What the screens of Empleados show of its free texts (TRADUCCION_FASES_FINALES.md F-E): what the reader sees of the notes and availability of an employee, the note of a
 * shift and the reason and answer of an absence (the original of the client or its translation, from the cache), and the way the forms that come back keep the Spanish a
 * text was saved in. Only the texts the reader may see are read: the ones the level of the user leaves out are null in the model and never get here.
 */
object EmpleadosTexts {
    /** The common mechanism of the Core and the code of the company the screens read for. */
    class Reader(val records: RecordTexts, val companyCode: String)

    /** What lists show: the reason and the answer of each absence and the note of each shift as the reader sees them (by id); the others show what is saved. */
    class Listed(private val reasons: Map<UUID, String> = emptyMap(), private val answers: Map<UUID, String> = emptyMap(), private val notes: Map<UUID, String> = emptyMap()) {
        fun reason(absence: Absence): String = reasons[absence.id] ?: absence.reason

        fun answer(absence: Absence): String = answers[absence.id] ?: absence.decisionNote

        fun note(shift: Shift): String = notes[shift.id] ?: shift.note
    }

    /** Two queries per kind of record at most (its originals and its cache, every field at once); none for a kind without text. */
    fun listed(reader: Reader, tenant: Connection, absences: List<Absence> = emptyList(), shifts: List<Shift> = emptyList()): Listed {
        val withReason = absences.filter { it.reason.isNotBlank() }.associate { it.id to it.reason }
        val withAnswer = absences.filter { it.decisionNote.isNotBlank() }.associate { it.id to it.decisionNote }
        val withNote = shifts.filter { it.note.isNotBlank() }.associate { it.id to it.note }
        val absence = if (withReason.isEmpty() && withAnswer.isEmpty()) emptyMap() else {
            reader.records.listShown(tenant, EmpleadosTextSpecs.Absence, mapOf("reason" to withReason, "decision_note" to withAnswer), null)
        }
        return Listed(
            absence["reason"].orEmpty(),
            absence["decision_note"].orEmpty(),
            if (withNote.isEmpty()) emptyMap() else reader.records.listShown(tenant, EmpleadosTextSpecs.Shift, "note", withNote),
        )
    }

    fun employeeTexts(employee: Employee): Map<String, String> =
        mapOf("notes" to employee.notes.orEmpty(), "availability" to employee.availability.orEmpty()).filterValues { it.isNotBlank() }

    fun employee(reader: Reader, tenant: Connection, employee: Employee): RecordTextForm.View =
        RecordTextForm.view(reader.records, reader.companyCode, tenant, EmpleadosTextSpecs.Employee, employee.id, employeeTexts(employee), opening = true)

    fun shift(reader: Reader, tenant: Connection, shift: Shift): RecordTextForm.View =
        RecordTextForm.view(reader.records, reader.companyCode, tenant, EmpleadosTextSpecs.Shift, shift.id, mapOf("note" to shift.note).filterValues { it.isNotBlank() }, opening = true)
}
