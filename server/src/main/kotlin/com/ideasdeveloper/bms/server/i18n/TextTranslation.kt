package com.ideasdeveloper.bms.server.i18n

import com.ideasdeveloper.bms.server.translation.CompanyTranslationConfig
import com.ideasdeveloper.bms.server.translation.CoreTextTranslator
import com.ideasdeveloper.bms.server.texts.RecordTexts
import com.ideasdeveloper.bms.server.translation.TranslatorStatus
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.sql.Connection
import java.sql.SQLException
import java.sql.Timestamp
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Translation of one free text to the base language and the language the provider detected in it (ISO code, null if unknown). */
data class BaseTranslation(val text: String, val detected: String?)

/**
 * Thrown by [TextTranslator.translateToBase] when the provider could not handle THESE texts (too long for its answer, an answer that is not
 * the format asked, a request it refused as invalid): [TextIntake] marks them failed and goes on with the rest, and the provider is not
 * taken as down. Any other exception is a provider error (network, server, key, quota). The message never carries client text.
 */
class TextRejectedException(message: String) : Exception(message)

/**
 * A machine translation provider registered by a module (I18N.md §8), e.g. the CRM with its
 * CrmTranslate settings. Core calls it only for cache misses, in batches, off the request thread.
 * Free texts of records go through [translateToBase] (see [TextIntake]); [translate] is for names and notes shown to a viewer.
 */
fun interface TextTranslator {
    /**
     * Translates [texts] (short texts written by the staff in an editor: the caller must never pass what an import, an extension or an agent
     * created; the free texts of records go through [translateToBase], which receives them masked) from [source] to [target]
     * for the company of [tenant] (an open connection to its database, to read the provider settings).
     * Returns the translations in the same order and size, or null when this company has no provider
     * or key configured (texts are then shown in the original). Throwing means a provider error: Core
     * logs it once and shows the originals.
     */
    fun translate(tenant: Connection, texts: List<String>, source: String, target: String): List<String>?

    /**
     * Kept only so that packages compiled before the notes went through the masked path of the free texts of records ([TextTranslation.records]) still link:
     * nothing calls it any more and no note is ever sent through it.
     */
    @Deprecated("Notes are free texts of records: they go masked through TextTranslation.records.", level = DeprecationLevel.HIDDEN)
    fun notesAllowed(tenant: Connection): Boolean = false

    /**
     * Free text of records, already masked by [TextMask] (names, addresses, emails, phones, numbers, dates and links never arrive), to the base
     * language [target] ("es"); the provider detects the source. Returns null when this company has no provider configured; throws on a provider
     * error (or while it is paused after a failure: that is not "no provider"), or [TextRejectedException] when the provider could not handle
     * these texts (too long, an invalid answer). Same size and order as [texts], which are always texts of ONE record.
     */
    fun translateToBase(tenant: Connection, texts: List<String>, target: String): List<BaseTranslation>? = null

    /**
     * A document (subject and body of a template, with its variables already hidden as tokens) from [source] to [target]; null when this
     * company has no provider or its daily limit is spent (the caller then sends the original); throws on a provider error.
     */
    fun translateDocument(tenant: Connection, subject: String, body: String, isHtml: Boolean, source: String, target: String): Pair<String, String>? = null

    /** Whether this provider can translate for the company of [tenant] and, if not, why; null when it does not say. */
    fun status(tenant: Connection): TranslatorStatus? = null

    /** When the key or the provider of this company's translator last changed (to fill what waited for it); null when unknown. */
    fun changedAt(tenant: Connection): java.time.Instant? = null
}

/** Rows of `text_translations` (tenant V010) by hash of the trimmed source text. */
interface TextTranslationStore {
    /** Hash -> translated text for [hashes] in [language]. */
    fun find(tenant: Connection, language: String, hashes: Collection<String>): Map<String, String>

    /** Stores provider translations (source -> translation); never overwrites a manual one. */
    fun saveAutomatic(tenant: Connection, language: String, translations: Map<String, String>)

    /** Stores a manual translation, which the provider never overwrites. */
    fun saveManual(tenant: Connection, language: String, source: String, translated: String)

    /** Removes a manual translation (the provider may fill it again later). */
    fun deleteManual(tenant: Connection, language: String, source: String)

    /** Manual translations of [hashes] in [language]: hash -> translated text. */
    fun findManual(tenant: Connection, language: String, hashes: Collection<String>): Map<String, String>
}

/**
 * Translation of short texts written by users (stage names, pipeline/board/category names, notes) into
 * the viewer's language, with a cache per company (I18N.md §8). Reach it through
 * `access.textTranslation` (ModuleAccessService).
 *
 * - A text is translated only when [target] differs from the company default language, which is the
 *   language texts are assumed to be written in (no detection).
 * - No provider registered, none configured for the company, a provider error or a missing cache table:
 *   the texts come back as they are, never an error.
 * - One cache query per call; only misses go to the provider, in one batch, in the background. The call
 *   waits at most [waitMillis] for them; what is not ready shows in the original and appears on the next load.
 * - Manual translations ([setManual]) win and are never overwritten by the provider.
 * - The free text of records is not handled here: it is saved in the base language and shown to each reader by [records] (queue, cache of each record and mask).
 */
class TextTranslation(
    // Opens the company's database for the background fill (the request's own connection is not shared).
    private val openTenant: (companyCode: String) -> Connection?,
    // Default language of the company.
    private val companyLanguage: (companyCode: String) -> String,
    private val store: TextTranslationStore = JdbcTextTranslationStore,
    private val waitMillis: Long = DefaultWaitMillis,
    private val executor: ExecutorService = defaultExecutor(),
    // Longest a background fill may run before it is cancelled, so one hanging provider cannot hold the pool.
    private val taskBudgetMillis: Long = TaskBudgetMillis,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val log = LoggerFactory.getLogger(TextTranslation::class.java)
    private val translators = CopyOnWriteArrayList<Pair<String, TextTranslator>>()
    // "company/language/hash" being translated now: not sent twice.
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    // company -> time of the last provider failure; the provider is not called again for FailureCooldownMillis.
    private val failures = ConcurrentHashMap<String, Long>()
    // company -> time when no provider had settings for it; no task is queued for NoProviderMillis.
    private val noProvider = ConcurrentHashMap<String, Long>()
    // Companies with a background fill running: at most one task per company, the others answer at once.
    private val busy = ConcurrentHashMap.newKeySet<String>()
    // Companies with a save translation ([translateNow]) running: at most one each, so one company cannot fill the shared pool.
    private val saving = ConcurrentHashMap.newKeySet<String>()
    private val logged = ConcurrentHashMap.newKeySet<String>()

    /** Free texts of records into the base language, with mask, language guess, cache and daily cap per company (see [TextIntake]). */
    val intake: TextIntake by lazy { TextIntake(providers = { translators.map { it.second } }) }

    /** The free text of the records of every module, with queue, cache per record and what each reader sees (TRADUCCION_FASES_FINALES.md F-B). */
    val records: RecordTexts by lazy { RecordTexts(this) }

    /**
     * Registers (or replaces, by [id]) a provider. Providers are asked in registration order, except [CoreProviderId] (the server's translator),
     * which is always the last: a module with a key of its own goes first.
     */
    fun registerTextTranslator(id: String, translator: TextTranslator) {
        translators.removeIf { it.first == id }
        translators.add(id to translator)
        // Stable and atomic on the copy-on-write list.
        translators.sortWith(compareBy { it.first == CoreProviderId })
    }

    // The server's translator, once [attachCore] ran.
    @Volatile
    private var serverTranslator: CoreTextTranslator? = null

    /** Deletes the consumption of the server of more than 13 months, once a day per process (nothing without the server's translator). */
    fun purgeServerUsage(): Int = serverTranslator?.purgeOldUsage() ?: 0

    /** The company's own translator settings, once [attachCore] ran. */
    @Volatile
    var companySettings: CompanyTranslationConfig? = null
        private set

    /**
     * Connects the server's translator: its company settings and the daily cap of each company (for [intake]), and registers [core] as
     * [CoreProviderId] (the last provider).
     */
    fun attachCore(core: CoreTextTranslator, settings: CompanyTranslationConfig, capOf: (Connection) -> Long) {
        companySettings = settings
        serverTranslator = core
        intake.capOf = capOf
        registerTextTranslator(CoreProviderId, core)
    }

    /**
     * A document (template) of the company of [tenant] from [source] to [target], by the first provider that answers; null when none does
     * (no translator, daily limit spent, read-only observation). Throws the error of the provider.
     */
    fun translateDocument(tenant: Connection, subject: String, body: String, isHtml: Boolean, source: String, target: String): Pair<String, String>? {
        if (com.ideasdeveloper.bms.server.viewas.ViewAsContext.active) return null
        for ((_, translator) in translators) translator.translateDocument(tenant, subject, body, isHtml, source, target)?.let { return it }
        return null
    }

    /** Why the company of [tenant] can or cannot be translated: the first provider that says; [TranslatorStatus.NotConfigured] when none does. */
    fun status(tenant: Connection): TranslatorStatus =
        translators.firstNotNullOfOrNull { (_, translator) -> runCatching { translator.status(tenant) }.getOrNull() } ?: TranslatorStatus.NotConfigured

    /** The latest change of the key or provider of the company's translators. */
    fun changedAt(tenant: Connection): Instant? =
        translators.mapNotNull { (_, translator) -> runCatching { translator.changedAt(tenant) }.getOrNull() }.maxOrNull()

    fun hasProvider(): Boolean = translators.isNotEmpty()

    /**
     * [texts] in [target] (default: the language of the request) for the company [companyCode] whose
     * database is [tenant]. Same size and order; blank texts and texts without translation come back as they are.
     */
    fun translate(companyCode: String, tenant: Connection, texts: List<String>, target: String = I18n.language()): List<String> =
        translate(companyCode, tenant, texts, target, from = null)

    /**
     * Like [translate] but the texts are written in [source] (not in the company language): for texts whose base language is fixed
     * by the module (Spanish for the custom fields of Clientes), whatever the company's own language is. Same cache table; a text is
     * translated only when [target] differs from [source].
     */
    fun translateFrom(companyCode: String, tenant: Connection, texts: List<String>, source: String, target: String = I18n.language()): List<String> =
        translate(companyCode, tenant, texts, target, from = source)

    /**
     * Translates [texts] from [source] to [target] while the person waits, for an editor that needs the answer before saving (a name
     * written in English that is stored in Spanish). Returns null for each text that has no translation: no provider registered, none configured
     * for the company, the provider is resting after a failure, it failed, it is a read-only observation or the time ran out.
     * Never throws. Nothing is cached.
     *
     * The work runs OFF the caller's thread and on its OWN connection to the company's database (never the request's one, which may be inside a
     * transaction that a failed read of the provider settings would abort). The texts go to the provider in small chunks, and the call waits at most
     * [budgetMillis] IN TOTAL: what is not answered by then is null (the editor saves it as written, with its notice) and the provider rests like
     * after a failure, so one slow provider does not hold every save.
     */
    fun translateNow(companyCode: String, texts: List<String>, source: String, target: String, budgetMillis: Long = SaveBudgetMillis): List<String?> {
        val none = texts.map { null }
        if (texts.isEmpty() || source == target || target !in I18n.Languages || source !in I18n.Languages) return none
        if (translators.isEmpty() || com.ideasdeveloper.bms.server.viewas.ViewAsContext.active) return none
        val lastFailure = failures[companyCode]
        if (lastFailure != null && clock() - lastFailure < FailureCooldownMillis) return none
        val lastNone = noProvider[companyCode]
        if (lastNone != null && clock() - lastNone < NoProviderMillis) return none
        val wanted = texts.map { it.trim() }.filter { it.isNotEmpty() && it.length <= MaxTextLength }.distinct()
        if (wanted.isEmpty()) return none
        // One translation at save per company at a time; the second one does not wait: it comes back untranslated (the editor's notice).
        if (!saving.add(companyCode)) return none
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis)
        val answered = ConcurrentHashMap<String, String>()
        val providers = translators.toList()
        // The slot is freed when the task really ends (a provider call may ignore the interrupt), or here if it never started.
        val claimed = java.util.concurrent.atomic.AtomicBoolean(false)
        val future: Future<*> = try {
            executor.submit(Runnable {
                if (!claimed.compareAndSet(false, true)) return@Runnable
                try {
                    val connection = try {
                        openTenant(companyCode)
                    } catch (failure: Exception) {
                        logOnce("open:$companyCode", "Text translation: database of company {} not opened: {}", companyCode, failure.message)
                        null
                    } ?: return@Runnable
                    connection.use { tenant ->
                        for (chunk in wanted.chunked(SaveChunk)) {
                            if (Thread.currentThread().isInterrupted || System.nanoTime() - deadline >= 0) break
                            val translated = ask(companyCode, providers, tenant, chunk, source, target) ?: break
                            chunk.indices.forEach { index -> translated[index].trim().takeIf { it.isNotEmpty() }?.let { answered[chunk[index]] = it } }
                        }
                    }
                } finally {
                    saving.remove(companyCode)
                }
            })
        } catch (failure: Exception) {
            saving.remove(companyCode)
            logOnce("submit", "Text translation for company {} not started: {}", companyCode, failure.message)
            return none
        }
        try {
            future.get(maxOf(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            if (claimed.compareAndSet(false, true)) saving.remove(companyCode)
            failures[companyCode] = clock()
            logOnce("save-budget:$companyCode", "Text translation for company {} did not answer in {} ms", companyCode, budgetMillis)
        } catch (_: InterruptedException) {
            future.cancel(true)
            if (claimed.compareAndSet(false, true)) saving.remove(companyCode)
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
            // The task failed: what it answered before is kept.
        }
        val snapshot = HashMap(answered)
        return texts.map { snapshot[it.trim()] }
    }

    // The translations of records to a reader run on a pool of their OWN (never the one of the labels and of the saves), at most one task per company at a
    // time: one company that opens many records without cache cannot leave the others without translations, nor without labels.
    @Volatile
    internal var recordExecutor: ExecutorService = defaultRecordExecutor()
    private val recordBusy = ConcurrentHashMap.newKeySet<String>()

    /**
     * Runs [work] off the caller's thread, on the pool of the records and on its OWN connection to the database of [companyCode] (the request's one is never
     * shared), and never waits for it: the work saves its result (the cache of the record) and the next view shows it. True when a task for [key] exists now
     * (it was started, or the same one is running). Nothing starts (false) in a read-only observation, while the company's provider rests after a failure,
     * while another task of the same company runs or when the pool is full. A task that overruns [taskBudgetMillis] is cancelled and the company rests.
     * Never throws.
     */
    internal fun background(companyCode: String, key: String, work: (Connection) -> Unit): Boolean {
        if (translators.isEmpty() || com.ideasdeveloper.bms.server.viewas.ViewAsContext.active) return false
        val lastFailure = failures[companyCode]
        if (lastFailure != null && clock() - lastFailure < FailureCooldownMillis) return false
        val slot = "record/$companyCode/$key"
        if (!inFlight.add(slot)) return true
        if (!recordBusy.add(companyCode)) {
            inFlight.remove(slot)
            return false
        }
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        // Whoever flips it first owns the release: the task when it starts, the watchdog when it cancels a task that never started.
        val claimed = java.util.concurrent.atomic.AtomicBoolean(false)
        val release = {
            if (released.compareAndSet(false, true)) {
                inFlight.remove(slot)
                recordBusy.remove(companyCode)
            }
        }
        val future: Future<*> = try {
            recordExecutor.submit {
                if (!claimed.compareAndSet(false, true)) return@submit
                try {
                    val connection = try {
                        openTenant(companyCode)
                    } catch (failure: Exception) {
                        logOnce("open:$companyCode", "Text translation: database of company {} not opened: {}", companyCode, failure.message)
                        null
                    } ?: return@submit
                    try {
                        connection.use { work(it) }
                    } catch (failure: Exception) {
                        // Only the class: the message of a driver may carry the text of a record.
                        failures[companyCode] = clock()
                        logOnce("record-work:$companyCode", "Text translation of a record for company {} failed: {}", companyCode, failure.javaClass.simpleName)
                    }
                } finally {
                    release()
                }
            }
        } catch (failure: Exception) {
            release()
            logOnce("submit-records", "Text translation of records for company {} not started: {}", companyCode, failure.javaClass.simpleName)
            return false
        }
        if (taskBudgetMillis > 0) {
            Watchdog.schedule({
                if (!future.isDone) {
                    future.cancel(true)
                    failures[companyCode] = clock()
                    if (claimed.compareAndSet(false, true)) release()
                    logOnce("budget:$companyCode", "Text translation for company {} cancelled after {} ms", companyCode, taskBudgetMillis)
                }
            }, taskBudgetMillis, TimeUnit.MILLISECONDS)
        }
        return true
    }

    /** The provider of [companyCode] failed: it is not called again for [FailureCooldownMillis]. */
    internal fun noteFailure(companyCode: String) {
        failures[companyCode] = clock()
    }

    private fun translate(companyCode: String, tenant: Connection, texts: List<String>, target: String, from: String?): List<String> {
        if (texts.isEmpty() || !needsTranslation(companyCode, target, from)) return texts
        val sources = texts.map { it.trim() }.filter { it.isNotEmpty() && it.length <= MaxTextLength }.distinct()
        if (sources.isEmpty()) return texts
        val hashes = sources.associateWith(::hash)
        val cached = try {
            store.find(tenant, target, hashes.values)
        } catch (failure: SQLException) {
            logOnce("cache:$companyCode", "Text translations of company {} not read (cache table missing?): {}", companyCode, failure.message)
            return texts
        }
        val found = HashMap<String, String>()
        sources.forEach { source -> cached[hashes.getValue(source)]?.let { found[source] = it } }
        val misses = sources.filter { it !in found }
        // A read-only observation (VER_COMO_DISENO.md §3.3) never calls the provider nor stores a translation: the executor of the fill would
        // not even carry the observation over, so the texts come back as they are, or as already translated and stored.
        if (misses.isNotEmpty() && !com.ideasdeveloper.bms.server.viewas.ViewAsContext.active) found.putAll(fill(companyCode, tenant, target, misses, from))
        return texts.map { text -> found[text.trim()] ?: text }
    }

    /** One text; see [translate]. */
    fun translate(companyCode: String, tenant: Connection, text: String, target: String = I18n.language()): String =
        translate(companyCode, tenant, listOf(text), target).first()

    /**
     * Kept only so that packages compiled before the notes went through the masked path of the free texts of records ([records]) still link: it never
     * translates and never calls a provider (the notes of a thread are shown by [RecordTexts.thread]).
     */
    @Deprecated("Notes are free texts of records: use records.thread.", level = DeprecationLevel.HIDDEN)
    @Suppress("UNUSED_PARAMETER", "unused")
    fun noteTranslations(companyCode: String, tenant: Connection, notes: List<String>, target: String = I18n.language()): List<String?> = notes.map { null }

    /** Stores a manual translation of [source] into [language] (e.g. from the stage editor). */
    fun setManual(tenant: Connection, source: String, language: String, translated: String) {
        com.ideasdeveloper.bms.server.viewas.ViewAsContext.requireNotObserving("guardar una traduccion")
        val text = source.trim()
        require(text.isNotEmpty() && translated.isNotBlank()) { "Source and translation are required" }
        require(language in I18n.Languages) { "Unsupported language: $language" }
        store.saveManual(tenant, language, text, translated.trim())
    }

    /** Removes the manual translation of [source] into [language]. */
    fun removeManual(tenant: Connection, source: String, language: String) {
        com.ideasdeveloper.bms.server.viewas.ViewAsContext.requireNotObserving("quitar una traduccion")
        store.deleteManual(tenant, language, source.trim())
    }

    /** Manual translations of [sources] into [language] (source -> translation), for an editor. */
    fun manualTranslations(tenant: Connection, sources: List<String>, language: String): Map<String, String> {
        val hashes = sources.map { it.trim() }.filter { it.isNotEmpty() }.distinct().associateBy(::hash)
        if (hashes.isEmpty()) return emptyMap()
        val rows = try {
            store.findManual(tenant, language, hashes.keys)
        } catch (failure: SQLException) {
            return emptyMap()
        }
        return rows.mapNotNull { (hash, translated) -> hashes[hash]?.let { it to translated } }.toMap()
    }

    private fun needsTranslation(companyCode: String, target: String, from: String? = null): Boolean {
        if (target !in I18n.Languages) return false
        if (from != null) return from in I18n.Languages && target != from
        val default = try {
            companyLanguage(companyCode)
        } catch (failure: Exception) {
            I18n.Source
        }
        return target != default
    }

    // Asks the providers for [misses] in the background and waits a little for the answer.
    private fun fill(companyCode: String, tenant: Connection, target: String, misses: List<String>, from: String?): Map<String, String> {
        if (translators.isEmpty() || com.ideasdeveloper.bms.server.viewas.ViewAsContext.active) return emptyMap()
        val lastFailure = failures[companyCode]
        if (lastFailure != null && clock() - lastFailure < FailureCooldownMillis) return emptyMap()
        val lastNone = noProvider[companyCode]
        if (lastNone != null) {
            if (clock() - lastNone < NoProviderMillis) return emptyMap()
            noProvider.remove(companyCode, lastNone)
        }
        // One fill per company at a time; a screen never waits behind the company's running task.
        if (!busy.add(companyCode)) return emptyMap()
        val keys = misses.associateWith { "$companyCode/$target/${hash(it)}" }
        val batch = misses.filter { inFlight.add(keys.getValue(it)) }
        if (batch.isEmpty()) {
            busy.remove(companyCode)
            return emptyMap()
        }
        val source = from ?: try {
            companyLanguage(companyCode)
        } catch (_: Exception) {
            I18n.Source
        }
        val allowed = translators.toList()
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        // Whoever flips it first owns the release: the task when it starts, the watchdog when it cancels a task that never started.
        val claimed = java.util.concurrent.atomic.AtomicBoolean(false)
        val release = {
            if (released.compareAndSet(false, true)) {
                batch.forEach { inFlight.remove(keys.getValue(it)) }
                busy.remove(companyCode)
            }
        }
        val future: Future<Map<String, String>> = try {
            executor.submit<Map<String, String>> {
                if (!claimed.compareAndSet(false, true)) return@submit emptyMap()
                try {
                    providerFill(companyCode, source, target, batch, allowed)
                } finally {
                    release()
                }
            }
        } catch (failure: Exception) {
            release()
            logOnce("submit", "Text translation for company {} not started: {}", companyCode, failure.message)
            return emptyMap()
        }
        // A task that overruns its budget is cancelled (interrupted) and its company rests like after a failure. The company
        // stays busy until the task really ends (the provider call may ignore the interrupt): the task's own finally releases it.
        if (taskBudgetMillis > 0) {
            Watchdog.schedule({
                if (!future.isDone) {
                    future.cancel(true)
                    failures[companyCode] = clock()
                    if (claimed.compareAndSet(false, true)) release()
                    logOnce("budget:$companyCode", "Text translation for company {} cancelled after {} ms", companyCode, taskBudgetMillis)
                }
            }, taskBudgetMillis, TimeUnit.MILLISECONDS)
        }
        return try {
            future.get(waitMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            emptyMap()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            emptyMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun providerFill(
        companyCode: String, source: String, target: String, texts: List<String>, providers: List<Pair<String, TextTranslator>>,
    ): Map<String, String> {
        val connection = try {
            openTenant(companyCode)
        } catch (failure: Exception) {
            logOnce("open:$companyCode", "Text translation: database of company {} not opened: {}", companyCode, failure.message)
            null
        } ?: return emptyMap()
        return connection.use { tenant ->
            val result = HashMap<String, String>()
            for (chunk in texts.chunked(MaxBatch)) {
                val translated = ask(companyCode, providers, tenant, chunk, source, target) ?: break
                chunk.indices.forEach { index ->
                    val text = translated[index].trim()
                    // A blank answer is cached as the source text so it is not sent again.
                    result[chunk[index]] = text.ifEmpty { chunk[index] }
                }
            }
            if (result.isNotEmpty()) {
                try {
                    store.saveAutomatic(tenant, target, result)
                } catch (failure: SQLException) {
                    logOnce("save:$companyCode", "Text translations of company {} not stored: {}", companyCode, failure.message)
                }
            }
            result
        }
    }

    // The first provider configured for the company; null when none is, or on a provider error.
    private fun ask(
        companyCode: String, providers: List<Pair<String, TextTranslator>>, tenant: Connection, texts: List<String>, source: String, target: String,
    ): List<String>? {
        var answered = false
        for ((id, translator) in providers) {
            val translated = try {
                translator.translate(tenant, texts, source, target)
            } catch (failure: Exception) {
                failures[companyCode] = clock()
                logOnce("provider:$id:$companyCode", "Text translation provider {} failed for company {}: {}", id, companyCode, failure.message)
                return null
            } ?: continue
            answered = true
            if (translated.size != texts.size) {
                logOnce("size:$id", "Text translation provider {} answered {} texts for {}", id, translated.size, texts.size)
                return null
            }
            failures.remove(companyCode)
            return translated
        }
        // Every provider answered null: this company has none configured.
        if (!answered) noProvider[companyCode] = clock()
        return null
    }

    private fun logOnce(key: String, message: String, vararg args: Any?) {
        if (logged.size > 10_000) logged.clear()
        if (logged.add(key)) log.warn(message, *args)
    }

    companion object {
        /** The id the server's own translator registers with. */
        const val CoreProviderId = "core"
        const val DefaultWaitMillis = 800L
        const val FailureCooldownMillis = 5 * 60_000L
        const val NoProviderMillis = 5 * 60_000L
        const val TaskBudgetMillis = 30_000L
        const val MaxBatch = 50
        // Total time an editor waits for the provider when saving (translateNow), and texts per call to it (the answers of earlier chunks are kept).
        const val SaveBudgetMillis = 6_000L
        const val SaveChunk = 10
        // Longer texts are shown in the original.
        const val MaxTextLength = 5_000

        /** SHA-256 (hex) of the trimmed text: the key of text_translations. */
        fun hash(text: String): String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.trim().toByteArray(Charsets.UTF_8)))

        // Two workers and a short queue: when full, submit is rejected and the screen shows the originals.
        private fun defaultExecutor(): ExecutorService = ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(16),
            { runnable -> Thread(runnable, "text-translation").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy(),
        )

        // The pool of the translations of records to a reader (see [recordExecutor]): two workers; when full, the record shows its saved text.
        private fun defaultRecordExecutor(): ExecutorService = ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(32),
            { runnable -> Thread(runnable, "text-translation-records").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy(),
        )

        private val Watchdog = ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "text-translation-watchdog").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }
}

/** [TextTranslationStore] on the tenant table text_translations (tenant V010). */
object JdbcTextTranslationStore : TextTranslationStore {
    override fun find(tenant: Connection, language: String, hashes: Collection<String>): Map<String, String> {
        if (hashes.isEmpty()) return emptyMap()
        return guardedTransaction(tenant) {
            tenant.prepareStatement("SELECT hash, translated_text FROM text_translations WHERE language = ? AND hash = ANY(?)").use { query ->
                query.setString(1, language)
                query.setArray(2, tenant.createArrayOf("text", hashes.toTypedArray()))
                query.executeQuery().use { rows -> buildMap { while (rows.next()) put(rows.getString(1), rows.getString(2)) } }
            }
        }
    }

    override fun findManual(tenant: Connection, language: String, hashes: Collection<String>): Map<String, String> {
        if (hashes.isEmpty()) return emptyMap()
        return guardedTransaction(tenant) {
            tenant.prepareStatement("SELECT hash, translated_text FROM text_translations WHERE language = ? AND manual AND hash = ANY(?)").use { query ->
                query.setString(1, language)
                query.setArray(2, tenant.createArrayOf("text", hashes.toTypedArray()))
                query.executeQuery().use { rows -> buildMap { while (rows.next()) put(rows.getString(1), rows.getString(2)) } }
            }
        }
    }

    override fun saveAutomatic(tenant: Connection, language: String, translations: Map<String, String>) {
        tenant.prepareStatement(
            """
            INSERT INTO text_translations (hash, language, source_text, translated_text, manual, updated_at)
            VALUES (?, ?, ?, ?, FALSE, ?)
            ON CONFLICT (hash, language) DO UPDATE SET source_text = CASE WHEN EXCLUDED.source_text = '' THEN text_translations.source_text ELSE EXCLUDED.source_text END,
                translated_text = EXCLUDED.translated_text,
                updated_at = EXCLUDED.updated_at
            WHERE NOT text_translations.manual
            """.trimIndent()
        ).use { upsert ->
            translations.forEach { (source, translated) ->
                upsert.setString(1, TextTranslation.hash(source))
                upsert.setString(2, language)
                upsert.setString(3, source)
                upsert.setString(4, translated)
                upsert.setTimestamp(5, Timestamp.from(Instant.now()))
                upsert.addBatch()
            }
            upsert.executeBatch()
        }
    }

    override fun saveManual(tenant: Connection, language: String, source: String, translated: String) {
        tenant.prepareStatement(
            """
            INSERT INTO text_translations (hash, language, source_text, translated_text, manual, updated_at)
            VALUES (?, ?, ?, ?, TRUE, ?)
            ON CONFLICT (hash, language) DO UPDATE SET source_text = EXCLUDED.source_text, translated_text = EXCLUDED.translated_text,
                manual = TRUE, updated_at = EXCLUDED.updated_at
            """.trimIndent()
        ).use { upsert ->
            upsert.setString(1, TextTranslation.hash(source))
            upsert.setString(2, language)
            upsert.setString(3, source)
            upsert.setString(4, translated)
            upsert.setTimestamp(5, Timestamp.from(Instant.now()))
            upsert.executeUpdate()
        }
    }

    override fun deleteManual(tenant: Connection, language: String, source: String) {
        tenant.prepareStatement("DELETE FROM text_translations WHERE hash = ? AND language = ? AND manual").use { delete ->
            delete.setString(1, TextTranslation.hash(source))
            delete.setString(2, language)
            delete.executeUpdate()
        }
    }

    // A screen's read must never abort the module's transaction: inside one it runs in a savepoint.
    private fun <T> guardedTransaction(tenant: Connection, read: () -> T): T {
        if (tenant.autoCommit) return read()
        val savepoint = tenant.setSavepoint()
        try {
            return read().also { runCatching { tenant.releaseSavepoint(savepoint) } }
        } catch (failure: SQLException) {
            runCatching { tenant.rollback(savepoint) }
            throw failure
        }
    }
}
