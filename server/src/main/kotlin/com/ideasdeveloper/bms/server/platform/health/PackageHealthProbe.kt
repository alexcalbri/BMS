package com.ideasdeveloper.bms.server.platform.health

import com.ideasdeveloper.bms.server.extensions.ExtensionRegistry
import com.ideasdeveloper.bms.server.modules.ModuleRegistry
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory

/**
 * Writes `package-health.json` in the packages folder (`$MODULE_PACKAGES_ROOT`) for the smoke check of `update.sh`
 * (CRM_EXTENSION_API.md C0.12): which modules and extensions are loaded, how many MCP tools each module offers and
 * whether each package links with this Core. `update.sh` keeps the file of the previous deployment and compares.
 *
 * Content: ids, versions, counts, statuses and the names of the failed parts (`mcp`, `timeline`...). Never text of a
 * company, a customer or a message, and not even the error text of a problem (a module can report that text). The file is
 * written to a temporary file of the same folder (owner-only) and renamed over the old one, so a reader sees all of one
 * version or all of the other. The `phase` field is `linked` until the extension schemas check ends and `schemas` after it. The names of the
 * failed parts are normalized to `[a-z0-9_-]{1,32}` ([partName]). Implementation, not SDK: no module or extension references it.
 */
class PackageHealthProbe(
    private val file: Path,
    private val core: String,
    private val source: () -> Snapshot,
    private val clock: () -> Instant = Instant::now,
) {
    data class ModuleLine(val id: String, val version: String, val mcpTools: Int, val status: String, val problems: List<String>)

    data class ExtensionLine(
        val id: String,
        val module: String,
        val version: String,
        val status: String,
        val builtWithCore: String?,
        val problems: List<String>,
    )

    data class Snapshot(val modules: List<ModuleLine>, val extensions: List<ExtensionLine>)

    private val log = LoggerFactory.getLogger(PackageHealthProbe::class.java)
    private var lastWritten: String? = null

    // "linked" until the extension schemas check ends, then "schemas" (second review M2): update.sh waits for the second one.
    private var phase = PhaseLinked

    /** The schemas check ended: from now on every write says `"phase":"schemas"`. Writes at once. True when it wrote. Never throws. */
    @Synchronized
    fun schemasChecked(): Boolean {
        phase = PhaseSchemas
        return write(force = true)
    }

    /** Writes the file when the content changed since the last write, or always when [force] (startup). True when it wrote. Never throws. */
    @Synchronized
    fun write(force: Boolean = false): Boolean = try {
        val content = render(source())
        if (!force && content == lastWritten) {
            false
        } else {
            writeAtomically(withTimestamp(content))
            lastWritten = content
            true
        }
    } catch (failure: Exception) {
        log.warn("package-health.json was not written: {}", failure.toString())
        false
    }

    /** Writes now and then again every [periodSeconds] if something changed (a package that stopped linking is found lazily). */
    fun start(periodSeconds: Long = 60) {
        write(force = true)
        Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "package-health-probe").apply { isDaemon = true } }
            .scheduleWithFixedDelay({ write() }, periodSeconds, periodSeconds, TimeUnit.SECONDS)
    }

    // The part that decides whether to rewrite: everything except generatedAt.
    private fun render(snapshot: Snapshot): String = JsonObject(
        mapOf(
            "core" to JsonPrimitive(core),
            "phase" to JsonPrimitive(phase),
            "modules" to JsonArray(
                snapshot.modules.sortedBy { it.id }.map { line ->
                    JsonObject(
                        mapOf(
                            "id" to JsonPrimitive(line.id),
                            "version" to JsonPrimitive(line.version),
                            "mcpTools" to JsonPrimitive(line.mcpTools),
                            "status" to JsonPrimitive(line.status),
                            "problems" to JsonArray(line.problems.map(::partName).distinct().sorted().map(::JsonPrimitive)),
                        ),
                    )
                },
            ),
            "extensions" to JsonArray(
                snapshot.extensions.sortedBy { it.id }.map { line ->
                    JsonObject(
                        mapOf(
                            "id" to JsonPrimitive(line.id),
                            "module" to JsonPrimitive(line.module),
                            "version" to JsonPrimitive(line.version),
                            "status" to JsonPrimitive(line.status),
                            "builtWithCore" to (line.builtWithCore?.let(::JsonPrimitive) ?: JsonNull),
                            "problems" to JsonArray(line.problems.map(::partName).distinct().sorted().map(::JsonPrimitive)),
                        ),
                    )
                },
            ),
        ),
    ).toString()

    // generatedAt: UTC with a trailing Z and whole seconds, the format update.sh parses. It goes second, after core.
    private fun withTimestamp(content: String): String {
        val body = Json.parseToJsonElement(content) as JsonObject
        val ordered = LinkedHashMap<String, JsonElement>()
        ordered["core"] = body.getValue("core")
        ordered["generatedAt"] = JsonPrimitive(clock().truncatedTo(ChronoUnit.SECONDS).toString())
        body.forEach { (key, value) -> if (key != "core") ordered[key] = value }
        return JsonObject(ordered).toString() + "\n"
    }

    private fun writeAtomically(text: String) {
        val folder = file.toAbsolutePath().parent
        Files.createDirectories(folder)
        // createTempFile makes the file readable by its owner only (0600 on POSIX), then the rename keeps that.
        val temp = Files.createTempFile(folder, ".package-health-", ".tmp")
        try {
            runCatching { Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------")) }
            Files.writeString(temp, text)
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    companion object {
        const val FileName = "package-health.json"
        const val PhaseLinked = "linked"
        const val PhaseSchemas = "schemas"

        private val PartName = Regex("[a-z0-9_-]{1,32}")

        /**
         * A failed part as it goes into the file: lower case, and only what comes before the first ':' ("job:<id>" is "job"),
         * so a module that puts a name or a customer in the part never reaches the file. Anything outside [a-z0-9_-]{1,32} is "other".
         */
        fun partName(part: String): String = part.trim().lowercase().substringBefore(':').takeIf { PartName.matches(it) } ?: "other"

        /** The snapshot of the running server: installed modules (with the MCP tools each offers), loaded extensions and their health. */
        fun snapshotOf(modules: ModuleRegistry, extensions: () -> ExtensionRegistry, health: PackageHealth): () -> Snapshot = {
            val toolsByModule = modules.mcp().associate { it.moduleId to it.tools.size }
            Snapshot(
                modules = modules.definitions.map { definition ->
                    val problems = health.problemsOf("module", definition.id).map { it.part }
                    ModuleLine(
                        id = definition.id,
                        version = definition.version,
                        mcpTools = toolsByModule[definition.id] ?: 0,
                        status = if (problems.isEmpty()) "ok" else "incompatible",
                        problems = problems.distinct(),
                    )
                },
                extensions = extensions().all.map { extension ->
                    val manifest = extension.manifest
                    val problems = health.problemsOf("extension", manifest.id).map { it.part }
                    ExtensionLine(
                        id = manifest.id,
                        module = manifest.module,
                        version = manifest.version,
                        status = if (problems.isEmpty()) "ok" else "incompatible",
                        builtWithCore = health.builtWithCore("extension", manifest.id),
                        problems = problems.distinct(),
                    )
                },
            )
        }
    }
}
