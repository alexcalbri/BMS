package com.ideasdeveloper.bms.server.viewas

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/**
 * Connections that the database itself keeps read-only (VER_COMO_DISENO.md §3.3), for the code that opens its own connection to a company
 * database instead of taking one from the read-only pool of the modules. Three barriers: pgjdbc's readOnlyMode=always, the session setting
 * default_transaction_read_only=on (so even a statement in autocommit is refused by PostgreSQL), and a wrapper that ignores any request to
 * leave read-only (an ORM asks for a read-write transaction before it starts one, which would send BEGIN READ WRITE).
 */
internal object ViewAsReadOnly {
    private const val Options = "readOnlyMode=always&options=-c%20default_transaction_read_only%3Don"

    /** [jdbcUrl] with the read-only barriers. */
    fun url(jdbcUrl: String): String = jdbcUrl + (if ('?' in jdbcUrl) "&" else "?") + Options

    /** [jdbcUrl] as it must be opened now: read-only while the code runs inside an observation, unchanged otherwise. */
    fun urlForNow(jdbcUrl: String): String = if (ViewAsContext.active) url(jdbcUrl) else jdbcUrl

    /** [connection] as it must be used now: wrapped so it stays read-only while the code runs inside an observation, unchanged otherwise. */
    fun forNow(connection: Connection): Connection = if (ViewAsContext.active) lock(connection) else connection

    /** [connection] read-only for good: `setReadOnly(false)` and `unwrap` are refused or ignored. */
    fun lock(connection: Connection): Connection {
        connection.isReadOnly = true
        return Proxy.newProxyInstance(Connection::class.java.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            when (method.name) {
                "setReadOnly" -> null
                "isReadOnly" -> true
                "unwrap" -> throw SQLException("A read-only connection cannot be unwrapped.")
                "isWrapperFor" -> false
                else -> try {
                    method.invoke(connection, *(args ?: emptyArray()))
                } catch (failure: InvocationTargetException) {
                    throw failure.targetException
                }
            }
        } as Connection
    }

    /** A source whose every connection is [lock]ed. */
    fun dataSource(source: DataSource): DataSource = object : DataSource by source {
        override fun getConnection(): Connection = lock(source.connection)
        override fun getConnection(username: String?, password: String?): Connection = lock(source.getConnection(username, password))
    }
}
