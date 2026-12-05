package com.ideasdeveloper.bms.server.viewas

import io.ktor.util.AttributeKey
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.asContextElement

/**
 * "This work belongs to a read-only observation" (VER_COMO_DISENO.md §3.3). The guard puts it in the coroutine context of the whole
 * request: every connection the Core opens to a company database while it is active comes from the read-only pool, central connections
 * of modules are refused, and the activity log and the notifications refuse to write. It is one of three barriers; the others are the
 * guard's method rule and the handlers themselves.
 */
object ViewAsContext {
    /** [tokenHash] of the observation and the [companyCode] it is bound to. */
    class Active(val tokenHash: String, val companyCode: String)

    private val current = ThreadLocal<Active?>()

    /** Whether the code running now is serving a read-only observation. */
    val active: Boolean get() = current.get() != null

    fun current(): Active? = current.get()

    /** The coroutine context element the guard installs around the request. */
    fun element(active: Active): ThreadContextElement<Active?> = current.asContextElement(active)

    /** Runs [block] as part of the observation [active] on this thread (tests, and code that moves work to its own threads). */
    fun <T> within(active: Active, block: () -> T): T {
        val before = current.get()
        current.set(active)
        try {
            return block()
        } finally {
            if (before == null) current.remove() else current.set(before)
        }
    }

    /** Runs [block] OUTSIDE any observation on this thread: only for what "ver como" itself must write (closing an observation, its row of the log). */
    internal fun <T> outside(block: () -> T): T {
        val before = current.get() ?: return block()
        current.remove()
        try {
            return block()
        } finally {
            current.set(before)
        }
    }

    /** Refuses to go on while observing: for the few writes that have no connection to refuse them (outbound mail, files). */
    fun requireNotObserving(what: String) {
        check(!active) { "No se puede $what mientras se ve la app como otro usuario." }
    }

    /** While observing, leaves [connection] able only to read (a central read that a screen needs: the names of companies). */
    fun lockReadOnly(connection: java.sql.Connection) {
        if (!active) return
        connection.isReadOnly = true
        connection.autoCommit = false
    }

    /** Wraps [work] so that, when it runs on another thread, it keeps the observation of the thread that wrapped it. */
    fun <T> carry(work: () -> T): () -> T {
        val captured = current.get() ?: return work
        return { within(captured, work) }
    }

    /** The attribute the guard also leaves on the call, for code that has the call at hand. */
    val CallKey = AttributeKey<Active>("bms.viewas.active")
}
