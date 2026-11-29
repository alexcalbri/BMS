package com.ideasdeveloper.bms.modules.eventos

import com.ideasdeveloper.bms.server.extensions.ServerExtension
import com.ideasdeveloper.bms.server.modules.JobBackoff
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import org.slf4j.LoggerFactory
import com.ideasdeveloper.bms.modules.eventos.api.EventosImportJobContext
import com.ideasdeveloper.bms.modules.eventos.api.EventosImportSource

object EventosImportSources {
    private val log = LoggerFactory.getLogger(EventosImportSources::class.java)

    @Volatile
    private var linked: List<EventosImportSource> = emptyList()

    /** Called once at startup with the extensions of the module; keeps the ones that are import sources. */
    fun link(extensions: List<ServerExtension>) {
        linked = extensions.filterIsInstance<EventosImportSource>()
    }

    val all: List<EventosImportSource> get() = linked

    /**
     * What the user sees for the source whose items are keyed "<source>:<id>" ("monday:12" -> "Monday"): the title of the linked source
     * (its id is "<module>_<source>"), or the prefix with a capital when that source is not linked, so a stored note reads the same either way.
     */
    fun titleFor(key: String): String {
        val prefix = key.substringBefore(':')
        return all.firstOrNull { it.sourceId.substringAfter('_') == prefix }?.title ?: prefix.replaceFirstChar { it.uppercase() }
    }

    /** The sources the company has enabled. A source that fails to answer counts as disabled. */
    fun enabled(tenant: Connection, companyCode: String): List<EventosImportSource> = all.filter { source ->
        runCatching { source.enabled(tenant, companyCode) }
            .onFailure { log.warn("No se pudo comprobar la fuente de importación {} ({}).", source.sourceId, it.javaClass.simpleName) }
            .getOrDefault(false)
    }

    /**
     * [block] of [source]. Its import extensions are compiled against `eventos.api`: one compiled against another version of the module (or
     * of the Core) fails with a LinkageError (NoSuchMethodError...). It is reported to the Core (the panel marks that extension) and
     * answers [fallback]; the module and its other sources keep working.
     */
    inline fun <T> guarded(source: EventosImportSource, part: String, fallback: T, block: () -> T): T = try {
        block()
    } catch (failure: LinkageError) {
        com.ideasdeveloper.bms.server.extensions.ExtensionProblems.report(source.sourceId, part, failure)
        fallback
    }

    fun find(id: String): EventosImportSource? = all.firstOrNull { it.sourceId == id }

    /** Runs the enabled sources one after another, each with an equal share of what is left of [budget]. */
    fun runPending(context: EventosImportJobContext, budget: Duration): Int {
        val sources = enabled(context.tenant, context.companyCode)
        val started = Instant.now()
        var processed = 0
        sources.forEachIndexed { index, source ->
            val remaining = budget.minus(Duration.between(started, Instant.now()))
            if (remaining.isNegative || remaining.isZero) return processed
            val share = remaining.dividedBy((sources.size - index).toLong())
            // A source that keeps failing (e.g. a migration not applied) waits longer each time and is logged once (JobBackoff).
            processed += JobBackoff.imports.run(log, "eventos/${context.companyCode}/${source.sourceId}", "Falló la importación de ${source.sourceId} en ${context.companyCode}") {
                guarded(source, "runPending", 0) { source.runPending(context, share) }
            } ?: 0
        }
        return processed
    }
}

