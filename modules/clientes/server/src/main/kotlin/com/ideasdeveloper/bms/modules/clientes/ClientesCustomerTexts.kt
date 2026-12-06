package com.ideasdeveloper.bms.modules.clientes

import com.ideasdeveloper.bms.server.i18n.I18n
import com.ideasdeveloper.bms.server.i18n.TextOriginals
import com.ideasdeveloper.bms.server.texts.RecordTextHelp
import com.ideasdeveloper.bms.server.texts.RecordTextShown
import com.ideasdeveloper.bms.server.texts.RecordTexts
import com.ideasdeveloper.bms.server.texts.ShownField
import com.ideasdeveloper.bms.server.texts.ShownKind
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.sql.Connection
import java.util.UUID

/**
 * What a textarea custom field of a customer shows to a reader in the REST form, besides the saved Spanish that `dynamicFields` always carries:
 * [text] is what the reader sees (the original of the client in their language, or the saved Spanish translated to it from the cache), [kind] says which
 * (`original` or `translated`) and [help] is the explanation for the field. The saved Spanish stays in `dynamicFields` as the read-only text.
 */
@Serializable
data class CustomerTextShown(val text: String, val kind: String, val help: String = "")

/**
 * The textarea custom fields in the REST form of the customer (TRADUCCION_FASES_FINALES.md F-D), the same rule as the lead form of the CRM: the page shows
 * each reader their language ([annotate]) and saving accepts what the form was drawn with (`textParams`, the `orig0`/`tran0` of the Core) so that a text shown
 * and not touched leaves the Spanish and its original as they are ([resolve]). A request without `textParams` (an app that does not know them) saves as always.
 */
internal object ClientesCustomerTexts {
    private const val OriginalKind = "original"
    private const val TranslatedKind = "translated"

    /**
     * [page] with, for each customer whose textarea fields are not shown to this reader as they are saved, [CustomerResponse.textShown] and
     * [CustomerResponse.textParams]. Three queries whatever the number of textarea fields (the fields, the originals and the cache); never the provider, never a write.
     */
    fun annotate(records: RecordTexts, tenant: Connection, page: CustomersResponse, reader: String = I18n.language()): CustomersResponse {
        val keys = ClientesTextSpecs.textareaKeys(tenant)
        if (keys.isEmpty() || page.customers.isEmpty()) return page
        val ids = page.customers.mapNotNull { runCatching { UUID.fromString(it.id) }.getOrNull() }
        val entries = RecordTexts.originals(tenant, ClientesTextSpecs.Customer, ids)
        // Every textarea field of the page in one read of the cache, with the originals just read (B2: never a query per field).
        val texts = keys.associate { key ->
            ClientesTextSpecs.storageField(key) to page.customers.mapNotNull { customer ->
                val id = runCatching { UUID.fromString(customer.id) }.getOrNull() ?: return@mapNotNull null
                ClientesTextSpecs.text(customer.dynamicFields[key]).takeIf { it.isNotBlank() }?.let { id to it }
            }.toMap()
        }
        val shownByField = records.listShown(tenant, ClientesTextSpecs.Customer, texts, entries, reader)
        val shownByKey = keys.associateWith { key -> shownByField[ClientesTextSpecs.storageField(key)].orEmpty() }
        return CustomersResponse(page.customers.map { customer ->
            val id = runCatching { UUID.fromString(customer.id) }.getOrNull() ?: return@map customer
            val fields = linkedMapOf<String, ShownField>()
            val shown = linkedMapOf<String, CustomerTextShown>()
            keys.forEach { key ->
                val text = shownByKey.getValue(key)[id] ?: return@forEach
                val saved = ClientesTextSpecs.text(customer.dynamicFields[key])
                val entry = entries[id]?.get(ClientesTextSpecs.storageField(key))
                val kind = if (TextOriginals.forReader(entry, saved, reader).original) ShownKind.Original else ShownKind.Translated
                val field = ShownField(text, kind)
                fields[ClientesTextSpecs.storageField(key)] = field
                shown[key] = CustomerTextShown(text, if (kind == ShownKind.Original) OriginalKind else TranslatedKind, RecordTextHelp.helpFor(entry, field))
            }
            if (shown.isEmpty()) customer else customer.copy(textShown = shown, textParams = RecordTextShown.params(fields))
        }, page.nextCursor)
    }

    /** What saving an edit leaves: the [request] to write (a text shown and not touched is the saved Spanish) and the fields of `text_original` that go ([reset], `cf.<key>`). */
    class Saved(val request: CreateCustomerRequest, val reset: Set<String>)

    /**
     * The edit of customer [id] ([before] is what is saved): a textarea field that came back as the form drew it ([CreateCustomerRequest.textParams]) and was
     * not changed stays as it was saved; one the person did change is their own new text (its entry of `text_original` is reset). Without `textParams`, nothing changes.
     */
    fun resolve(records: RecordTexts, companyCode: String, tenant: Connection, id: UUID, before: CustomerResponse, request: CreateCustomerRequest): Saved {
        if (request.textParams.isEmpty()) return Saved(request, emptySet())
        val keys = ClientesTextSpecs.textareaKeys(tenant).filter { request.dynamicFields[it] is JsonPrimitive }
        if (keys.isEmpty()) return Saved(request, emptySet())
        val state = ClientesTextSpecs.stateOf(tenant, id, before.dynamicFields, keys)
        val sent = keys.associate { ClientesTextSpecs.storageField(it) to ClientesTextSpecs.text(request.dynamicFields[it]) }
        val resolved = RecordTextShown.resolve(state, request.textParams, sent) {
            // Only what is saved and cached: a save never queues, asks the provider nor writes the cache before it is accepted.
            RecordTexts.cachedOnly { records.shown(companyCode, tenant, ClientesTextSpecs.Customer, state, pending = false) }
        }
        val fields = JsonObject(request.dynamicFields + keys.associateWith { key -> JsonPrimitive(resolved.values.getValue(ClientesTextSpecs.storageField(key))) })
        return Saved(request.copy(dynamicFields = fields), resolved.reset)
    }
}
