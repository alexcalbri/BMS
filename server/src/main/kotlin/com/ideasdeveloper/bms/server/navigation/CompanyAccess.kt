package com.ideasdeveloper.bms.server.navigation

import com.ideasdeveloper.bms.server.modules.UserModuleAccess
import java.sql.Connection

/**
 * What the caller may do in one company and the ONE pooled connection of that company, which the access and all its modules reuse
 * (one request never holds more than one connection per company; the pools are small, TenantPools).
 *
 * The coroutine that reads a company may give up on a module (its time ran out) while the thread of that module is still on the
 * connection. That connection goes back to the pool only when its thread ends, and the next module goes on with another one
 * ([reopen]), so a slow module never lends its connection to the next one nor keeps the others from being read.
 */
class CompanyAccess(val user: UserModuleAccess, connection: Connection, private val reopen: () -> Connection?) : AutoCloseable {
    private class Lease(val connection: Connection) {
        var busy = false
        var abandoned = false
    }

    private val lock = Any()
    private var current = Lease(connection)
    private var closed = false

    /**
     * Runs [block] with the connection inside a transaction of its own whose statements the database cancels after [statementMillis]
     * (SET LOCAL: it ends with the transaction, so it can never stay on the connection), and leaves the connection as it was found.
     */
    fun <T> read(statementMillis: Long, block: (Connection) -> T): T {
        val lease = synchronized(lock) {
            check(!closed) { "La empresa ya se cerro." }
            if (current.busy) {
                current.abandoned = true
                current = Lease(reopen() ?: error("Sin conexion a la empresa."))
            }
            current.also { it.busy = true }
        }
        val connection = lease.connection
        try {
            val autoCommit = connection.autoCommit
            connection.autoCommit = false
            try {
                connection.createStatement().use { it.execute("SET LOCAL statement_timeout = $statementMillis") }
                val result = block(connection)
                connection.commit()
                return result
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally {
                runCatching { connection.autoCommit = autoCommit }
            }
        } finally {
            val release = synchronized(lock) {
                lease.busy = false
                lease.abandoned || (closed && lease === current)
            }
            if (release) runCatching { connection.close() }
        }
    }

    override fun close() {
        val release = synchronized(lock) {
            closed = true
            current.takeIf { !it.busy }
        }
        release?.let { runCatching { it.connection.close() } }
    }

    companion object {
        /** The access [read] says over [connection], which is closed when there is none or reading it fails. */
        fun of(connection: Connection, reopen: () -> Connection?, read: () -> UserModuleAccess?): CompanyAccess? {
            try {
                val user = read()
                if (user == null) {
                    connection.close()
                    return null
                }
                return CompanyAccess(user, connection, reopen)
            } catch (failure: Throwable) {
                runCatching { connection.close() }
                throw failure
            }
        }
    }
}

/**
 * Where the thread that opens a company leaves its [CompanyAccess], so that a coroutine that gave up waiting (time ran out) still closes it:
 * an access that arrives after [close] is closed at once instead of keeping a connection of the pool for nobody.
 */
class CompanyAccessSlot : AutoCloseable {
    private var held: CompanyAccess? = null
    private var closed = false

    fun offer(access: CompanyAccess): CompanyAccess? = synchronized(this) {
        if (closed) {
            access.close()
            null
        } else {
            held = access
            access
        }
    }

    override fun close() {
        val access = synchronized(this) {
            closed = true
            held.also { held = null }
        }
        access?.close()
    }
}

/**
 * One request at a time per session for the answers that read many companies (the sidebar and the summaries with «Todas»): each of them
 * takes a connection of every company, and the pool of a company is small. [enter] says false when the session already has one running.
 */
class SessionGate {
    private val running = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun enter(key: String): Boolean = running.add(key)

    fun leave(key: String) {
        running.remove(key)
    }
}
