package com.ideasdeveloper.bms.server.activity

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.util.concurrent.Executors
import javax.sql.DataSource

/**
 * What module.json and extension.json may say about the log's actors (BOUNDARY_CLEANUP.md 5.1):
 * `"activityActorNames": ["Mi integracion"]`, the display names of the integrations the package writes as. They are read
 * apart from the manifests so [com.ideasdeveloper.bms.server.extensions.ExtensionManifest] and ModuleDefinition keep
 * their shape.
 */
internal object ActivityActorDeclarations {
    const val InvalidCode = "PACKAGE_ACTOR_NAME_INVALID"
    const val MaxPerPackage = 5
    const val MaxLength = 40
    private const val Key = "activityActorNames"
    private val json = Json { ignoreUnknownKeys = true }

    /** The raw value of the key: null when absent or unreadable. */
    private fun declared(manifestText: String): JsonArray? = runCatching { json.parseToJsonElement(manifestText).jsonObject[Key] as? JsonArray }.getOrNull()

    /** The names a package declares that are usable (clean, 1 to [MaxLength] characters, at most [MaxPerPackage]); none when it declares nothing. */
    fun names(manifestText: String): List<String> = declared(manifestText).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content?.let(::clean) }
        .filter { it.isNotEmpty() && it.length <= MaxLength }.distinct().take(MaxPerPackage)

    /** Problems of the declaration for the validators that run at install (a package without the key has none). */
    fun problems(manifestText: String): List<String> {
        val element = runCatching { json.parseToJsonElement(manifestText).jsonObject[Key] }.getOrNull() ?: return emptyList()
        val array = element as? JsonArray ?: return listOf("$InvalidCode: activityActorNames debe ser una lista de textos.")
        val problems = mutableListOf<String>()
        if (array.size > MaxPerPackage) problems += "$InvalidCode: activityActorNames admite como maximo $MaxPerPackage nombres."
        array.forEach { item ->
            val text = (item as? JsonPrimitive)?.takeIf { it.isString }?.content
            val name = text?.let(::clean)
            when {
                name == null -> problems += "$InvalidCode: cada nombre de activityActorNames debe ser un texto."
                name.isEmpty() || name.length > MaxLength -> problems += "$InvalidCode: '$name' debe tener entre 1 y $MaxLength caracteres."
                ActivityNames.hasOwnMarker(name) -> problems += "$InvalidCode: '$name' contiene un marcador que el registro anade por si mismo."
            }
        }
        return problems
    }

    private fun clean(text: String) = ActivityActor.clean(text).trim()
}

/**
 * The names of the log's actors that nobody may take (BOUNDARY_CLEANUP.md 5.2), apart from the generic ones that stay in
 * [ActivityNames]: the union of what every package declared, kept in `server_settings['activity.reserved_actor_names']`
 * (a sorted JSON array of folded names). It only grows: a name is never removed, so a package that does not load, was
 * removed or is missing keeps its names. Memory holds the last set loaded, which is what [ActivityNames.isReserved] reads.
 */
internal object ActivityReservedNames {
    const val SettingKey = "activity.reserved_actor_names"
    const val BackfillKey = "activity.reserved_actor_names.backfill"
    const val MaxLearned = 500
    private val log = LoggerFactory.getLogger(ActivityReservedNames::class.java)
    private val json = Json

    @Volatile private var names: Set<String> = emptySet()
    @Volatile private var central: DataSource? = null
    @Volatile private var warnedCap = false
    private val background by lazy { Executors.newSingleThreadExecutor { task -> Thread(task, "activity-reserved-names").apply { isDaemon = true } } }

    fun contains(key: String): Boolean = key in names

    fun all(): Set<String> = names

    /** The control database the set is kept in; null (tests) keeps it in memory only. */
    fun attach(source: DataSource?) { central = source }

    /** Forgets everything: for tests only. */
    fun reset() { names = emptySet(); central = null; warnedCap = false }

    @Synchronized private fun remember(keys: Collection<String>) { if (!names.containsAll(keys)) names = names + keys }

    private fun keyOf(name: String): String = ActivityNames.reservedKey(name)

    /** Adds [declared] to memory and to the stored set. False when the store could not be written (memory has them anyway). */
    fun declare(declared: Collection<String>): Boolean {
        val keys = declared.map(::keyOf).filter { it.isNotEmpty() }.toSet()
        if (keys.isEmpty()) return true
        remember(keys)
        return persist(keys)
    }

    /** An integration name the log has just seen: kept in memory at once and stored in the background (only with a store attached). */
    fun learn(name: String) {
        if (central == null) return
        val key = keyOf(name)
        if (key.isEmpty() || key == "integracion" || key in names || ActivityNames.isReserved(name)) return
        if (names.size >= MaxLearned) {
            if (!warnedCap) { warnedCap = true; log.warn("The reserved actor names reached {}; the new ones are not kept.", MaxLearned) }
            return
        }
        remember(listOf(key))
        background.execute { persist(setOf(key)) }
    }

    /** Reads the stored set into memory (a union: memory never shrinks). False when the control database cannot be read. */
    fun load(): Boolean = guarded("load") { connection -> remember(read(connection, SettingKey)) }

    /** Adds the names the manifests of every row of server_extensions declare, whatever its status (a removed one included). */
    fun loadFromExtensions(): Boolean {
        val found = mutableSetOf<String>()
        val read = guarded("read the extension manifests") { connection ->
            connection.prepareStatement("SELECT manifest::text FROM server_extensions WHERE manifest IS NOT NULL").use { query ->
                query.executeQuery().use { rows -> while (rows.next()) found += ActivityActorDeclarations.names(rows.getString(1)) }
            }
        }
        return read && declare(found)
    }

    /** One time per control database: the integration names the companies' logs already hold (BOUNDARY_CLEANUP.md 5.2.5). Resumable. */
    fun backfill(companies: () -> List<String>, connect: (String) -> Connection?): Boolean {
        var finished = false
        if (!guarded("check the backfill") { finished = read(it, BackfillKey) == setOf("done") }) return false
        if (finished) return true
        val found = sortedSetOf<String>()
        var complete = true
        for (database in runCatching(companies).getOrElse { log.warn("Companies could not be listed for the reserved names backfill"); return false }) {
            try {
                connect(database)?.use { connection ->
                    connection.createStatement().use { it.execute("SET statement_timeout = 30000") }
                    connection.prepareStatement("SELECT DISTINCT actor_name FROM activity_log WHERE actor_kind = 'integration'").use { query ->
                        query.executeQuery().use { rows -> while (rows.next()) found += rows.getString(1) }
                    }
                } ?: run { complete = false }
            } catch (failure: Exception) {
                complete = false
                log.warn("Reserved names backfill skipped company database {}: {}", database, failure.javaClass.simpleName)
            }
        }
        if (!declare(found.take(MaxLearned))) return false
        // A company that could not be read leaves the marker unset: the next start reads again.
        if (complete) guarded("mark the backfill") { setSetting(it, BackfillKey, "done") }
        return true
    }

    /** Runs [work] in the background: [attempt] until it succeeds (every 30 seconds), logging an error each time it fails. */
    fun retryInBackground(label: String, attempt: () -> Boolean) {
        background.execute {
            var tries = 0
            while (!runCatching(attempt).getOrDefault(false)) {
                if (++tries == 1) log.error("Reserved actor names: {} failed; retrying every 30 seconds (the last set loaded stays in use).", label)
                runCatching { Thread.sleep(30_000) }.onFailure { return@execute }
            }
        }
    }

    // --- The stored set ---

    private fun persist(keys: Set<String>): Boolean {
        val source = central ?: return true
        return try {
            source.connection.use { connection ->
                connection.autoCommit = false
                try {
                    // The row is created first so the SELECT ... FOR UPDATE below has something to lock: two servers starting
                    // together merge one after the other and neither loses a name.
                    connection.prepareStatement(
                        "INSERT INTO server_settings (setting_key, setting_value, updated_at) VALUES (?, '[]', CURRENT_TIMESTAMP) ON CONFLICT (setting_key) DO NOTHING",
                    ).use { it.setString(1, SettingKey); it.executeUpdate() }
                    val current = connection.prepareStatement("SELECT setting_value FROM server_settings WHERE setting_key = ? FOR UPDATE").use { query ->
                        query.setString(1, SettingKey)
                        query.executeQuery().use { rows -> if (rows.next()) parse(rows.getString(1)) else emptySet() }
                    }
                    val merged = (current + keys).toSortedSet()
                    if (merged != current) {
                        connection.prepareStatement("UPDATE server_settings SET setting_value = ?, updated_at = CURRENT_TIMESTAMP WHERE setting_key = ?").use {
                            it.setString(1, JsonArray(merged.map(::JsonPrimitive)).toString())
                            it.setString(2, SettingKey)
                            it.executeUpdate()
                        }
                    }
                    connection.commit()
                    remember(merged)
                } catch (failure: Throwable) {
                    runCatching { connection.rollback() }
                    throw failure
                }
            }
            true
        } catch (failure: Exception) {
            log.error("The reserved actor names could not be stored: {}", failure.javaClass.simpleName)
            false
        }
    }

    private fun read(connection: Connection, key: String): Set<String> =
        connection.prepareStatement("SELECT setting_value FROM server_settings WHERE setting_key = ?").use { query ->
            query.setString(1, key)
            query.executeQuery().use { rows -> if (rows.next()) parse(rows.getString(1)) else emptySet() }
        }

    private fun setSetting(connection: Connection, key: String, value: String) {
        connection.prepareStatement(
            """
            INSERT INTO server_settings (setting_key, setting_value, updated_at) VALUES (?, ?, CURRENT_TIMESTAMP)
            ON CONFLICT (setting_key) DO UPDATE SET setting_value = EXCLUDED.setting_value, updated_at = CURRENT_TIMESTAMP
            """.trimIndent(),
        ).use { it.setString(1, key); it.setString(2, value); it.executeUpdate() }
    }

    /** A stored array of names; anything else (the backfill marker "done") reads as a one-element set. */
    private fun parse(text: String?): Set<String> {
        if (text.isNullOrBlank()) return emptySet()
        val array = runCatching { json.parseToJsonElement(text) as? JsonArray }.getOrNull()
        return array?.mapNotNull { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content }?.toSet() ?: setOf(text.trim())
    }

    private fun guarded(label: String, work: (Connection) -> Unit): Boolean {
        val source = central ?: return true
        return try {
            source.connection.use(work)
            true
        } catch (failure: Exception) {
            log.error("Reserved actor names: could not {}: {}", label, failure.javaClass.simpleName)
            false
        }
    }
}
