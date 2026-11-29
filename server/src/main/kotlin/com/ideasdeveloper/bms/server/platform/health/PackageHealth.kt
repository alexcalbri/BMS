package com.ideasdeveloper.bms.server.platform.health

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * What the server knows about the health of the installed packages (modules and extensions): the parts of a package that
 * no longer link with this Core (a `LinkageError`) and the Core each jar was built with. It is implementation, not SDK:
 * no module or extension references it (CRM_EXTENSION_API.md C0.2).
 *
 * It never stores data of a company: the message of a `LinkageError` only names classes and members.
 */
class PackageHealth(private val clock: () -> Instant = Instant::now) {
    data class Problem(
        /** "module" or "extension". */
        val kind: String,
        val id: String,
        val version: String?,
        /** What failed: "mcp", "timeline", "job:<id>", "load"... */
        val part: String,
        val error: String,
        val since: Instant,
    )

    private val found = ConcurrentHashMap<Triple<String, String, String>, Problem>()
    private val builtWith = ConcurrentHashMap<Pair<String, String>, String>()

    /** Records that [part] of the package failed to link. True the first time for (kind, id, part): only then should the caller log. */
    fun linkage(kind: String, id: String, version: String?, part: String, failure: Throwable): Boolean =
        report(kind, id, version, part, describe(failure))

    /** Like [linkage] with the text already written (one line; cut to 300 characters). It must not contain data of a company. */
    fun report(kind: String, id: String, version: String?, part: String, error: String): Boolean {
        val problem = Problem(kind, id, version, part, oneLine(error), clock())
        return found.putIfAbsent(Triple(kind, id, part), problem) == null
    }

    fun problems(): List<Problem> = found.values.sortedWith(compareBy({ it.kind }, { it.id }, { it.part }))

    fun problemsOf(kind: String, id: String): List<Problem> = problems().filter { it.kind == kind && it.id == id }

    /** Forgets the problems of a package (it was installed again, so it is loaded afresh). */
    fun clear(kind: String, id: String) {
        found.keys.filter { it.first == kind && it.second == id }.forEach(found::remove)
    }

    /** Remembers the Core version the jar of a package was compiled with (META-INF/bms-build.properties), if it says. */
    fun recordBuild(kind: String, id: String, coreVersion: String?) {
        if (coreVersion.isNullOrBlank()) builtWith.remove(kind to id) else builtWith[kind to id] = coreVersion
    }

    fun builtWithCore(kind: String, id: String): String? = builtWith[kind to id]

    private fun describe(failure: Throwable): String = "${failure.javaClass.simpleName}: ${failure.message}"

    private fun oneLine(text: String): String = text.replace(Regex("\\s+"), " ").trim().take(MaxErrorLength)

    private companion object {
        const val MaxErrorLength = 300
    }
}
