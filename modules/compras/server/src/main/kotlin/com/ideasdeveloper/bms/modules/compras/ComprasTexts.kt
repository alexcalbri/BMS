package com.ideasdeveloper.bms.modules.compras

import com.ideasdeveloper.bms.server.texts.RecordTextForm
import com.ideasdeveloper.bms.server.texts.RecordTextShown
import com.ideasdeveloper.bms.server.texts.RecordTexts
import java.sql.Connection
import java.util.UUID

/**
 * What the screens of Compras show of its free texts (TRADUCCION_FASES_FINALES.md F-E): what the reader sees of the description and the reason of the decision of a
 * request and of the notes of its quotes (the original of the client or its translation, from the cache), and the way the form that comes back keeps the Spanish a text
 * was saved in.
 */
object ComprasTexts {
    /** The common mechanism of the Core and the code of the company the screens read for. */
    class Reader(val records: RecordTexts, val companyCode: String)

    fun requestTexts(request: PurchaseRequest): Map<String, String> =
        mapOf("description" to request.description, "decision_reason" to request.decisionReason.orEmpty()).filterValues { it.isNotBlank() }

    /** What the reader sees of the texts of [request]; opening it queues what was never evaluated. */
    fun request(reader: Reader, tenant: Connection, request: PurchaseRequest): RecordTextForm.View =
        RecordTextForm.view(reader.records, reader.companyCode, tenant, ComprasTextSpecs.Request, request.id, requestTexts(request), opening = true)

    /** The notes of [quotes] as the reader sees them (by quote id; the others show what is saved). */
    fun quoteNotes(reader: Reader, tenant: Connection, quotes: List<Quote>): Map<UUID, String> {
        val notes = quotes.filter { it.notes.isNotBlank() }
        return reader.records.thread(
            reader.companyCode, tenant, ComprasTextSpecs.Quote, "notes", notes.associate { it.id to it.notes }, RecordTexts.originals(tenant, ComprasTextSpecs.Quote, notes.map { it.id }),
        ).texts
    }

    /** The values of the form of [request] that comes back, with the texts shown and not touched as they were saved; [reset] says which originals go. */
    fun resolve(reader: Reader, tenant: Connection, request: PurchaseRequest, params: Map<String, String>, values: Map<String, String>): RecordTextShown.Resolved =
        RecordTextForm.resolve(reader.records, reader.companyCode, tenant, ComprasTextSpecs.Request, request.id, requestTexts(request), params, values)
}
