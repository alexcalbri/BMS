package com.ideasdeveloper.bms.modules.propietarios

import com.ideasdeveloper.bms.server.texts.RecordTextForm
import com.ideasdeveloper.bms.server.texts.RecordTextShown
import com.ideasdeveloper.bms.server.texts.RecordTextSpec
import com.ideasdeveloper.bms.server.texts.RecordTexts
import java.sql.Connection
import java.util.UUID

/**
 * What the screens of Propietarios show of its free texts (TRADUCCION_FASES_FINALES.md F-E): the notes of a development, of a lot and of an ownership as the reader sees
 * them (the original of the client or its translation, from the cache) and the way the forms that come back keep the Spanish a text was saved in.
 */
object PropietariosTexts {
    /** The common mechanism of the Core and the code of the company the screens read for. */
    class Reader(val records: RecordTexts, val companyCode: String)

    private fun notes(value: String): Map<String, String> = mapOf("notes" to value).filterValues { it.isNotBlank() }

    fun development(reader: Reader, tenant: Connection, development: Development): RecordTextForm.View =
        RecordTextForm.view(reader.records, reader.companyCode, tenant, PropietariosTextSpecs.Development, development.id, notes(development.notes), opening = true)

    fun lot(reader: Reader, tenant: Connection, lot: Lot): RecordTextForm.View =
        RecordTextForm.view(reader.records, reader.companyCode, tenant, PropietariosTextSpecs.Lot, lot.id, notes(lot.notes), opening = true)

    fun ownership(reader: Reader, tenant: Connection, ownership: Ownership): RecordTextForm.View =
        RecordTextForm.view(reader.records, reader.companyCode, tenant, PropietariosTextSpecs.Ownership, ownership.id, notes(ownership.notes), opening = true)

    /** The `notes` the form that comes back has to save: the Spanish when the reader did not touch what was shown, the new text (and no original) when he did. */
    fun resolve(
        reader: Reader, tenant: Connection, spec: RecordTextSpec, id: UUID, saved: String, params: Map<String, String>, values: Map<String, String>,
    ): RecordTextShown.Resolved =
        RecordTextForm.resolve(reader.records, reader.companyCode, tenant, spec, id, notes(saved), params, values)
}
