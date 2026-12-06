package com.ideasdeveloper.bms.extensions.inmobiliaria

import com.ideasdeveloper.bms.server.texts.RecordTextForm
import com.ideasdeveloper.bms.server.texts.RecordTextShown
import com.ideasdeveloper.bms.server.texts.RecordTextSpec
import com.ideasdeveloper.bms.server.texts.RecordTexts
import java.sql.Connection
import java.util.UUID

/**
 * What the screens of Inmobiliaria show of its free texts (TRADUCCION_FASES_FINALES.md F-E): the description and notes of a property, the comments of a deal, the notes of
 * its parties and the note of each price change as the reader sees them (the original of the client or its translation, from the cache), and the way the forms that come
 * back keep the Spanish a text was saved in. The service of texts is given to the extension when it registers its routes; without it (a test of a screen) the saved text is shown.
 */
object InmobiliariaTexts {
    @Volatile
    var records: RecordTexts? = null

    /** The common mechanism and the code of the company a screen reads for. */
    class Reader(val records: RecordTexts, val companyCode: String)

    fun reader(companyCode: String): Reader? = records?.let { Reader(it, companyCode) }

    private fun texts(vararg fields: Pair<String, String>): Map<String, String> = fields.toMap().filterValues { it.isNotBlank() }

    fun propertyTexts(property: Property): Map<String, String> = texts("description" to property.description, "notes" to property.notes)

    fun dealTexts(deal: Deal): Map<String, String> = texts("comments" to deal.comments)

    fun property(reader: Reader, tenant: Connection, property: Property): RecordTextForm.View =
        RecordTextForm.view(reader.records, reader.companyCode, tenant, InmobiliariaTextSpecs.Property, property.id, propertyTexts(property), opening = true)

    fun deal(reader: Reader, tenant: Connection, deal: Deal): RecordTextForm.View =
        RecordTextForm.view(reader.records, reader.companyCode, tenant, InmobiliariaTextSpecs.Deal, deal.id, dealTexts(deal), opening = true)

    /** What a list shows of [field]: the text as the reader sees it by id; the ones without a translation show what is saved. Reads the cache only. */
    fun listed(reader: Reader?, tenant: Connection, spec: RecordTextSpec, field: String, saved: Map<UUID, String>): Map<UUID, String> {
        val withText = saved.filterValues { it.isNotBlank() }
        if (reader == null || withText.isEmpty()) return saved
        return saved + reader.records.listShown(tenant, spec, field, withText)
    }

    fun resolve(reader: Reader, tenant: Connection, spec: RecordTextSpec, id: UUID, saved: Map<String, String>, params: Map<String, String>, values: Map<String, String>): RecordTextShown.Resolved =
        RecordTextForm.resolve(reader.records, reader.companyCode, tenant, spec, id, saved, params, values)
}
