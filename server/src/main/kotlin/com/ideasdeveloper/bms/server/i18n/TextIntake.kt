package com.ideasdeveloper.bms.server.i18n

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import com.ideasdeveloper.bms.server.translation.TranslatorStatus
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** What happened to the text of a field (the `s` of [TextOriginal]). */
enum class IntakeState(val id: String) {
    Translated("traducido"),
    Corrected("corregido"),
    AlreadyBase("ya_es"),
    Doubtful("dudoso"),
    NoTranslator("sin_traductor"),
    Failed("fallido"),
}

/**
 * A text to evaluate: [key] is the caller's own identifier, [protect] the values of the record that must never reach the provider (hidden
 * whole and, when short, word by word), [names] the names of the person (hidden part by part, see [TextMask.mask]) and [group] the record
 * it belongs to: texts of different groups never travel in the same request to the provider (one record cannot inject instructions into the
 * translation of another one).
 */
data class IntakeText(
    val key: String,
    val text: String,
    val protect: Collection<String>,
    val names: Collection<String> = emptyList(),
    val group: String = key,
)

/** [text] is the text to store (the translation, or the original when nothing changed); [language] the detected or guessed source. */
data class IntakeResult(val key: String, val state: IntakeState, val text: String, val language: String?)

/**
 * Results of a batch; a text without result is pending (daily cap, time limit or provider error). [providerError] never carries client
 * text. [providerError] is set only when the provider itself failed (network, server, key, quota); a text it could not handle is [IntakeState.Failed].
 * [failedGroup] is the group ([IntakeText.group]) whose request failed with that provider error (null when the error came before any request
 * was sent): the groups after it were never sent, so their caller must not count a try.
 */
data class IntakeBatch(val results: List<IntakeResult>, val capReached: Boolean, val providerError: String?, val failedGroup: String? = null)

/**
 * Thrown by [TextTranslator.translateToBase] when the server's own daily limit of what it pays to the provider is spent (TRADUCTOR_SERVIDOR_DISENO.md §4):
 * [TextIntake] treats it as a cap ([IntakeBatch.capReached]): the reservation of the company is given back, nothing is marked failed and the
 * provider is not paused. The message never carries client text.
 */
class TranslationQuotaException(message: String) : Exception(message)

/**
 * Thrown by [TextTranslator.translateToBase] when the provider is resting after a failure and nothing was sent: [TextIntake] gives back the reservation of the
 * company and leaves the texts pending (no try is counted). The message never carries client text.
 */
class TranslatorPausedException(message: String) : Exception(message)

/** What a reader sees of a text (see [TextOriginals.forReader]): [original] is true when [text] is the one the client wrote. */
data class ShownText(val text: String, val original: Boolean)

/** One field of the `text_original` JSON of a record: [o] original, [l] its language, [s] state, [at] ISO instant, [h] short hash of the stored value. */
@Serializable
data class TextOriginal(val o: String? = null, val l: String? = null, val s: String, val at: String, val h: String)

/** Reading, writing and deciding on the `text_original` JSON (one entry per field). */
object TextOriginals {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = false }
    private val serializer = MapSerializer(String.serializer(), TextOriginal.serializer())

    /** Invalid or null JSON gives an empty map; never throws. */
    fun decode(json: String?): Map<String, TextOriginal> =
        if (json.isNullOrBlank()) emptyMap() else runCatching { this.json.decodeFromString(serializer, json) }.getOrDefault(emptyMap())

    fun encode(entries: Map<String, TextOriginal>): String = json.encodeToString(serializer, entries)

    /**
     * The text a reader of language [reader] sees (TRADUCTOR_SERVIDOR_DISENO.md §5): the original of the client when it was translated or
     * corrected and it is written in the language of the reader (`en-US` is `en`), else the [stored] text in the base language.
     */
    fun forReader(entry: TextOriginal?, stored: String, reader: String = I18n.language()): ShownText {
        val original = entry?.o
        if (entry == null || original.isNullOrEmpty() || reader == I18n.Source) return ShownText(stored, false)
        if (entry.s != IntakeState.Translated.id && entry.s != IntakeState.Corrected.id) return ShownText(stored, false)
        val written = entry.l?.substringBefore('-')?.lowercase()?.takeIf { it.isNotEmpty() } ?: return ShownText(stored, false)
        return if (written == reader.substringBefore('-').lowercase()) ShownText(original, true) else ShownText(stored, false)
    }

    /** First 16 hex characters of [TextTranslation.hash]. */
    fun hash(value: String): String = TextTranslation.hash(value).take(16)

    /** A field needs evaluation when it was never evaluated, a person changed it since, or the last try had no translator or failed. */
    fun needsEvaluation(previous: TextOriginal?, value: String): Boolean =
        previous == null || previous.h != hash(value) ||
            previous.s == IntakeState.NoTranslator.id || previous.s == IntakeState.Failed.id

    /**
     * Whether [previous] keeps an original of the client that must never be lost when the field now holds [value]: it was translated or
     * corrected, or its original differs from [value] (a person rewrote a text that was not translated yet, or a translated one that is
     * being evaluated again).
     */
    fun keepsOriginal(previous: TextOriginal?, value: String): Boolean =
        previous?.o != null && (previous.s == IntakeState.Translated.id || previous.s == IntakeState.Corrected.id || previous.o != value)

    /**
     * The entry of a field after [result]. Spanish or doubtful text never translated gets an entry without original (`o = null`, state `ya_es` or
     * `dudoso`, the hash of the value): a record already evaluated is not queued again when it is opened. Once a field keeps an original of the
     * client ([keepsOriginal]) that `o` and its language stay whatever happens next: a person who rewrites the translated text (in Spanish or in
     * another language that is translated again) leaves it `corregido`; when the new text cannot be translated yet it is `sin_traductor`/`fallido`
     * with the same original, and is retried.
     */
    fun next(previous: TextOriginal?, value: String, result: IntakeResult, now: Instant): TextOriginal {
        val at = now.toString()
        val kept = if (keepsOriginal(previous, value)) previous else null
        return when (result.state) {
            IntakeState.Translated ->
                if (kept != null) TextOriginal(o = kept.o, l = kept.l, s = IntakeState.Corrected.id, at = at, h = hash(result.text))
                else TextOriginal(o = value, l = result.language, s = IntakeState.Translated.id, at = at, h = hash(result.text))
            IntakeState.AlreadyBase, IntakeState.Doubtful, IntakeState.Corrected ->
                if (kept != null) TextOriginal(o = kept.o, l = kept.l, s = IntakeState.Corrected.id, at = at, h = hash(value))
                else TextOriginal(o = null, l = result.language, s = if (result.state == IntakeState.Doubtful) IntakeState.Doubtful.id else IntakeState.AlreadyBase.id, at = at, h = hash(value))
            IntakeState.NoTranslator, IntakeState.Failed ->
                if (kept != null) TextOriginal(o = kept.o, l = kept.l, s = result.state.id, at = at, h = hash(value))
                else TextOriginal(o = value, l = result.language, s = result.state.id, at = at, h = hash(value))
        }
    }
}

/** Daily characters sent to the provider by a company (tenant table `text_intake_usage`, V027). */
interface TextIntakeUsage {
    fun used(tenant: Connection, day: LocalDate): Long

    /**
     * Reserves [characters] of [day] and counts one request, only when the day stays within [cap]: true when reserved. Atomic (one
     * conditional UPDATE), so two runs at once never go over the cap. It is called BEFORE the request: a request that fails still counts.
     */
    fun reserve(tenant: Connection, day: LocalDate, characters: Long, cap: Long): Boolean

    /** Gives back a reservation that was never sent (no provider configured for the company). */
    fun release(tenant: Connection, day: LocalDate, characters: Long)
}

object JdbcTextIntakeUsage : TextIntakeUsage {
    override fun used(tenant: Connection, day: LocalDate): Long =
        tenant.prepareStatement("SELECT characters FROM text_intake_usage WHERE day = ?").use { query ->
            query.setObject(1, day)
            query.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else 0L }
        }

    override fun reserve(tenant: Connection, day: LocalDate, characters: Long, cap: Long): Boolean {
        require(characters >= 0) { "characters must not be negative" }
        tenant.prepareStatement("INSERT INTO text_intake_usage (day) VALUES (?) ON CONFLICT (day) DO NOTHING").use { insert ->
            insert.setObject(1, day)
            insert.executeUpdate()
        }
        return tenant.prepareStatement(
            "UPDATE text_intake_usage SET characters = characters + ?, requests = requests + 1 WHERE day = ? AND characters + ? <= ? RETURNING characters"
        ).use { update ->
            update.setLong(1, characters)
            update.setObject(2, day)
            update.setLong(3, characters)
            update.setLong(4, cap)
            update.executeQuery().use { it.next() }
        }
    }

    override fun release(tenant: Connection, day: LocalDate, characters: Long) {
        tenant.prepareStatement(
            "UPDATE text_intake_usage SET characters = GREATEST(characters - ?, 0), requests = GREATEST(requests - 1, 0) WHERE day = ?"
        ).use { update ->
            update.setLong(1, characters)
            update.setObject(2, day)
            update.executeUpdate()
        }
    }
}

/**
 * Brings the free text of records to the base language (TRADUCCION_DATOS_DISENO.md): guesses the language, masks what must not leave
 * (TextMask), respects the daily cap of the company and asks the registered providers. Reach it through `access.textTranslation.intake`.
 * [process] never throws and never logs client text.
 *
 * Nothing is cached: the free texts of records almost never repeat, a cache would grow without limit and an answer of the provider
 * must never be reused for another record. Each request carries the texts of ONE record ([IntakeText.group]), at most [Chunk] texts and
 * [MaxRequestCharacters] characters; a text longer than [MaxTextCharacters] is [IntakeState.Failed] without calling. Every answer is checked
 * before it is used: the markers must all come back, each as many times (in any order), no link, email, phone, date or number may appear outside a
 * marker, it may not be empty nor grow beyond [MaxGrowth] times the text plus [GrowthMargin] characters and, for a text of more than
 * [FidelityMinLength] characters, its length must stay between [MinRatio] and [MaxRatio] times the one sent (CJK characters count 3): an answer that
 * follows instructions hidden in the text (a message of a customer, a lead of the web) instead of translating it is discarded and the text stays as written.
 */
class TextIntake(
    private val providers: () -> List<TextTranslator>,
    private val usage: TextIntakeUsage = JdbcTextIntakeUsage,
    private val dailyCharacters: Long = defaultDailyCharacters(),
    private val clock: () -> Instant = Instant::now,
) {
    private val log = LoggerFactory.getLogger(TextIntake::class.java)

    /**
     * The daily cap of the company of a connection, set by [TextTranslation.attachCore] (the server's settings, per company). When present
     * it replaces [dailyCharacters].
     */
    @Volatile
    internal var capOf: ((Connection) -> Long)? = null

    /** Whether a provider can translate for the company of [tenant] right now (its status is [TranslatorStatus.Ready]). */
    fun ready(tenant: Connection): Boolean = providers().firstNotNullOfOrNull { provider ->
        try {
            provider.status(tenant)
        } catch (failure: Exception) {
            log.warn("No se pudo leer el estado del traductor: {}", failure.javaClass.simpleName)
            TranslatorStatus.NotConfigured
        }
    } == TranslatorStatus.Ready

    private class Pending(val item: IntakeText, val masked: TextMask.Masked, val guessed: String?)

    /**
     * Evaluates [items]. With [until], no request to the provider starts at or after that instant: what is left has no result (pending), like
     * after the daily cap but without [IntakeBatch.capReached].
     */
    fun process(tenant: Connection, items: List<IntakeText>, target: String = I18n.Source, until: Instant? = null): IntakeBatch =
        process(tenant, items, target, until, emptySet())

    /**
     * [process] where the texts of the groups in [withheld] are never sent: their people could not all be read (RecordValues.complete), so a name could go out
     * unmasked. What would have gone to the provider is [IntakeState.Failed] without a request (a text already in [target] or doubtful is decided as always).
     */
    internal fun process(tenant: Connection, items: List<IntakeText>, target: String, until: Instant?, withheld: Set<String>): IntakeBatch {
        val results = HashMap<String, IntakeResult>()
        val candidates = ArrayList<Pending>()
        items.forEach { item ->
            val masked = TextMask.mask(item.text, item.protect, item.names)
            val guess = TextLanguageGuess.guess(masked.text)
            when {
                guess.confident && guess.language == target -> results[item.key] = IntakeResult(item.key, IntakeState.AlreadyBase, item.text, target)
                !guess.confident -> results[item.key] = IntakeResult(item.key, IntakeState.Doubtful, item.text, guess.language)
                // Too long for one answer of the provider: never sent (a split could break a sentence or a marker).
                masked.text.length > MaxTextCharacters || item.group in withheld -> results[item.key] = IntakeResult(item.key, IntakeState.Failed, item.text, guess.language)
                else -> candidates += Pending(item, masked, guess.language)
            }
        }
        var capReached = false
        var providerError: String? = null
        var failedGroup: String? = null
        if (candidates.isNotEmpty()) {
            val outcome = translate(tenant, candidates, target, until, results)
            capReached = outcome.capReached
            providerError = outcome.providerError
            failedGroup = outcome.failedGroup
        }
        return IntakeBatch(items.mapNotNull { results[it.key] }, capReached, providerError, failedGroup)
    }

    // Requests of one group each, within [Chunk] texts and [MaxRequestCharacters]; equal texts of a group travel once.
    private fun requests(candidates: List<Pending>): List<List<Pending>> {
        val out = ArrayList<List<Pending>>()
        candidates.groupBy { it.item.group }.values.forEach { group ->
            var current = ArrayList<Pending>()
            var texts = HashSet<String>()
            var characters = 0
            group.forEach { pending ->
                val text = pending.masked.text
                val adds = if (text in texts) 0 else text.length
                if (current.isNotEmpty() && adds > 0 && (texts.size >= Chunk || characters + adds > MaxRequestCharacters)) {
                    out += current
                    current = ArrayList()
                    texts = HashSet()
                    characters = 0
                }
                current += pending
                if (texts.add(text)) characters += text.length
            }
            if (current.isNotEmpty()) out += current
        }
        return out
    }

    private class Outcome(val capReached: Boolean, val providerError: String?, val failedGroup: String? = null)

    // Fills [results] for the texts that got an answer.
    private fun translate(
        tenant: Connection, candidates: List<Pending>, target: String, until: Instant?, results: MutableMap<String, IntakeResult>,
    ): Outcome {
        val list = providers()
        if (list.isEmpty()) {
            candidates.forEach { results[it.item.key] = noTranslator(it) }
            return Outcome(false, null)
        }
        val today = clock().atZone(ZoneOffset.UTC).toLocalDate()
        val cap = capOf?.let { of -> runCatching { of(tenant) }.getOrNull() } ?: dailyCharacters
        val requests = requests(candidates)
        for ((index, request) in requests.withIndex()) {
            if (until != null && !clock().isBefore(until)) return Outcome(false, null)
            val texts = request.map { it.masked.text }.distinct()
            val characters = texts.sumOf { it.length }.toLong()
            val reserved = try {
                usage.reserve(tenant, today, characters, cap)
            } catch (failure: Exception) {
                log.warn("No se pudo registrar el uso diario del traductor: {}", failure.javaClass.simpleName)
                return Outcome(false, "No se pudo registrar el uso diario")
            }
            if (!reserved) return Outcome(true, null)
            var answer: List<BaseTranslation>? = null
            try {
                for (provider in list) {
                    answer = provider.translateToBase(tenant, texts, target)
                    if (answer != null) break
                }
            } catch (quota: TranslationQuotaException) {
                // The server's own daily limit: like the cap of the company, nothing is lost and nothing is marked failed.
                runCatching { usage.release(tenant, today, characters) }
                return Outcome(true, null)
            } catch (paused: TranslatorPausedException) {
                // Nothing was sent: the reservation goes back and the texts wait, without a try counted (no group failed).
                runCatching { usage.release(tenant, today, characters) }
                return Outcome(false, "traductor en pausa")
            } catch (rejected: TextRejectedException) {
                // These texts, not the provider: they stay as written and the rest go on.
                log.info("El traductor rechazo {} textos ({} caracteres): {}", texts.size, characters, rejected.javaClass.simpleName)
                request.forEach { results[it.item.key] = failed(it) }
                continue
            } catch (failure: Exception) {
                log.warn("Error del traductor de texto libre: {}", failure.javaClass.simpleName)
                return Outcome(false, "Error del proveedor de traduccion (${failure.javaClass.simpleName})", request.first().item.group)
            }
            if (answer == null) {
                // No provider with settings for this company: nothing was sent, and what is left cannot be translated.
                runCatching { usage.release(tenant, today, characters) }
                requests.drop(index).flatten().forEach { results[it.item.key] = noTranslator(it) }
                return Outcome(false, null)
            }
            if (answer.size != texts.size) {
                log.info("El traductor devolvio {} textos de {}", answer.size, texts.size)
                request.forEach { results[it.item.key] = failed(it) }
                continue
            }
            val byText = texts.indices.associate { texts[it] to answer[it] }
            request.forEach { pending -> results[pending.item.key] = outcome(pending, byText.getValue(pending.masked.text), target) }
        }
        return Outcome(false, null)
    }

    private fun noTranslator(pending: Pending) = IntakeResult(pending.item.key, IntakeState.NoTranslator, pending.item.text, pending.guessed)

    private fun failed(pending: Pending) = IntakeResult(pending.item.key, IntakeState.Failed, pending.item.text, pending.guessed)

    // The result of one answer of the provider, after checking it.
    private fun outcome(pending: Pending, answer: BaseTranslation, target: String): IntakeResult {
        val key = pending.item.key
        val original = pending.item.text
        if (answer.detected != null && answer.detected.startsWith(target, ignoreCase = true)) return IntakeResult(key, IntakeState.AlreadyBase, original, target)
        if (!acceptable(pending.masked.text, answer.text, orderedMarkers(pending.masked))) return failed(pending)
        val restored = TextMask.unmask(answer.text, pending.masked) ?: return failed(pending)
        if (squash(restored) == squash(original)) return IntakeResult(key, IntakeState.AlreadyBase, original, target)
        return IntakeResult(key, IntakeState.Translated, restored, answer.detected ?: pending.guessed)
    }

    // NFC too: the masked text (and so the restored one) is in NFC, the original may come decomposed.
    private fun squash(text: String) = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFC).replace(Spaces, "").lowercase()

    companion object {
        const val DefaultDailyCharacters = 500_000L
        /** Texts per request to the provider. */
        const val Chunk = 20
        /** Characters (masked) per request to the provider. */
        const val MaxRequestCharacters = 6_000
        /** A longer text (masked) is never sent: it would not fit in one answer of the provider. */
        const val MaxTextCharacters = 4_000
        /** An answer longer than MaxGrowth x the text + GrowthMargin is discarded (a CJK text grows about 3x in Spanish). */
        const val MaxGrowth = 4
        const val GrowthMargin = 80

        /** Texts longer than this (masked) must keep a length between [MinRatio] and [MaxRatio] times the one sent. */
        const val FidelityMinLength = 40
        const val MinRatio = 0.4
        const val MaxRatio = 2.5

        private val Spaces = Regex("\\s+")
        private val Markers = Regex("⟦\\d+⟧")

        /**
         * Whether [answer] (with markers) is an acceptable translation of [sent]: not empty, not too long, the same markers (in any order, except the
         * [ordered] ones, that keep their order among themselves), no new link/email/phone/date/number and, past [FidelityMinLength], a length in proportion to the text sent.
         */
        // @JvmOverloads keeps acceptable(String, String), a frozen member of the SDK (CRM_EXTENSION_API.md 2.5).
        @JvmOverloads
        fun acceptable(sent: String, answer: String, ordered: Set<String> = emptySet()): Boolean {
            if (answer.isBlank() && sent.isNotBlank()) return false
            if (answer.length > MaxGrowth * sent.length + GrowthMargin) return false
            if (sent.length > FidelityMinLength) {
                val ratio = weight(answer).toDouble() / weight(sent)
                if (ratio < MinRatio || ratio > MaxRatio) return false
            }
            // The same markers, each as many times, in any order: the order of the words changes from one language to another.
            if (Markers.findAll(sent).map { it.value }.sorted().toList() != Markers.findAll(answer).map { it.value }.sorted().toList()) return false
            // Two amounts, dates or links swapped would change what the text says: those keep the order they were sent in.
            if (ordered.isNotEmpty() && Markers.findAll(sent).map { it.value }.filter { it in ordered }.toList() != Markers.findAll(answer).map { it.value }.filter { it in ordered }.toList()) return false
            return !TextMask.introducesData(answer)
        }

        /** The markers of [masked] that hide a link, email, phone, date or number (also a value of the record that carries one, as a code; never a name): their order may not change. */
        fun orderedMarkers(masked: TextMask.Masked): Set<String> =
            masked.values.indices.filter { TextMask.introducesData(masked.values[it]) }.map { "⟦$it⟧" }.toSet()

        // Length where a CJK character (Han, kana, Hangul) counts 3: one of them says about as much as three letters.
        private fun weight(text: String): Int = text.codePoints().map { point ->
            when (Character.UnicodeScript.of(point)) {
                Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL -> 3
                else -> 1
            }
        }.sum().coerceAtLeast(1)

        private fun defaultDailyCharacters(): Long =
            System.getenv("BMS_TEXT_INTAKE_DAILY_CHARS")?.trim()?.toLongOrNull()?.takeIf { it >= 0 } ?: DefaultDailyCharacters
    }
}
