package com.ideasdeveloper.bms.server.texts

import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.i18n.TextOriginal
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiField
import java.sql.Connection
import java.util.UUID

/**
 * What the form of a record draws and reads back for its free texts (TRADUCCION_FASES_FINALES.md F-E), the same for every module: the field shows what the
 * reader sees (the saved Spanish, the original of the client or its translation), below it go the read-only fields that say the rest (the saved Spanish,
 * the original), the save button carries the parameters of what the form was drawn with ([View.params]) and saving goes through [resolve] so that a text shown
 * and not touched leaves the Spanish and its original as they are. The name of a field is the one of the form and of the spec (`detail`, `body`...).
 */
object RecordTextForm {
    /** What a reader sees of one record: its [entries] of `text_original`, its saved texts ([record]) and [shown] what the reader sees of each one, by field. */
    class View(val entries: Map<String, TextOriginal>, val record: RecordState, val shown: Map<String, ShownField>) {
        /** The parameters of the save request that say what the form was drawn with (`orig0`, `tran0`); none for a reader who sees the saved text. */
        val params: Map<String, String> get() = RecordTextShown.params(shown)

        /** Help of [field] according to what it shows (the notice of the translation, then [base]). */
        fun help(field: String, base: String = ""): String = RecordTextHelp.helpFor(entries[field], shown[field], base)

        /** What the reader sees of [field] in a read-only screen: the shown text, or [saved] when nothing else is shown. */
        fun text(field: String, saved: String = record.texts[field].orEmpty()): String = shown[field]?.text?.takeIf { it.isNotBlank() } ?: saved

        /** The notice of a text of a read-only screen whose translation is on its way; empty for the rest (the edit form says where the text comes from). */
        fun pending(field: String): String = shown[field]?.takeIf { it.kind == ShownKind.Pending }?.let { RecordTextHelp.helpFor(entries[field], it) }.orEmpty()

        /** The read-only fields under [field]: the saved Spanish when it shows the original or its translation, and the original when there is one to show. */
        fun below(field: String, savedLabel: String, originalLabel: String, section: String = ""): List<UiField> {
            val kind = shown[field]?.kind ?: ShownKind.Stored
            val original = RecordTextHelp.originalField(RecordTextHelp.originalKey(field), originalLabel, entries[field], section)
            // Pending shows the saved text as it is: the original (if there is one) is below, like for a stored one.
            return if (kind == ShownKind.Stored || kind == ShownKind.Pending) listOfNotNull(original)
            else listOfNotNull(RecordTextHelp.savedField(RecordTextHelp.savedKey(field), savedLabel, section), original.takeIf { kind == ShownKind.Translated })
        }

        /**
         * [fields] of the form with the notice of the translation in the help of each free text of the record and, right below it, the read-only fields that say the rest
         * (labelled from the field's own label). The fields that are not free texts of the record come back as they are.
         */
        fun decorate(fields: List<UiField>): List<UiField> = fields.flatMap { field ->
            if (field.key !in record.texts) listOf(field)
            else listOf(field.copy(help = help(field.key, field.help))) + below(field.key, tr("{0} (guardado en espanol)", field.label), tr("{0} (original)", field.label), field.section)
        }

        /** The values of the fields of [fields] that differ from the saved text: what the reader sees, the saved Spanish and the original (only the ones that are shown). */
        fun values(fields: Collection<String> = record.texts.keys): Map<String, String> {
            val out = linkedMapOf<String, String>()
            fields.forEach { field ->
                val view = shown[field]
                if (view != null && (view.kind == ShownKind.Original || view.kind == ShownKind.Translated)) {
                    out[field] = view.text
                    out[RecordTextHelp.savedKey(field)] = record.texts[field].orEmpty()
                }
                if (view == null || view.kind != ShownKind.Original) RecordTextHelp.originalValue(entries[field])?.let { out[RecordTextHelp.originalKey(field)] = it }
            }
            return out
        }
    }

    /**
     * What the form of record [id] draws: [texts] are its saved texts by field. With [opening] (the form of the record, or `get_*` of the assistant) what was
     * never evaluated is queued ahead of the rest and shown as pending; without it (a save) nothing is queued.
     */
    fun view(records: RecordTexts, companyCode: String, tenant: Connection, spec: RecordTextSpec, id: UUID, texts: Map<String, String>, opening: Boolean): View {
        val entries = RecordTexts.originals(tenant, spec, id)
        val record = RecordState(id, texts, entries)
        val pending = opening && id in records.opened(tenant, spec, listOf(record))
        return View(entries, record, records.shown(companyCode, tenant, spec, record, pending))
    }

    /**
     * The values to save of a form that comes back ([params] say what it was drawn with, [values] are what it sends by field): a text shown and not touched is the
     * saved Spanish; one the person did change is their own new text and its entry of `text_original` must go ([RecordTextShown.Resolved.reset], see [reset]).
     * It only reads (what is saved and what is cached, [RecordTexts.cachedOnly]): nothing is queued, asked to the provider or written, so a save that is refused
     * afterwards (permission, visibility) never spent quota nor touched the cache. The route checks the permission and the visibility first all the same.
     */
    fun resolve(
        records: RecordTexts, companyCode: String, tenant: Connection, spec: RecordTextSpec, id: UUID, texts: Map<String, String>, params: Map<String, String>, values: Map<String, String>,
    ): RecordTextShown.Resolved {
        if (params[RecordTextShown.ShownOriginalsKey].isNullOrEmpty() && params[RecordTextShown.ShownTranslatedKey].isNullOrEmpty()) return RecordTextShown.Resolved(values, emptySet())
        val record = RecordState(id, texts, RecordTexts.originals(tenant, spec, id))
        return RecordTextShown.resolve(record, params, values) { RecordTexts.cachedOnly { records.shown(companyCode, tenant, spec, record, pending = false) } }
    }

    /**
     * The text to write when an import brings [incoming] for [field] of record [id] that is saved as [saved]: the saved Spanish when [incoming] is the original
     * of the client that was translated (reimporting does not undo the translation), else [incoming]. The `text_original` is only read when it can change the
     * answer: an empty [incoming] or the same text that is saved costs no query (most rows of an import that comes again).
     */
    fun imported(tenant: Connection, spec: RecordTextSpec, id: UUID, field: String, saved: String, incoming: String): String = when {
        incoming.isBlank() || RecordTextShown.normalize(incoming) == RecordTextShown.normalize(saved) -> incoming
        RecordTexts.sameAsOriginal(RecordTexts.originals(tenant, spec, id)[field], incoming) -> saved
        else -> incoming
    }

    /** What the activity log says of a free text: only how long it is ("12 caracteres"), never the text; null for an empty one. */
    fun lengthOf(text: String?): String? = text?.takeIf { it.isNotBlank() }?.let { "${it.length} caracteres" }

    /**
     * [changes] (of an `ActivityChanges.diff`/`created`/`deleted` of the maps [before] and [after]) with the free texts of [fields] reduced to their length: the
     * length is taken from the full values so that a change of text that keeps its length is still reported as a change.
     */
    fun lengthsOnly(changes: List<ActivityChange>, before: Map<String, Any?>, after: Map<String, Any?>, fields: Collection<String>): List<ActivityChange> =
        changes.map { change ->
            if (change.field in fields && !change.secret) change.copy(old = lengthOf(before[change.field]?.toString()), new = lengthOf(after[change.field]?.toString())) else change
        }

    /**
     * Removes the entries of [fields] of `text_original` of record [id] and the translations of those fields to the readers (`text_record_cache`): the person
     * wrote those texts again, and nothing of the old ones may stay behind (the trigger of deleting the record only runs while it has an entry).
     */
    fun reset(tenant: Connection, spec: RecordTextSpec, id: UUID, fields: Set<String>) {
        if (fields.isEmpty()) return
        tenant.prepareStatement("UPDATE ${spec.table} SET text_original = text_original - CAST(? AS text[]) WHERE id = ?").use { update ->
            update.setArray(1, tenant.createArrayOf("text", fields.toTypedArray()))
            update.setObject(2, id)
            update.executeUpdate()
        }
        RecordTextCache.forget(tenant, spec, id, fields)
    }
}
