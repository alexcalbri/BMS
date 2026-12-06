package com.ideasdeveloper.bms.modules.crm.texts

import com.ideasdeveloper.bms.modules.crm.CrmFields
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmFieldType
import com.ideasdeveloper.bms.modules.crm.leads.CrmAuditRules
import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.i18n.IntakeResult
import com.ideasdeveloper.bms.server.i18n.IntakeState
import com.ideasdeveloper.bms.server.i18n.IntakeText
import com.ideasdeveloper.bms.server.i18n.TextIntake
import com.ideasdeveloper.bms.server.i18n.TextOriginal
import com.ideasdeveloper.bms.server.i18n.TextOriginals
import com.ideasdeveloper.bms.modules.crm.CrmTranslate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * Job `text-intake` (TRADUCCION_DATOS_DISENO.md §5.2): the free text of the leads (`message`, `details`) is saved in Spanish and the
 * original stays in `text_original`. It evaluates the leads of the queue (the trigger of V030 queues every change of a person) and,
 * with what is left of the batch, the leads of before (backfill with a cursor, most recent first). It writes with `bms.text_intake = 'on'`
 * (the trigger does not queue it again), only if the text is still the one it read, and never touches `updated_at`, automations, notices
 * or exports. Nothing here logs or stores text of a client: only states, lengths and counters.
 *
 * Without a translator ready (none configured, or paused after a failure) a run reads the settings and stops: nothing is claimed nor
 * backfilled, so the queue rows of the new leads wait untouched for the day there is one.
 */
object CrmTextIntake {
    /** [translated] and [unchanged] count fields; [failed] the fields that could not be evaluated (failed, or left pending by an error). */
    data class Summary(val translated: Int, val unchanged: Int, val failed: Int, val capReached: Boolean)

    /** Tries of a lead after provider errors or errors while saving: the last one leaves it `fallido` and out of the queue. */
    const val MaxAttempts = 8
    /** A text that fails by itself (rejected, invalid answer, too long) fails again: one retry at most, then `fallido` for good. */
    const val MaxTextRetries = 1
    /** Time of a run: no request to the provider starts after it (each one lasts at most the time limits of CrmIntakeHttp). */
    val Budget: Duration = Duration.ofSeconds(20)
    private const val RequeueBatch = 500
    private val Fields = listOf("message", "details")
    private val TextTypes = setOf(CrmFieldType.Text, CrmFieldType.Email, CrmFieldType.Phone, CrmFieldType.Url)
    // Short long texts (a room preference, an address) are protected too; longer ones are notes, not data of the person.
    private const val MaxProtectedLength = 200
    // The same blank as the trigger of V030 (btrim of spaces, tabs, line breaks, form feeds and vertical tabs).
    private const val Blank = " \t\r\n\u000C\u000B"
    private val log = LoggerFactory.getLogger(CrmTextIntake::class.java)

    /** Whether [value] has text for the job (and for the trigger of V030). */
    fun hasText(value: String): Boolean = value.trim { it in Blank }.isNotEmpty()

    /** A translator is configured for the company and is not resting after a failure. */
    fun translatorReady(tenant: Connection): Boolean {
        val settings = try {
            CrmTranslate.load(tenant)
        } catch (failure: Exception) {
            return false
        }
        return settings.ready && settings.provider in setOf("google", "anthropic") && !CrmTranslate.coolingDown(settings)
    }

    private class Lead(
        val id: UUID, val message: String, val details: String, val originals: Map<String, TextOriginal>, val protect: List<String>, val names: List<String>,
    ) {
        fun text(field: String) = if (field == "message") message else details
    }

    private class Plan(val claim: CrmTextClaim, val lead: Lead, val kept: Map<String, TextOriginal>, val items: List<IntakeText>)

    fun run(
        tenant: Connection,
        intake: TextIntake,
        now: Instant = Instant.now(),
        limit: Int = 40,
        budget: Duration = Budget,
        ready: (Connection) -> Boolean = ::translatorReady,
    ): Summary {
        if (!ready(tenant)) return Summary(0, 0, 0, false)
        val until = Instant.now().plus(budget)
        CrmTextQueue.requeueNoTranslator(tenant, RequeueBatch)
        val claims = CrmTextQueue.claim(tenant, limit).toMutableList()
        val page = if (claims.size < limit) CrmTextQueue.backfill(tenant, limit - claims.size) else null
        page?.ids?.forEach { claims += CrmTextClaim(it, 0, 0) }
        if (claims.isEmpty()) {
            if (page != null && page.moves) CrmTextQueue.advanceBackfill(tenant, page)
            return Summary(0, 0, 0, false)
        }
        val leads = read(tenant, claims.map { it.id }).associateBy { it.id }
        val plans = ArrayList<Plan>()
        claims.forEach { claim ->
            val lead = leads[claim.id]
            if (lead == null) {
                CrmTextQueue.done(tenant, claim.id, claim.version)
                return@forEach
            }
            val kept = lead.originals.filterKeys { field -> field !in Fields || hasText(lead.text(field)) }
            val items = Fields.filter { field -> hasText(lead.text(field)) && TextOriginals.needsEvaluation(lead.originals[field], lead.text(field)) }
                .map { field -> IntakeText("${lead.id}/$field", lead.text(field), lead.protect, lead.names, group = lead.id.toString()) }
            plans += Plan(claim, lead, kept, items)
        }

        // One call: Core sends one lead per request and stops at the time limit, at the daily cap and at a provider error.
        val answer = intake.process(tenant, plans.flatMap { it.items }, until = until)
        val results = answer.results.associateBy { it.key }

        var translated = 0
        var unchanged = 0
        var failed = 0
        plans.forEach { plan ->
            try {
                val outcome = settle(tenant, plan, results, answer.providerError, answer.failedGroup, answer.capReached, now)
                translated += outcome[0]
                unchanged += outcome[1]
                failed += outcome[2]
            } catch (failure: Exception) {
                // Only the class of the error is logged. It counts as a try: a lead that always fails leaves the queue after MaxAttempts.
                log.warn("El trabajo text-intake fallo con un lead: {}", failure.javaClass.simpleName)
                failed++
                runCatching { retryOrDrop(tenant, plan.claim, now, "error al guardar") }
            }
        }
        // The backfill moves on only after its page was settled (or got its queue rows).
        if (page != null && page.moves) CrmTextQueue.advanceBackfill(tenant, page)
        if (translated + unchanged + failed > 0) log.info("text-intake: {} traducidos, {} sin cambio, {} sin resolver.", translated, unchanged, failed)
        return Summary(translated, unchanged, failed, answer.capReached)
    }

    // Writes what was decided for one lead and leaves its queue row as it must be. Returns [translated, unchanged, failed] fields.
    private fun settle(tenant: Connection, plan: Plan, results: Map<String, IntakeResult>, providerError: String?, failedGroup: String?, capReached: Boolean, now: Instant): IntArray {
        val lead = plan.lead
        // Only the lead whose request failed pays a try: the leads after it were never sent (and, without a failed request, nobody pays).
        val mine = providerError != null && failedGroup == lead.id.toString()
        val entries = LinkedHashMap(plan.kept)
        val texts = mutableMapOf("message" to lead.message, "details" to lead.details)
        val decided = ArrayList<IntakeResult>()
        // The last try after provider errors: what is still pending stays as written, `fallido`.
        val lastTry = mine && plan.claim.attempts + 1 >= MaxAttempts
        var pending = 0
        plan.items.forEach { item ->
            val field = item.key.substringAfterLast('/')
            val result = results[item.key] ?: if (lastTry) IntakeResult(item.key, IntakeState.Failed, item.text, null) else null
            if (result == null) {
                pending++
                return@forEach
            }
            decided += result
            val previous = lead.originals[field]
            val next = TextOriginals.next(previous, item.text, result, now)
            when {
                next == null -> entries.remove(field) // Spanish or doubtful: nothing to keep, nothing written
                // The same state again (no translator, failed) is not written again: only its `at` would change.
                previous != null && previous.copy(at = "") == next.copy(at = "") -> entries[field] = previous
                else -> entries[field] = next
            }
            if (result.state == IntakeState.Translated) texts[field] = result.text
        }
        val translatedFields = decided.filter { it.state == IntakeState.Translated }.map { it.key.substringAfterLast('/') }
        if (entries != lead.originals || texts["message"] != lead.message || texts["details"] != lead.details) {
            when (write(tenant, lead, texts.getValue("message"), texts.getValue("details"), entries, translatedFields)) {
                Write.Changed -> return IntArray(3) // a person changed it meanwhile: the trigger already queued it again
                Write.Gone -> {
                    CrmTextQueue.done(tenant, lead.id, plan.claim.version)
                    return IntArray(3)
                }
                Write.Done -> Unit
            }
        }
        queue(tenant, plan.claim, decided, pending, providerError, mine, capReached, now)
        val failedFields = decided.count { it.state == IntakeState.Failed } + pending
        val unchangedFields = decided.size - translatedFields.size - decided.count { it.state == IntakeState.Failed }
        return intArrayOf(translatedFields.size, unchangedFields, failedFields)
    }

    private enum class Write { Done, Changed, Gone }

    private fun write(tenant: Connection, lead: Lead, message: String, details: String, entries: Map<String, TextOriginal>, translatedFields: List<String>): Write =
        CrmRepository.transaction(tenant) {
            tenant.createStatement().use { it.execute("SET LOCAL bms.text_intake = 'on'") }
            val rows = tenant.prepareStatement(
                "UPDATE crm_leads SET message = ?, details = ?, text_original = CAST(? AS jsonb) WHERE id = ? AND message = ? AND details = ?"
            ).use { update ->
                update.setString(1, message)
                update.setString(2, details)
                update.setString(3, TextOriginals.encode(entries))
                update.setObject(4, lead.id)
                update.setString(5, lead.message)
                update.setString(6, lead.details)
                update.executeUpdate()
            }
            if (rows == 0) {
                val exists = tenant.prepareStatement("SELECT 1 FROM crm_leads WHERE id = ?").use { query ->
                    query.setObject(1, lead.id)
                    query.executeQuery().use { it.next() }
                }
                return@transaction if (exists) Write.Changed else Write.Gone
            }
            if (translatedFields.isNotEmpty()) {
                // Only lengths: never the original or the translation.
                val changes: List<ActivityChange> = translatedFields.mapNotNull { field ->
                    CrmAuditRules.textChange(field, CrmAudit.LeadLabels.getValue(field), lead.text(field), if (field == "message") message else details)
                }
                CrmAudit.lead(tenant, ActivityActor.job("Traduccion automatica"), lead.id, null, ActivityActions.Updated, { "Tradujo al espanol el texto del lead $it." }, changes)
            }
            Write.Done
        }

    // Queue row: terminal states delete it, also `sin_traductor` and `fallido` (the leads come back when a translator is saved,
    // CrmTextQueue.requestRequeue); a failure of the text itself retries once (MaxTextRetries) and then is final; a provider error of
    // THIS lead's request backs off 2^attempts minutes (6 hours at most) and counts, up to MaxAttempts; what a provider error left unsent
    // waits the same backoff without counting; the daily cap waits for the next UTC midnight (the day of the usage); what the time limit left goes now.
    private fun queue(
        tenant: Connection, claim: CrmTextClaim, decided: List<IntakeResult>, pending: Int, providerError: String?, mine: Boolean, capReached: Boolean, now: Instant,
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
        if (at == null) CrmTextQueue.done(tenant, claim.id, claim.version) else CrmTextQueue.reschedule(tenant, claim.id, claim.version, at, attempts, error)
    }

    // A lead whose evaluation threw: one more try with backoff, or out of the queue after MaxAttempts.
    private fun retryOrDrop(tenant: Connection, claim: CrmTextClaim, now: Instant, why: String) {
        val attempts = claim.attempts + 1
        if (attempts >= MaxAttempts) {
            CrmTextQueue.done(tenant, claim.id, claim.version)
            return
        }
        CrmTextQueue.reschedule(tenant, claim.id, claim.version, now.plus(Duration.ofMinutes(minOf(360L, 1L shl minOf(attempts, 10)))), attempts, why)
    }

    private fun read(tenant: Connection, ids: List<UUID>): List<Lead> {
        val fields = CrmFields.all(tenant)
        val typed = fields.filter { it.type in TextTypes }.map { it.key }
        val long = fields.filter { it.type == CrmFieldType.Textarea }.map { it.key }
        return tenant.prepareStatement(
            """
            SELECT l.id, l.message, l.details, l.text_original::text, l.custom_fields::text, c.display_name, c.primary_email, c.primary_phone,
                c.customer_code, c.flexible_attributes::text
            FROM crm_leads l LEFT JOIN customers c ON c.id = l.customer_id WHERE l.id = ANY(?)
            """.trimIndent()
        ).use { query ->
            query.setArray(1, tenant.createArrayOf("uuid", ids.toTypedArray()))
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        val custom = CrmFields.parseStored(rows.getString(5))
                        val protect = (listOf(rows.getString(7), rows.getString(8), rows.getString(9)) +
                            typed.map { key -> (custom[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull } +
                            long.map { key -> (custom[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.length <= MaxProtectedLength } } +
                            customerTexts(rows.getString(10)))
                            .filterNotNull().filter { it.isNotBlank() }
                        val names = listOfNotNull(rows.getString(6)).filter { it.isNotBlank() }
                        add(Lead(rows.getObject(1, UUID::class.java), rows.getString(2).orEmpty(), rows.getString(3).orEmpty(), TextOriginals.decode(rows.getString(4)), protect, names))
                    }
                }
            }
        }
    }

    // The short texts of the customer's own fields (customers.flexible_attributes, read as JSON: the CRM does not depend on Clientes).
    private fun customerTexts(json: String?): List<String> {
        val attributes = CrmFields.parseStored(json)
        return attributes.values.flatMap { value ->
            when (value) {
                is JsonPrimitive -> listOfNotNull(value.takeIf { it.isString }?.contentOrNull)
                is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.takeIf { item -> item.isString }?.contentOrNull }
                else -> emptyList()
            }
        }.filter { it.isNotBlank() && it.length <= MaxProtectedLength }
    }
}
