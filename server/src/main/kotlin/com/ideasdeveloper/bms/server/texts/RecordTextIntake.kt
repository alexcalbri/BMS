package com.ideasdeveloper.bms.server.texts

import com.ideasdeveloper.bms.server.i18n.I18n
import com.ideasdeveloper.bms.server.i18n.IntakeResult
import com.ideasdeveloper.bms.server.i18n.IntakeState
import com.ideasdeveloper.bms.server.i18n.IntakeText
import com.ideasdeveloper.bms.server.i18n.TextIntake
import com.ideasdeveloper.bms.server.i18n.TextOriginal
import com.ideasdeveloper.bms.server.i18n.TextOriginals
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * The evaluation of the queue of one kind of record (TRADUCCION_DATOS_DISENO.md §5.2, generalized by TRADUCCION_FASES_FINALES.md F-B): the free
 * text of a record is saved in Spanish and the original stays in its `text_original`. It writes with `bms.text_intake = 'on'` (the trigger does not
 * queue it again), only if the text is still the one it read, and never touches `updated_at`, automations, notices or exports. Nothing here logs or
 * stores text of a client: only states, lengths and counters.
 *
 * Without a translator ready (none configured, paused, or its quota spent) nothing is claimed ([RecordTexts.runDue] asks first), so the queue rows
 * wait untouched for the day there is one. Records that existed before the module used this mechanism are not swept: they are queued when somebody
 * opens them ([RecordTexts.opened]).
 */
object RecordTextIntake {
    /** [translated] and [unchanged] count fields; [failed] the fields that could not be evaluated (failed, or left pending by an error). */
    data class Summary(val translated: Int, val unchanged: Int, val failed: Int, val capReached: Boolean) {
        operator fun plus(other: Summary) = Summary(translated + other.translated, unchanged + other.unchanged, failed + other.failed, capReached || other.capReached)
    }

    /** Tries of a record after provider errors or errors while saving: the last one leaves it `fallido` and out of the queue. */
    const val MaxAttempts = 8

    /** A text that fails by itself (rejected, invalid answer, too long) fails again: one retry at most, then `fallido` for good. */
    const val MaxTextRetries = 1

    // The same blank as the trigger of V029 (btrim of spaces, tabs, line breaks, form feeds and vertical tabs).
    private const val Blank = " \t\r\n\u000C\u000B"
    private val log = LoggerFactory.getLogger(RecordTextIntake::class.java)
    private val json = Json

    /** Whether [value] has text for the job (and for the trigger of V029). */
    fun hasText(value: String): Boolean = value.trim { it in Blank }.isNotEmpty()

    // A record as it was read: [texts] by field name (blank ones too), [raw] the columns as the table holds them (null included) and [jsonText] the JSONB.
    private class Record(
        val id: UUID, val texts: Map<String, String>, val raw: Map<String, String?>, val jsonText: String?, val originals: Map<String, TextOriginal>,
        val protect: Collection<String>, val names: Collection<String>, val complete: Boolean,
    )

    private class Plan(val claim: RecordClaim, val record: Record, val kept: Map<String, TextOriginal>, val items: List<IntakeText>)

    /**
     * Evaluates up to [limit] due records of [spec]; no request to the provider starts after [until]. The caller already knows that the module has something due
     * and that a translator is ready ([RecordTexts.runDue]). Of each record only the fields of its claim are evaluated (what a person changed; all of them when it was
     * opened): a field nobody touched is never sent, and a claim whose fields are none of the spec (a date or a list of a JSON of own fields) leaves the queue at
     * once, without reading anything. When what is masked cannot be read the claimed records count a try (a record that always fails leaves the queue after
     * [MaxAttempts]) and nothing is sent; a record whose people could not all be read ([RecordValues.complete]) is never sent: its texts are left `fallido`.
     */
    internal fun run(tenant: Connection, intake: TextIntake, spec: RecordTextSpec, now: Instant, limit: Int, until: Instant): Summary {
        val all = RecordTextQueue.claim(tenant, spec, limit)
        if (all.isEmpty()) return Summary(0, 0, 0, false)
        lateinit var managed: Set<String>
        lateinit var claims: List<RecordClaim>
        val records = try {
            managed = managedFields(tenant, spec)
            val (useful, foreign) = all.partition { claim -> claim.fields == null || claim.fields.any { it in managed } }
            RecordTextQueue.doneAll(tenant, spec, foreign)
            claims = useful
            if (claims.isEmpty()) return Summary(0, 0, 0, false)
            read(tenant, spec, claims.map { it.id }, managed).associateBy { it.id }
        } catch (failure: Exception) {
            // Only the class: the message of a driver may carry data of a record.
            log.warn("El trabajo text-intake de {} no pudo leer lo que se enmascara: {}", spec.moduleId, failure.javaClass.simpleName)
            all.forEach { claim -> runCatching { retryOrDrop(tenant, spec, claim, now, "no se pudo leer el registro") } }
            return Summary(0, 0, all.size, false)
        }
        val plans = ArrayList<Plan>()
        claims.forEach { claim ->
            val record = records[claim.id]
            if (record == null) {
                RecordTextQueue.done(tenant, spec, claim.id, claim.version)
                return@forEach
            }
            // The entry of a field that has no text any more is of no use.
            val kept = record.originals.filterKeys { field -> field !in managed || hasText(record.texts[field].orEmpty()) }
            val items = record.texts.filter { (field, text) ->
                (claim.fields == null || field in claim.fields) && hasText(text) && TextOriginals.needsEvaluation(record.originals[field], text)
            }.map { (field, text) -> IntakeText("${record.id}/$field", text, record.protect.filter { it != text }, record.names, group = record.id.toString()) }
            plans += Plan(claim, record, kept, items)
        }

        // One call: the intake sends one record per request and stops at the time limit, at the daily cap and at a provider error.
        val withheld = plans.filter { !it.record.complete }.map { it.record.id.toString() }.toSet()
        val answer = intake.process(tenant, plans.flatMap { it.items }, I18n.Source, until, withheld)
        val results = answer.results.associateBy { it.key }

        var translated = 0
        var unchanged = 0
        var failed = 0
        plans.forEach { plan ->
            try {
                val outcome = settle(tenant, spec, plan, results, answer.providerError, answer.failedGroup, answer.capReached, now)
                translated += outcome[0]
                unchanged += outcome[1]
                failed += outcome[2]
            } catch (failure: Exception) {
                // Only the class of the error is logged. It counts as a try: a record that always fails leaves the queue after MaxAttempts.
                log.warn("El trabajo text-intake de {} fallo con un registro: {}", spec.moduleId, failure.javaClass.simpleName)
                failed++
                runCatching { retryOrDrop(tenant, spec, plan.claim, now, "error al guardar") }
            }
        }
        if (translated + unchanged + failed > 0) log.info("text-intake {}: {} traducidos, {} sin cambio, {} sin resolver.", spec.moduleId, translated, unchanged, failed)
        return Summary(translated, unchanged, failed, answer.capReached)
    }

    // The fields the spec can hold: its columns and, per pass, the keys of its JSON of own fields.
    private fun managedFields(tenant: Connection, spec: RecordTextSpec): Set<String> =
        LinkedHashSet<String>().apply {
            addAll(spec.columns)
            if (spec.jsonColumn != null) spec.jsonKeys(tenant).forEach { add(RecordTextSpec.JsonPrefix + it) }
        }

    // Writes what was decided for one record and leaves its queue row as it must be. Returns [translated, unchanged, failed] fields.
    private fun settle(
        tenant: Connection, spec: RecordTextSpec, plan: Plan, results: Map<String, IntakeResult>, providerError: String?, failedGroup: String?,
        capReached: Boolean, now: Instant,
    ): IntArray {
        val record = plan.record
        // Only the record whose request failed pays a try: the records after it were never sent (and, without a failed request, nobody pays).
        val mine = providerError != null && failedGroup == record.id.toString()
        val entries = LinkedHashMap(plan.kept)
        val texts = LinkedHashMap(record.texts)
        val decided = ArrayList<IntakeResult>()
        // The last try after provider errors: what is still pending stays as written, `fallido`.
        val lastTry = mine && plan.claim.attempts + 1 >= MaxAttempts
        var pending = 0
        plan.items.forEach { item ->
            val field = item.key.substringAfter('/')
            val result = results[item.key] ?: if (lastTry) IntakeResult(item.key, IntakeState.Failed, item.text, null) else null
            if (result == null) {
                pending++
                return@forEach
            }
            decided += result
            val previous = record.originals[field]
            val next = TextOriginals.next(previous, item.text, result, now)
            // The same state again (no translator, Spanish) is not written again: only its `at` would change. A failure again IS written with its new
            // `at`: it says the try after the last change of the translator was made, so opening the record does not queue it again and again.
            entries[field] = if (previous != null && result.state != IntakeState.Failed && previous.copy(at = "") == next.copy(at = "")) previous else next
            if (result.state == IntakeState.Translated) texts[field] = result.text
        }
        val translatedFields = decided.filter { it.state == IntakeState.Translated }.map { it.key.substringAfter('/') }
        val changedTexts = texts.filter { (field, text) -> record.texts[field] != text }
        if (entries != record.originals || changedTexts.isNotEmpty()) {
            when (write(tenant, spec, record, changedTexts, entries, translatedFields)) {
                Write.Changed -> return IntArray(3) // a person changed it meanwhile: the trigger already queued it again
                Write.Gone -> {
                    RecordTextQueue.done(tenant, spec, record.id, plan.claim.version)
                    return IntArray(3)
                }
                Write.Done -> Unit
            }
        }
        queue(tenant, spec, plan.claim, decided, pending, providerError, mine, capReached, now)
        val failedFields = decided.count { it.state == IntakeState.Failed } + pending
        val unchangedFields = decided.size - translatedFields.size - decided.count { it.state == IntakeState.Failed }
        return intArrayOf(translatedFields.size, unchangedFields, failedFields)
    }

    private enum class Write { Done, Changed, Gone }

    // UPDATE ... WHERE every text still holds what was read: a change of a person during the call is never overwritten.
    private fun write(
        tenant: Connection, spec: RecordTextSpec, record: Record, changed: Map<String, String>, entries: Map<String, TextOriginal>, translatedFields: List<String>,
    ): Write = RecordTextQueue.transaction(tenant) {
        tenant.createStatement().use { it.execute("SET LOCAL bms.text_intake = 'on'") }
        val changedColumns = spec.columns.filter { it in changed }
        val changedKeys = changed.keys.filter { it.startsWith(RecordTextSpec.JsonPrefix) }
        val newJson = if (changedKeys.isNotEmpty() && spec.jsonColumn != null) {
            val current = (record.jsonText?.let { json.parseToJsonElement(it) } as? JsonObject) ?: JsonObject(emptyMap())
            JsonObject(current + changedKeys.associate { it.removePrefix(RecordTextSpec.JsonPrefix) to JsonPrimitive(changed.getValue(it)) }).toString()
        } else null
        val set = changedColumns.map { "$it = ?" } + listOfNotNull(newJson?.let { "${spec.jsonColumn} = CAST(? AS jsonb)" }) + "text_original = CAST(? AS jsonb)"
        val guard = spec.columns.map { "$it IS NOT DISTINCT FROM ?" } + listOfNotNull(spec.jsonColumn?.let { "$it IS NOT DISTINCT FROM CAST(? AS jsonb)" })
        val rows = tenant.prepareStatement("UPDATE ${spec.table} SET ${set.joinToString(", ")} WHERE id = ? AND ${guard.joinToString(" AND ")}").use { update ->
            var index = 1
            changedColumns.forEach { update.setString(index++, changed.getValue(it)) }
            if (newJson != null) update.setString(index++, newJson)
            update.setString(index++, TextOriginals.encode(entries))
            update.setObject(index++, record.id)
            spec.columns.forEach { update.setString(index++, record.raw[it]) }
            if (spec.jsonColumn != null) update.setString(index, record.jsonText)
            update.executeUpdate()
        }
        if (rows == 0) {
            val exists = tenant.prepareStatement("SELECT 1 FROM ${spec.table} WHERE id = ?").use { query ->
                query.setObject(1, record.id)
                query.executeQuery().use { it.next() }
            }
            return@transaction if (exists) Write.Changed else Write.Gone
        }
        // Only lengths reach the log of activity, and only from the callback of the module: never the original or the translation.
        if (translatedFields.isNotEmpty()) {
            spec.onTranslated?.invoke(tenant, record.id, translatedFields.map { field -> Triple(field, record.texts.getValue(field), changed.getValue(field)) })
        }
        Write.Done
    }

    // Queue row: terminal states delete it, also `sin_traductor` and `fallido` (the record comes back when somebody opens it, RecordTexts.opened);
    // a failure of the text itself retries once (MaxTextRetries) and then is final; a provider error of THIS record's request backs off 2^attempts
    // minutes (6 hours at most) and counts, up to MaxAttempts; what a provider error left unsent waits the same backoff without counting; the daily
    // cap waits for the next UTC midnight (the day of the usage); what the time limit left goes now.
    private fun queue(
        tenant: Connection, spec: RecordTextSpec, claim: RecordClaim, decided: List<IntakeResult>, pending: Int, providerError: String?, mine: Boolean,
        capReached: Boolean, now: Instant,
    ) {
        var due: Instant? = null
        var attempts = claim.attempts
        var error = ""
        fun later(at: Instant, why: String) {
            if (due == null || at.isAfter(due)) {
                due = at
                error = why
            }
        }
        fun backoff(why: String) {
            attempts = claim.attempts + 1
            later(now.plus(Duration.ofMinutes(minOf(360L, 1L shl minOf(attempts, 10)))), why)
        }
        if (decided.any { it.state == IntakeState.Failed } && claim.attempts < MaxTextRetries) backoff("la traduccion no se pudo aplicar")
        if (pending > 0) {
            when {
                providerError != null && mine -> backoff(providerError)
                providerError != null -> later(now.plus(Duration.ofMinutes(minOf(360L, 1L shl minOf(claim.attempts + 1, 10)))), providerError)
                capReached -> later(now.atZone(ZoneOffset.UTC).toLocalDate().plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant(), "tope diario de traduccion")
                else -> later(now, "")
            }
        }
        val at = due
        if (at == null) RecordTextQueue.done(tenant, spec, claim.id, claim.version)
        else RecordTextQueue.reschedule(tenant, spec, claim.id, claim.version, at, attempts, error)
    }

    // A record whose evaluation threw: one more try with backoff, or out of the queue after MaxAttempts.
    private fun retryOrDrop(tenant: Connection, spec: RecordTextSpec, claim: RecordClaim, now: Instant, why: String) {
        val attempts = claim.attempts + 1
        if (attempts >= MaxAttempts) {
            RecordTextQueue.done(tenant, spec, claim.id, claim.version)
            return
        }
        RecordTextQueue.reschedule(tenant, spec, claim.id, claim.version, now.plus(Duration.ofMinutes(minOf(360L, 1L shl minOf(attempts, 10)))), attempts, why)
    }

    private fun read(tenant: Connection, spec: RecordTextSpec, ids: List<UUID>, managed: Set<String>): List<Record> {
        // Never swallowed here: without what to mask nothing may be sent ([run] counts a try for each claimed record). A record without its row of values
        // is never sent either (it is left `fallido`, as an incomplete one).
        val values = spec.values(tenant, ids)
        val select = listOf("id") + spec.columns + listOfNotNull(spec.jsonColumn?.let { "$it::text" }) + "text_original::text"
        return tenant.prepareStatement("SELECT ${select.joinToString(", ")} FROM ${spec.table} WHERE id = ANY(?)").use { query ->
            query.setArray(1, tenant.createArrayOf("uuid", ids.toTypedArray()))
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        val id = rows.getObject(1, UUID::class.java)
                        var index = 2
                        val raw = LinkedHashMap<String, String?>()
                        spec.columns.forEach { raw[it] = rows.getString(index++) }
                        val jsonText = if (spec.jsonColumn != null) rows.getString(index++) else null
                        val texts = LinkedHashMap<String, String>()
                        spec.columns.forEach { texts[it] = raw[it].orEmpty() }
                        if (jsonText != null) {
                            val own = (runCatching { json.parseToJsonElement(jsonText) }.getOrNull() as? JsonObject).orEmpty()
                            own.forEach { (key, value) ->
                                val field = RecordTextSpec.JsonPrefix + key
                                val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                                if (field in managed && text != null) texts[field] = text
                            }
                        }
                        val protect = values[id]
                        add(Record(id, texts, raw, jsonText, TextOriginals.decode(rows.getString(index)), protect?.protect.orEmpty(), protect?.names.orEmpty(), protect?.complete ?: false))
                    }
                }
            }
        }
    }

    private fun JsonObject?.orEmpty(): JsonObject = this ?: JsonObject(emptyMap())
}
