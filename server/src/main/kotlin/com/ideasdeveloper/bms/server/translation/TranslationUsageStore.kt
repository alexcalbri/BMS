package com.ideasdeveloper.bms.server.translation

import java.sql.Connection
import java.time.LocalDate
import javax.sql.DataSource

/** The threshold a reservation crossed: the company used 80 % of its quota this month, or spent it all. */
enum class QuotaThreshold { Warn80, Exhausted }

/**
 * The answer of [ServerTranslationUsage.reserve]: [reserved] says whether the characters were reserved; [crossed] is the threshold this very call
 * crossed (once per company, month and threshold); [used] is the company's use after the call; [serverFull] means the budget of the server is spent.
 */
data class Reservation(val reserved: Boolean, val crossed: QuotaThreshold? = null, val used: Long = 0, val serverFull: Boolean = false)

/** One row of the consumption the server paid: [companyCode] "" is the total of the server that month. */
data class ServerUsageRow(
    val month: LocalDate, val companyCode: String, val characters: Long, val requests: Long, val warned: Boolean, val exhausted: Boolean,
)

/**
 * What the server pays to the provider, per month (UTC) and company, and in total (control V022, server_translation_usage). Only the key of the
 * server counts here: a company with a key of its own pays its own. No text of clients is ever stored.
 */
object ServerTranslationUsage {
    const val Total = ""

    /** The first day of the month of [day]. */
    fun monthOf(day: LocalDate): LocalDate = day.withDayOfMonth(1)

    /**
     * Reserves [characters] of [month] for [code] against the quota of the company and the budget of the server, BEFORE the request (one that fails
     * still counts). In one transaction and always in this order (the total, then the company: no deadlocks); the conditional UPDATEs make two runs
     * at once queue, so neither limit is ever passed. The notice marks are set by `UPDATE ... WHERE NOT notified ... RETURNING`: each threshold
     * comes out once per company and month, and they are not reset when a quota changes.
     */
    fun reserve(central: DataSource, month: LocalDate, code: String, characters: Long, quota: Long, budget: Long): Reservation {
        require(characters >= 0) { "characters must not be negative" }
        require(code.isNotEmpty()) { "a company is required" }
        val first = monthOf(month)
        return central.connection.use { connection ->
            connection.autoCommit = false
            try {
                listOf(Total, code).forEach { each -> ensure(connection, first, each) }
                val total = connection.prepareStatement(
                    "UPDATE server_translation_usage SET characters = characters + ?, requests = requests + 1 " +
                        "WHERE month = ? AND company_code = '' AND characters + ? <= ?"
                ).use { update ->
                    update.setLong(1, characters)
                    update.setObject(2, first)
                    update.setLong(3, characters)
                    update.setLong(4, budget)
                    update.executeUpdate() == 1
                }
                if (!total) {
                    connection.rollback()
                    return@use Reservation(false, serverFull = true)
                }
                val used = connection.prepareStatement(
                    "UPDATE server_translation_usage SET characters = characters + ?, requests = requests + 1 " +
                        "WHERE month = ? AND company_code = ? AND characters + ? <= ? RETURNING characters"
                ).use { update ->
                    update.setLong(1, characters)
                    update.setObject(2, first)
                    update.setString(3, code)
                    update.setLong(4, characters)
                    update.setLong(5, quota)
                    update.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
                }
                if (used == null) {
                    connection.rollback()
                    // The company is out of quota: the "exhausted" notice goes out once, and in its own transaction.
                    ensure(connection, first, code)
                    val spent = mark(connection, first, code, "notified_100", "")
                    connection.commit()
                    return@use Reservation(false, if (spent != null) QuotaThreshold.Exhausted else null, spent ?: 0L)
                }
                val warned = mark(connection, first, code, "notified_80", "AND ? > 0 AND characters * 5 >= ? * 4", quota, quota)
                connection.commit()
                return@use Reservation(true, if (warned != null) QuotaThreshold.Warn80 else null, used)
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally {
                runCatching { connection.autoCommit = true }
            }
        }
    }

    // Sets a notice mark once: the characters of the company when this call set it, null when it was set before or the condition does not hold.
    private fun mark(connection: Connection, month: LocalDate, code: String, column: String, condition: String, vararg params: Long): Long? =
        connection.prepareStatement(
            "UPDATE server_translation_usage SET $column = TRUE WHERE month = ? AND company_code = ? AND NOT $column $condition RETURNING characters"
        ).use { update ->
            update.setObject(1, month)
            update.setString(2, code)
            params.forEachIndexed { index, value -> update.setLong(3 + index, value) }
            update.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
        }

    /** Counts [characters] (one request) in the total of the server of the month of [day], without any limit: a test of the key by a server person. */
    fun count(central: DataSource, day: LocalDate, characters: Long) {
        val first = monthOf(day)
        central.connection.use { connection ->
            ensure(connection, first, Total)
            connection.prepareStatement(
                "UPDATE server_translation_usage SET characters = characters + ?, requests = requests + 1 WHERE month = ? AND company_code = ''"
            ).use { update ->
                update.setLong(1, characters)
                update.setObject(2, first)
                update.executeUpdate()
            }
        }
    }

    /** Gives back a reservation that was never sent. */
    fun release(central: DataSource, month: LocalDate, code: String, characters: Long) {
        val first = monthOf(month)
        central.connection.use { connection ->
            connection.autoCommit = false
            try {
                listOf(Total, code).forEach { each ->
                    connection.prepareStatement(
                        "UPDATE server_translation_usage SET characters = GREATEST(characters - ?, 0), requests = GREATEST(requests - 1, 0) WHERE month = ? AND company_code = ?"
                    ).use { update ->
                        update.setLong(1, characters)
                        update.setObject(2, first)
                        update.setString(3, each)
                        update.executeUpdate()
                    }
                }
                connection.commit()
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally {
                runCatching { connection.autoCommit = true }
            }
        }
    }

    /** Characters [code] used of [month] ([Total] for the server). */
    fun used(central: DataSource, month: LocalDate, code: String): Long = central.connection.use { connection ->
        connection.prepareStatement("SELECT characters FROM server_translation_usage WHERE month = ? AND company_code = ?").use { query ->
            query.setObject(1, monthOf(month))
            query.setString(2, code)
            query.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else 0L }
        }
    }

    /** Characters the server paid in total in [month]. */
    fun serverTotal(central: DataSource, month: LocalDate): Long = used(central, month, Total)

    /** The rows of [month], the total row ([Total]) among them. */
    fun read(central: DataSource, month: LocalDate): List<ServerUsageRow> = central.connection.use { connection ->
        connection.prepareStatement(
            "SELECT month, company_code, characters, requests, notified_80, notified_100 FROM server_translation_usage WHERE month = ? ORDER BY company_code"
        ).use { query ->
            query.setObject(1, monthOf(month))
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(ServerUsageRow(rows.getObject(1, LocalDate::class.java), rows.getString(2), rows.getLong(3), rows.getLong(4), rows.getBoolean(5), rows.getBoolean(6)))
                    }
                }
            }
        }
    }

    /** Deletes the months before [before]; the number of rows deleted. */
    fun purge(central: DataSource, before: LocalDate): Int = central.connection.use { connection ->
        connection.prepareStatement("DELETE FROM server_translation_usage WHERE month < ?").use { delete ->
            delete.setObject(1, monthOf(before))
            delete.executeUpdate()
        }
    }

    private fun ensure(connection: Connection, month: LocalDate, code: String) {
        connection.prepareStatement("INSERT INTO server_translation_usage (month, company_code) VALUES (?, ?) ON CONFLICT DO NOTHING").use { insert ->
            insert.setObject(1, month)
            insert.setString(2, code)
            insert.executeUpdate()
        }
    }
}
