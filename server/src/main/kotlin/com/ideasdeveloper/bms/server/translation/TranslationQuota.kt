package com.ideasdeveloper.bms.server.translation

import java.math.BigInteger
import javax.sql.DataSource

/** How the quota of a company comes about: [Share] (an equal part), [Adjusted] (set by an administrator) or [Own] (its own key: out of the split). */
enum class QuotaMode { Share, Adjusted, Own }

data class CompanyQuota(val code: String, val mode: QuotaMode, val monthlyChars: Long)

/** The monthly budget of the server split between the active companies that use the server's key (TRADUCCION_FASES_FINALES.md F-A). */
object TranslationQuota {
    /**
     * Pure. eligible = active - own. When the sum of the adjusted quotas (of the eligible companies) is within [budget], those stay as they are and
     * every other eligible company gets floor((budget - sum) / n); when it is over (only possible when an adjusted company is activated again) the
     * adjusted ones are scaled to floor(a * budget / sum) and the others get 0. A company with its own key gets 0. The remainder of the division is lost.
     */
    fun split(budget: Long, active: List<String>, own: Set<String>, adjusted: Map<String, Long>): Map<String, CompanyQuota> {
        val eligible = active.filter { it !in own }
        val set = eligible.filter { it in adjusted }
        val plain = eligible.filter { it !in adjusted }
        val sum = set.sumOf { adjusted.getValue(it) }
        return buildMap {
            active.filter { it in own }.forEach { put(it, CompanyQuota(it, QuotaMode.Own, 0)) }
            if (sum <= budget) {
                set.forEach { put(it, CompanyQuota(it, QuotaMode.Adjusted, adjusted.getValue(it))) }
                val part = if (plain.isEmpty()) 0L else (budget - sum) / plain.size
                plain.forEach { put(it, CompanyQuota(it, QuotaMode.Share, part)) }
            } else {
                val total = BigInteger.valueOf(sum)
                set.forEach {
                    val scaled = BigInteger.valueOf(adjusted.getValue(it)).multiply(BigInteger.valueOf(budget)).divide(total).toLong()
                    put(it, CompanyQuota(it, QuotaMode.Adjusted, scaled))
                }
                plain.forEach { put(it, CompanyQuota(it, QuotaMode.Share, 0)) }
            }
        }
    }
}

/**
 * The split, read from the settings and the active companies and cached for [CacheMillis]: creating, deactivating or reactivating a company
 * recalculates it by itself. The company of the server does not take part (quota 0).
 */
class TranslationQuotas(
    private val config: ServerTranslationConfig,
    private val central: DataSource,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Snapshot(val at: Long, val quotas: Map<String, CompanyQuota>)

    @Volatile
    private var snapshot: Snapshot? = null

    init {
        config.onChange(::invalidate)
    }

    fun all(): Map<String, CompanyQuota> {
        snapshot?.takeIf { clock() - it.at < CacheMillis }?.let { return it.quotas }
        val quotas = TranslationQuota.split(config.budget(), activeCompanies(), config.ownKeyCompanies(), config.adjustments())
        snapshot = Snapshot(clock(), quotas)
        return quotas
    }

    // When the split was last recalculated because a company was missing from it.
    // Null until the first time: a subtraction from Long.MIN_VALUE would overflow and never let it recalculate.
    @Volatile
    private var missingAt: Long? = null

    /**
     * The monthly characters of [code]; 0 for an unknown company or the one of the server. A company missing from the cached split recalculates it, at most once
     * every [CacheMillis] whatever the codes asked (the company of the server, always missing, never makes it recalculate more often than the cache itself);
     * creating, activating or deactivating a company drops the cache at once ([invalidate]), so a new company does not wait for it.
     */
    fun quota(code: String): Long {
        all()[code]?.let { return it.monthlyChars }
        val now = clock()
        if (missingAt?.let { now - it < CacheMillis } == true) return 0L
        missingAt = now
        invalidate()
        return all()[code]?.monthlyChars ?: 0L
    }

    fun invalidate() {
        snapshot = null
    }

    /** Codes of the companies that may use the translator: active and not the one of the server. */
    fun activeCompanies(): List<String> = central.connection.use { connection ->
        connection.prepareStatement("SELECT code FROM companies WHERE is_active AND NOT is_server_workspace ORDER BY code").use { query ->
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    companion object {
        const val CacheMillis = 30_000L
    }
}
