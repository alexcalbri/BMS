package com.ideasdeveloper.bms.server.auth.application

import com.ideasdeveloper.bms.server.auth.infrastructure.database.TenantDatabaseConfig
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap

/**
 * Which companies of the owner group are offered to the business owner of a company (the list of the switcher, the
 * sidebar and the home summaries, read on almost every page): those whose active business owner is the same account
 * ([OwnerAccountMatch]). Each answer, "no" and "could not be read" included, is kept [ttlMillis] per origin company,
 * owner role and target, so a company that is down does not slow every request; it is read with short time limits on
 * a connection of its own (never the pool of the company, whose creation would hold the scopes of every company).
 * [forget] drops everything (a password of a business owner changed). Only the list offered may be up to [ttlMillis]
 * old: CompanySwitcher.switchCompany checks again, with authority and without this cache, before opening anything.
 */
internal class OwnerSwitchTargets(
    private val connect: (TenantDatabaseConfig) -> Connection,
    private val ttlMillis: Long = 30_000,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Answer(val allowed: Boolean, val at: Long)
    private val answers = ConcurrentHashMap<String, Answer>()

    /**
     * The codes of [targets] (code to its tenant configuration; null: it has none) whose owner is the same account as
     * [ownerRole], the owner of [originCode]; [origin] reads the origin's owner, only when an answer is missing.
     */
    fun allowed(originCode: String, ownerRole: String, targets: List<Pair<String, TenantDatabaseConfig?>>, origin: () -> OwnerAccountMatch.OwnerAccount?): Set<String> {
        val now = clock()
        if (answers.size > MaxAnswers) answers.entries.removeIf { now - it.value.at >= ttlMillis }
        val originAccount by lazy { runCatching { origin() }.getOrNull()?.takeIf { it.role == ownerRole } }
        return targets.filter { (code, config) ->
            val key = "$originCode/$ownerRole/$code"
            answers[key]?.takeIf { now - it.at < ttlMillis }?.let { return@filter it.allowed }
            val account = originAccount
            val allowed = account != null && config != null && runCatching {
                connect(config).use { connection -> OwnerAccountMatch.ownerAccount(connection) }?.let { OwnerAccountMatch.sameAccount(account, it) } == true
            }.getOrDefault(false)
            // Without the origin's owner nothing is kept: it is the caller's own company and is read again next time.
            if (account != null) answers[key] = Answer(allowed, now)
            allowed
        }.map { it.first }.toSet()
    }

    /** Forgets every answer: a business owner's password or account changed. */
    fun forget() = answers.clear()

    private companion object {
        const val MaxAnswers = 10_000
    }
}
