package com.ideasdeveloper.bms.server.texts

import com.ideasdeveloper.bms.server.i18n.TextOriginal
import com.ideasdeveloper.bms.server.i18n.TextTranslation
import java.text.Normalizer
import java.util.UUID

/** What a reader sees of the free text of a record (TRADUCTOR_SERVIDOR_DISENO.md §5 and §12). */
enum class ShownKind {
    /** The saved Spanish text (the reader is Spanish, or there is nothing to show instead). */
    Stored,

    /** The original of the client, in the language of the reader. */
    Original,

    /** The saved Spanish text translated to the language of the reader (from the cache of the record). */
    Translated,

    /** The saved text, while it is being translated: the record was never evaluated, or its translation to the reader is on its way. */
    Pending,
}

/** One text of a record as the reader sees it. [forReader] says, for [ShownKind.Pending], that it is the translation to the reader's language that is on its way. */
class ShownField(val text: String, val kind: ShownKind, val forReader: Boolean = false)

/** What [RecordTexts.shownBatch] says of a thread: [texts] as each reader sees them (by record id; the others show their saved text) and the [pending] records whose translation to the reader is on its way. */
internal class BatchShown(val texts: Map<UUID, String>, val pending: Set<UUID>)

/** The texts of a thread as the reader sees them (by record id; the others show their saved text) and what goes after each one ([caption]: where it was written, or that its translation is on its way). */
class ThreadShown(val texts: Map<UUID, String>, private val captions: Map<UUID, String>) {
    fun caption(id: UUID?): String = id?.let { captions[it] }.orEmpty()
}

/** A record as the module read it: [texts] the saved text by field name (`cf.<key>` for the keys of its JSON of own fields) and [entries] its `text_original`. */
class RecordState(val id: UUID, val texts: Map<String, String>, val entries: Map<String, TextOriginal>)

/**
 * What saving a form shows to a reader never loses anything ([resolve]): a text shown and not touched leaves the Spanish and the original as they
 * are; one the person did change is their own new text: it is saved as written, its entry of `text_original` is removed in the same transaction and
 * the job evaluates and translates it again, as any new text.
 */
object RecordTextShown {
    /** Request parameter with the fields a form was drawn with as the original of the client ("message,details"). */
    const val ShownOriginalsKey = "orig0"

    /** Request parameter with the fields drawn translated from the saved Spanish ("message:<hash of what was shown>"). */
    const val ShownTranslatedKey = "tran0"

    /** The parameters of the request of the form (the button and the automatic save) that say what it was drawn with; none for a Spanish reader. */
    fun params(shown: Map<String, ShownField>): Map<String, String> = buildMap {
        shown.filterValues { it.kind == ShownKind.Original }.keys.takeIf { it.isNotEmpty() }?.let { put(ShownOriginalsKey, it.joinToString(",")) }
        shown.filterValues { it.kind == ShownKind.Translated }.takeIf { it.isNotEmpty() }
            ?.let { put(ShownTranslatedKey, it.entries.joinToString(",") { (field, text) -> "$field:${hashOf(text.text)}" }) }
    }

    /** What saving the form leaves of each text: the [values] to save (a text shown and not touched is the saved Spanish) and the fields whose entry of `text_original` goes. */
    class Resolved(val values: Map<String, String>, val reset: Set<String>)

    /**
     * The rule without loss. [params] say which fields the form showed as the original ([ShownOriginalsKey]) or translated ([ShownTranslatedKey], with
     * the hash of what it showed). A value sent that, once normalized (trim, line breaks, NFC), is the original it was drawn with, or what was shown,
     * or the saved Spanish, is no edit: the saved Spanish stays. Any other is the person's new text: it is saved as written and its entry is reset.
     * [now] is what the form would show right now, asked only if a translated text comes back that is not the one it was drawn with.
     */
    fun resolve(record: RecordState, params: Map<String, String>, values: Map<String, String>, now: () -> Map<String, ShownField>): Resolved {
        val originals = params[ShownOriginalsKey].orEmpty().split(',').filter { it in record.texts }.toSet()
        val translated = params[ShownTranslatedKey].orEmpty().split(',').mapNotNull { part ->
            part.substringBefore(':').takeIf { it in record.texts }?.let { it to part.substringAfter(':', "") }
        }.toMap()
        if (originals.isEmpty() && translated.isEmpty()) return Resolved(values, emptySet())
        val shownNow by lazy(now)
        val out = values.toMutableMap()
        val reset = linkedSetOf<String>()
        (originals + translated.keys).forEach { field ->
            val sent = values[field] ?: return@forEach
            val text = normalize(sent)
            val saved = record.texts.getValue(field)
            val untouched = text == normalize(saved) || when (field) {
                in originals -> record.entries[field]?.o?.let { normalize(it) == text } == true
                else -> hashOf(sent) == translated[field] || shownNow[field]?.takeIf { it.kind == ShownKind.Translated }?.let { normalize(it.text) == text } == true
            }
            if (untouched) out[field] = saved else reset += field
        }
        return Resolved(out, reset)
    }

    /** Trim, line breaks as `\n` and NFC: what makes two texts "the same" when a form sends them back. */
    fun normalize(text: String): String = Normalizer.normalize(text.replace("\r\n", "\n").replace('\r', '\n'), Normalizer.Form.NFC).trim()

    // Short hash of a text as the form sends it back; it travels in the request instead of the text.
    private fun hashOf(text: String): String = TextTranslation.hash(normalize(text)).take(16)
}
