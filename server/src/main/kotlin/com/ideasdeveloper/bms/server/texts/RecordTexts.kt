package com.ideasdeveloper.bms.server.texts

import com.ideasdeveloper.bms.server.i18n.I18n
import com.ideasdeveloper.bms.server.i18n.IntakeState
import com.ideasdeveloper.bms.server.i18n.IntakeText
import com.ideasdeveloper.bms.server.i18n.TextOriginal
import com.ideasdeveloper.bms.server.i18n.TextOriginals
import com.ideasdeveloper.bms.server.i18n.TextTranslation
import com.ideasdeveloper.bms.server.viewas.ViewAsContext
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The free text of the records of every module (TRADUCCION_FASES_FINALES.md F-B), reached through `access.textTranslation.records`. A module declares
 * a [RecordTextSpec] per kind of record, installs the triggers in its migration (`text_record_install`) and calls:
 *
 * - [runDue] from the one job of the Core (lane [Lane], [RecordTextRounds]) for the specs every module and extension declares (`textSpecs`): evaluates what was
 *   queued by a person's change (mask, language, translation to Spanish).
 * - [opened] when a record is opened (a form, or `get_*` of the assistant): records of before or imported ones are queued ahead of the rest.
 * - [shown] / [listShown] to show each reader the original or the translation in their language. Lists never call the provider.
 * - [importing] / [systemWrite] around the writes of an import or of a copy that already brings its `text_original`: they do not queue.
 *
 * Nothing here logs or stores text of a client in the log or in the activity: only states, lengths and counters.
 */
class RecordTexts internal constructor(private val translation: TextTranslation) {
    private val log = LoggerFactory.getLogger(RecordTexts::class.java)

    // Database name -> (when it was read, whether the translator can translate for it): the status reads settings and usage, so a screen asks at most every 30 s.
    private val readyAt = ConcurrentHashMap<String, Pair<Long, Boolean>>()

    /** Milliseconds the answer of [ready] is kept (tests set it to 0). */
    @Volatile
    internal var readyMillis = ReadyMillis

    private fun ready(tenant: Connection): Boolean {
        val database = tenant.catalog.orEmpty()
        val now = System.currentTimeMillis()
        readyAt[database]?.takeIf { now - it.first < readyMillis }?.let { return it.second }
        val answer = translation.intake.ready(tenant)
        readyAt[database] = now to answer
        return answer
    }

    /**
     * The turn of one company in the job of the Core ([RecordTextRounds]): reads which modules have something due (one query; nothing else when none) and runs
     * the specs [specsFor] gives for them (the ones of the modules and extensions that are on in the company).
     */
    internal fun runDue(tenant: Connection, now: Instant, until: Instant, specsFor: (Set<String>) -> List<RecordTextSpec>): RecordTextIntake.Summary {
        var total = RecordTextIntake.Summary(0, 0, 0, false)
        val due = try {
            RecordTextQueue.dueModules(tenant)
        } catch (failure: SQLException) {
            // A company whose tenant V029 is not applied yet has no queue: nothing to do and nothing to log, minute after minute.
            if (failure.sqlState == UndefinedTable) return total
            throw failure
        }
        if (due.isEmpty()) return total
        val wanted = specsFor(due).filter { it.moduleId in due }
        if (wanted.isEmpty() || !ready(tenant)) return total
        for (spec in wanted) {
            if (!Instant.now().isBefore(until)) break
            total += try {
                RecordTextIntake.run(tenant, translation.intake, spec, now, PerSpec, until)
            } catch (failure: Exception) {
                // Only the class: the message of a driver may carry data of a record. The claimed rows come back after their lease.
                log.warn("El trabajo text-intake de {}/{} fallo: {}", spec.moduleId, spec.entity, failure.javaClass.simpleName)
                RecordTextIntake.Summary(0, 0, 0, false)
            }
        }
        return total
    }

    /**
     * A record was opened (or read by the assistant): what was never evaluated or changed since is queued ahead of the rest. Nothing happens in a
     * read-only observation, without a translator ready or without quota. Returns the ids that are pending (for the notice of the form); never throws.
     */
    fun opened(tenant: Connection, spec: RecordTextSpec, records: List<RecordState>): Set<UUID> {
        if (records.isEmpty() || ViewAsContext.active || cachedOnly.get() == true) return emptySet()
        return try {
            val changed by lazy { translation.changedAt(tenant) }
            val needing = records.filter { record -> record.texts.any { (field, text) -> RecordTextIntake.hasText(text) && needsEvaluation(record.entries[field], text) { changed } } }
                .map { it.id }
            if (needing.isEmpty() || !ready(tenant)) return emptySet()
            RecordTextQueue.enqueueOpened(tenant, spec, needing)
            needing.toSet()
        } catch (failure: Exception) {
            // A form never fails because of the translation: the record shows as it is.
            log.warn("No se pudo encolar un registro abierto de {}: {}", spec.moduleId, failure.javaClass.simpleName)
            emptySet()
        }
    }

    /** [opened] for ONE record read by the assistant (`get_*`): [texts] are its saved texts by field; its `text_original` is read here. Never throws. */
    fun openedRecord(tenant: Connection, spec: RecordTextSpec, id: UUID, texts: Map<String, String>): Set<UUID> =
        opened(tenant, spec, listOf(RecordState(id, texts, runCatching { originals(tenant, spec, id) }.getOrDefault(emptyMap()))))

    // Never evaluated, changed since, left without translator, or failed before the translator changed (`fallido` after the change is final until the text changes).
    private fun needsEvaluation(entry: TextOriginal?, text: String, changedAt: () -> Instant?): Boolean = when {
        entry == null || entry.h != TextOriginals.hash(text) || entry.s == IntakeState.NoTranslator.id -> true
        entry.s == IntakeState.Failed.id -> {
            val at = runCatching { Instant.parse(entry.at) }.getOrNull()
            val changed = changedAt()
            at == null || (changed != null && at.isBefore(changed))
        }
        else -> false
    }

    /**
     * What [reader] sees of each text of [record] (a field without text is not in the map): the original of the client when it is written in their
     * language; else, for a reader who is not Spanish, the saved Spanish translated to their language from the cache of the record, asking the provider
     * (masked, with quota) in the background for what is missing; else the saved text. With [pending] (see [opened]) what was never evaluated shows as
     * [ShownKind.Pending]. In a read-only observation nothing is saved and the provider is not called.
     */
    fun shown(
        companyCode: String, tenant: Connection, spec: RecordTextSpec, record: RecordState, pending: Boolean, reader: String = I18n.language(),
    ): Map<String, ShownField> {
        val result = linkedMapOf<String, ShownField>()
        val language = reader.substringBefore('-').lowercase()
        val changed by lazy { runCatching { translation.changedAt(tenant) }.getOrNull() }
        val toCache = mutableListOf<String>()
        record.texts.forEach { (field, saved) ->
            if (saved.isBlank()) return@forEach
            val entry = record.entries[field]
            val view = TextOriginals.forReader(entry, saved, reader)
            when {
                view.original -> result[field] = ShownField(view.text, ShownKind.Original)
                pending && needsEvaluation(entry, saved) { changed } -> result[field] = ShownField(saved, ShownKind.Pending)
                language != I18n.Source && language in I18n.Languages && entry?.s in TranslatableStates -> toCache += field
                else -> result[field] = ShownField(saved, ShownKind.Stored)
            }
        }
        if (toCache.isEmpty()) return result
        val cached = runCatching { RecordTextCache.read(tenant, spec, listOf(record.id), toCache, language) }.getOrDefault(emptyMap())
        val misses = mutableListOf<String>()
        var hit = false
        toCache.forEach { field ->
            val saved = record.texts.getValue(field)
            val row = cached[record.id to field]
            if (row != null && row.first == TextOriginals.hash(saved)) {
                hit = true
                result[field] = if (row.second.isBlank() || row.second == saved) ShownField(saved, ShownKind.Stored) else ShownField(row.second, ShownKind.Translated)
            } else {
                misses += field
            }
        }
        if (hit && !ViewAsContext.active && cachedOnly.get() != true) runCatching { RecordTextCache.touch(tenant, spec, record.id) }
        if (misses.isNotEmpty()) translateMisses(companyCode, tenant, spec, record, misses, language, result)
        return result
    }

    // The missing translations of one record, in one request (masked, quota) on the pool of the records. It never waits (the request may hold a lock of the
    // record): what is on its way shows as pending ("Traduciendo a tu idioma") and the next view shows it from the cache.
    private fun translateMisses(
        companyCode: String, tenant: Connection, spec: RecordTextSpec, record: RecordState, misses: List<String>, language: String, result: MutableMap<String, ShownField>,
    ) {
        val started = !ViewAsContext.active && cachedOnly.get() != true && runCatching {
            if (!ready(tenant)) return@runCatching false
            val wanted = misses.map { Miss(record.id, it, record.texts.getValue(it)) }
            val key = "${spec.moduleId}/${spec.entity}/${record.id}/$language"
            translation.background(companyCode, key) { own -> translate(own, companyCode, spec, wanted, language) }
        }.getOrDefault(false)
        misses.forEach { field ->
            val saved = record.texts.getValue(field)
            result[field] = if (started) ShownField(saved, ShownKind.Pending, forReader = true) else ShownField(saved, ShownKind.Stored)
        }
    }

    // One text of a record that still has no translation to the reader: its saved Spanish.
    private class Miss(val id: UUID, val field: String, val saved: String)

    // Runs on the pool with its own connection: what is masked is read in ONE query for all the records, each record travels in its own request
    // (TextIntake.process, mask, validation, quota) and what came back is cached per record and field. A text the provider could not translate (rejected,
    // invalid answer) or that may not be sent (its people could not all be read, RecordValues.complete) is cached EMPTY for its hash: the reader sees the
    // saved Spanish and it is not asked again until the text changes. A record without its row of values is not sent either. Nothing is cached for a record
    // whose text changed or that was deleted meanwhile ([RecordTextCache.saveIfCurrent]).
    private fun translate(own: Connection, companyCode: String, spec: RecordTextSpec, misses: List<Miss>, language: String) {
        val values = spec.values(own, misses.map { it.id }.distinct())
        val byKey = misses.associateBy { "${it.id}/${it.field}" }
        val items = misses.map { miss ->
            val protect = values[miss.id]?.protect.orEmpty().filter { it != miss.saved }
            IntakeText("${miss.id}/${miss.field}", miss.saved, protect, values[miss.id]?.names.orEmpty(), group = miss.id.toString())
        }
        val withheld = misses.map { it.id }.filter { values[it]?.complete != true }.map { it.toString() }.toSet()
        val batch = translation.intake.process(own, items, language, Instant.now().plus(BatchBudget), withheld)
        if (batch.providerError != null) translation.noteFailure(companyCode)
        batch.results.forEach { result ->
            val miss = byKey[result.key] ?: return@forEach
            // What came back is saved as the translation of THIS text; Spanish or doubtful text is saved as itself so the provider is not asked again.
            val text = when (result.state) {
                IntakeState.Translated -> result.text
                IntakeState.AlreadyBase, IntakeState.Doubtful -> miss.saved
                IntakeState.Failed -> ""
                else -> return@forEach
            }
            RecordTextCache.saveIfCurrent(own, spec, miss.id, miss.field, language, miss.saved, text)
        }
    }

    /**
     * The notes, messages or any other records of a thread that are shown together ([texts]: the saved text of [field] by record id): what each reader sees
     * ([listShown]) AND, for the readers that are not Spanish, the translation of what their cache still lacks is asked in the background, in one task, so the
     * next time the thread opens it shows from the cache. A request: one query for the originals, one for the cache and nothing from the provider; what
     * is asked goes through the mask and the quota like any text. Nothing is asked in a read-only observation, without a translator ready or without quota.
     * [BatchShown.pending] are the records whose translation is on its way.
     */
    internal fun shownBatch(
        companyCode: String, tenant: Connection, spec: RecordTextSpec, field: String, texts: Map<UUID, String>, entries: Map<UUID, Map<String, TextOriginal>>? = null,
        reader: String = I18n.language(),
    ): BatchShown {
        val language = reader.substringBefore('-').lowercase()
        val resolved = runCatching { resolve(tenant, spec, field, texts, entries, language, reader) }.getOrNull() ?: return BatchShown(emptyMap(), emptySet())
        if (resolved.missing.isEmpty() || ViewAsContext.active || cachedOnly.get() == true) return BatchShown(resolved.shown, emptySet())
        val asked = runCatching {
            if (!ready(tenant)) return@runCatching emptySet()
            val wanted = resolved.missing.entries.sortedBy { it.key }.take(MaxBatchRecords).map { Miss(it.key, field, it.value) }
            val key = "${spec.moduleId}/${spec.entity}/batch/$language/${wanted.joinToString(",") { it.id.toString() }.hashCode()}"
            // It does not wait: the task saves its result in the cache of each record.
            if (translation.background(companyCode, key) { own -> translate(own, companyCode, spec, wanted, language) }) wanted.map { it.id }.toSet() else emptySet()
        }.getOrDefault(emptySet())
        return BatchShown(resolved.shown, asked)
    }

    /**
     * The notes, messages or entries of a history shown together ([texts]: the saved text of [field] by record id, [entries] their `text_original`): it counts as
     * opening them (what was never evaluated is queued ahead of the rest, one statement) and then [shownBatch]. Each text comes with its caption
     * ([RecordTextHelp.caption]). Never calls the provider in the request, never a query per row.
     */
    fun thread(
        companyCode: String, tenant: Connection, spec: RecordTextSpec, field: String, texts: Map<UUID, String>, entries: Map<UUID, Map<String, TextOriginal>>,
        reader: String = I18n.language(),
    ): ThreadShown {
        val texted = texts.filterValues { it.isNotBlank() }
        if (texted.isEmpty()) return ThreadShown(emptyMap(), emptyMap())
        opened(tenant, spec, texted.map { (id, text) -> RecordState(id, mapOf(field to text), entries[id].orEmpty()) })
        val shown = shownBatch(companyCode, tenant, spec, field, texted, entries, reader)
        val captions = HashMap<UUID, String>()
        texted.forEach { (id, saved) ->
            RecordTextHelp.caption(entries[id]?.get(field), saved, reader, translated = id in shown.texts, pending = id in shown.pending)?.let { captions[id] = it }
        }
        return ThreadShown(shown.texts, captions)
    }

    // What a reader sees of [texts] (`shown`: the original of the client or the cached translation) and what lacks its translation (`missing`: id -> saved text).
    private class Resolved(val shown: Map<UUID, String>, val missing: Map<UUID, String>)

    // [known]: the `text_original` the caller already read (saves a query); null: it is read here.
    private fun resolve(
        tenant: Connection, spec: RecordTextSpec, field: String, texts: Map<UUID, String>, known: Map<UUID, Map<String, TextOriginal>>?, language: String, reader: String,
    ): Resolved {
        if (language == I18n.Source || language !in I18n.Languages || texts.values.none { it.isNotBlank() }) return Resolved(emptyMap(), emptyMap())
        val entries = known ?: originals(tenant, spec, texts.filterValues { it.isNotBlank() }.keys)
        val shown = linkedMapOf<UUID, String>()
        val toCache = mutableListOf<UUID>()
        texts.forEach { (id, saved) ->
            val entry = entries[id]?.get(field)
            val view = TextOriginals.forReader(entry, saved, reader)
            when {
                saved.isBlank() -> Unit
                view.original -> shown[id] = view.text
                entry?.s in TranslatableStates -> toCache += id
            }
        }
        val missing = linkedMapOf<UUID, String>()
        if (toCache.isNotEmpty()) {
            val cached = RecordTextCache.read(tenant, spec, toCache, listOf(field), language)
            toCache.forEach { id ->
                val row = cached[id to field]
                if (row == null || row.first != TextOriginals.hash(texts.getValue(id))) missing[id] = texts.getValue(id)
                else if (row.second.isNotBlank()) shown[id] = row.second
            }
        }
        return Resolved(shown, missing)
    }

    /**
     * What a list shows in the column of [field] for each of [texts] (the saved text by record id): only the records that do not show their saved text
     * to this reader (the original of the client, or the translation in the cache). Two queries at most, no provider and no writes; a record never
     * opened shows what is saved.
     */
    fun listShown(tenant: Connection, spec: RecordTextSpec, field: String, texts: Map<UUID, String>, reader: String = I18n.language()): Map<UUID, String> =
        // A list never fails because of this: without the originals the saved text is shown.
        runCatching { resolve(tenant, spec, field, texts, null, reader.substringBefore('-').lowercase(), reader).shown }.getOrDefault(emptyMap())

    /**
     * [listShown] for several fields of the same records at once ([texts]: field -> record id -> saved text), with the `text_original` the caller already
     * read ([entries]; null: read here). One query for the cache of every field (and one for the originals when [entries] is null), whatever the number of
     * fields. The answer: field -> record id -> what the reader sees, only for the texts that do not show as saved.
     */
    fun listShown(
        tenant: Connection, spec: RecordTextSpec, texts: Map<String, Map<UUID, String>>, entries: Map<UUID, Map<String, TextOriginal>>?, reader: String = I18n.language(),
    ): Map<String, Map<UUID, String>> = runCatching {
        val language = reader.substringBefore('-').lowercase()
        if (language == I18n.Source || language !in I18n.Languages) return@runCatching emptyMap()
        val texted = texts.mapValues { (_, byId) -> byId.filterValues { it.isNotBlank() } }.filterValues { it.isNotEmpty() }
        if (texted.isEmpty()) return@runCatching emptyMap()
        val known = entries ?: originals(tenant, spec, texted.values.flatMap { it.keys }.toSet())
        val shown = HashMap<String, MutableMap<UUID, String>>()
        val toCache = ArrayList<Pair<UUID, String>>()
        texted.forEach { (field, byId) ->
            byId.forEach { (id, saved) ->
                val entry = known[id]?.get(field)
                val view = TextOriginals.forReader(entry, saved, reader)
                when {
                    view.original -> shown.getOrPut(field) { linkedMapOf() }[id] = view.text
                    entry?.s in TranslatableStates -> toCache += id to field
                }
            }
        }
        if (toCache.isNotEmpty()) {
            val cached = RecordTextCache.read(tenant, spec, toCache.map { it.first }.toSet(), toCache.map { it.second }.toSet(), language)
            toCache.forEach { (id, field) ->
                val saved = texted.getValue(field).getValue(id)
                val row = cached[id to field]
                if (row != null && row.first == TextOriginals.hash(saved) && row.second.isNotBlank()) shown.getOrPut(field) { linkedMapOf() }[id] = row.second
            }
        }
        shown
    }.getOrDefault(emptyMap())

    /**
     * Cleans the common tables of the company: the cache not used for 30 days, the queue rows of more than 62 days (the record is translated when it
     * is opened) and what belongs to a module or extension that is not on any more. What is kept: the modules enabled in `tenant_modules`,
     * the extensions enabled in `tenant_extensions` and [alwaysOn] (the modules that are never listed as enabled). The rows deleted. It first reads which
     * modules have rows (a skip over the primary key, not a scan of the cache) and deletes only those that are off.
     */
    fun cleanup(tenant: Connection, alwaysOn: Collection<String> = emptyList()): Int {
        var total = RecordTextCache.purge(tenant, CacheDays)
        total += deleteBatched(tenant, "text_record_queue", "queued_at < CURRENT_TIMESTAMP - INTERVAL '$QueueDays days'", null)
        val on = activeOwners(tenant) + alwaysOn
        listOf("text_record_queue", "text_record_cache").forEach { table ->
            (moduleIds(tenant, table) - on).forEach { off ->
                total += deleteBatched(tenant, table, "module_id = ?", off)
            }
        }
        return total
    }

    // The ids of the modules with rows in [table], by a loose scan of its index that starts with module_id: as many reads as modules, not as rows.
    private fun moduleIds(tenant: Connection, table: String): Set<String> = tenant.prepareStatement(
        """
        WITH RECURSIVE m(id) AS (
            SELECT min(module_id) FROM $table
            UNION ALL
            SELECT (SELECT min(module_id) FROM $table WHERE module_id > m.id) FROM m WHERE m.id IS NOT NULL
        ) SELECT id FROM m WHERE id IS NOT NULL
        """.trimIndent()
    ).use { query -> query.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } } }

    // The modules enabled in this company and the extensions enabled in it (an extension's texts use its own id as module), also one suspended while its
    // migrations wait (`incompatible`, it goes back to `enabled` when they apply). A module has no such state: one whose migrations failed stays `enabled`.
    private fun activeOwners(tenant: Connection): Set<String> {
        val modules = tenant.prepareStatement("SELECT module_id FROM tenant_modules WHERE status = 'enabled'").use { query ->
            query.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
        }
        val extensions = tenant.prepareStatement(
            "SELECT extension_id FROM tenant_extensions WHERE status = 'enabled' OR (status = 'incompatible' AND status_before_error = 'enabled')"
        ).use { query ->
            query.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
        }
        return modules + extensions
    }

    // Deletes in batches (a bounded unit of work each) by ctid; [value] is the one parameter of [condition], when it has one.
    private fun deleteBatched(tenant: Connection, table: String, condition: String, value: String?): Int {
        var total = 0
        while (true) {
            val deleted = tenant.prepareStatement("DELETE FROM $table WHERE ctid IN (SELECT ctid FROM $table WHERE $condition LIMIT ${RecordTextCache.PurgeBatch})").use { delete ->
                if (value != null) delete.setString(1, value)
                delete.executeUpdate()
            }
            total += deleted
            if (deleted < RecordTextCache.PurgeBatch) return total
        }
    }

    companion object {
        /** The lane of the one job `text-intake` of the Core ([RecordTextRounds]): one thread, a pass a minute over every company in turn. */
        const val Lane = "text-intake"

        // Set while a module reads the records of ANOTHER company (a shared customer): nothing is queued, asked or touched there (see [cachedOnly]).
        private val cachedOnly = ThreadLocal<Boolean>()

        /**
         * Runs [block] (on this thread) as a reading of the records of another company (a customer shared with the company of the session): what each reader
         * sees comes from what is saved and from the cache of that company only. Nothing is queued, nothing is asked to the provider and nothing is written
         * there, so the quota, the queue and the use of a company are never spent by a session of another one.
         */
        fun <T> cachedOnly(block: () -> T): T {
            val before = cachedOnly.get()
            cachedOnly.set(true)
            try {
                return block()
            } finally {
                if (before == null) cachedOnly.remove() else cachedOnly.set(before)
            }
        }

        /** Records of a thread whose translation to the reader is asked in one background task, and the most that task may take. */
        const val MaxBatchRecords = 20
        private val BatchBudget = java.time.Duration.ofSeconds(20)

        /** Records evaluated per spec in a pass. */
        const val PerSpec = 40

        private const val ReadyMillis = 30_000L
        private const val UndefinedTable = "42P01"
        private const val CacheDays = 30
        private const val QueueDays = 62

        // Only a text that really is Spanish is translated to the reader (`sin_traductor` and `fallido` keep the client's own words in the column).
        private val TranslatableStates = setOf(IntakeState.Translated.id, IntakeState.Corrected.id, IntakeState.AlreadyBase.id)

        /**
         * Marks the transaction of an import (it must be open): what it writes is not queued, those records are translated when somebody opens them.
         * Reimporting the same original keeps the Spanish ([sameAsOriginal]).
         */
        fun importing(tenant: Connection) = setting(tenant, "bms.text_import")

        /** Marks the transaction (it must be open) as a write of the system that already brings its `text_original` (a copy of a record): it is not queued. */
        fun systemWrite(tenant: Connection) = setting(tenant, "bms.text_intake")

        /**
         * Runs [block] (the writes of the system that touch no text of a person: an automation that sets a field, a field removed from every record) with the mark
         * of [systemWrite] and puts the mark back as it was after it: the rest of the transaction (a person's own change) is still queued. Opens a transaction
         * when the connection has none.
         */
        fun <T> systemWriting(tenant: Connection, block: () -> T): T {
            if (tenant.autoCommit) return RecordTextQueue.transaction(tenant) { systemWriting(tenant, block) }
            val before = tenant.prepareStatement("SELECT current_setting('bms.text_intake', true)").use { query ->
                query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
            }
            systemWrite(tenant)
            val result = try {
                block()
            } catch (failure: Throwable) {
                // The mark goes back if the transaction is still alive (the caller may go on with it); on an aborted one this fails and it does not matter
                // (the mark ends with the transaction): what reaches the caller is the error of the block, never the one of putting the mark back.
                runCatching { restore(tenant, before) }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
            restore(tenant, before)
            return result
        }

        private fun restore(tenant: Connection, before: String?) =
            tenant.prepareStatement("SELECT set_config('bms.text_intake', ?, true)").use { select ->
                select.setString(1, before.orEmpty())
                select.executeQuery().use { it.next() }
            }

        private fun setting(tenant: Connection, name: String) {
            require(!tenant.autoCommit) { "A transaction must be open: the mark lasts until its end" }
            tenant.prepareStatement("SELECT set_config(?, 'on', true)").use { select ->
                select.setString(1, name)
                select.executeQuery().use { it.next() }
            }
        }

        /** Whether [incoming] is the original of the client that [entry] keeps (trim, line breaks, NFC): a reimport of the same text. */
        fun sameAsOriginal(entry: TextOriginal?, incoming: String): Boolean {
            val original = entry?.o ?: return false
            return RecordTextShown.normalize(incoming) == RecordTextShown.normalize(original)
        }

        /** The `text_original` of each record of [ids] by field (one query; records without originals are not in the map). */
        fun originals(tenant: Connection, spec: RecordTextSpec, ids: Collection<UUID>): Map<UUID, Map<String, TextOriginal>> {
            if (ids.isEmpty()) return emptyMap()
            return tenant.prepareStatement("SELECT id, text_original::text FROM ${spec.table} WHERE id = ANY(?) AND text_original <> '{}'::jsonb").use { query ->
                query.setArray(1, tenant.createArrayOf("uuid", ids.toTypedArray()))
                query.executeQuery().use { rows ->
                    buildMap { while (rows.next()) put(rows.getObject(1, UUID::class.java), TextOriginals.decode(rows.getString(2))) }
                }
            }
        }

        /** The `text_original` of a record by field; empty when it has none or the record does not exist. */
        fun originals(tenant: Connection, spec: RecordTextSpec, id: UUID): Map<String, TextOriginal> = originals(tenant, spec, listOf(id))[id].orEmpty()
    }
}
