package com.ideasdeveloper.bms.server.texts

import java.time.Duration
import java.time.Instant

/**
 * The turns of the one job `text-intake` of the Core (TRADUCCION_FASES_FINALES.md F-B): a pass a minute, on the lane [RecordTexts.Lane], goes over the active
 * companies one after another with a budget of time for the whole pass ([passBudget]) and at most [companyBudget] for each company. A pass starts with the
 * company where the previous one stopped (or, after a full round, with the one after the first): a few companies with a long queue never hold the others
 * behind them pass after pass. A company with nothing due costs one query ([RecordTexts.runDue]); one whose database cannot be reached rests a few minutes ([rest]).
 */
internal class RecordTextRounds(
    private val passBudget: Duration = PassBudget,
    private val companyBudget: Duration = CompanyBudget,
    private val clock: () -> Instant = Instant::now,
) {
    // The company the next pass starts with (by code, so a company created or removed meanwhile does not shift the turn).
    @Volatile
    private var next: String? = null

    // Code -> until when a company whose database could not be reached is left out of the passes ([rest]).
    private val resting = java.util.concurrent.ConcurrentHashMap<String, Instant>()

    /** The database of [code] could not be reached: the passes leave it out for [RestAfterFailure], so a company that is down does not eat the time of the rest. */
    fun rest(code: String) {
        resting[code] = clock().plus(RestAfterFailure)
    }

    /**
     * One pass over [companies]: [serve] runs for each one in turn, with the instant it must stop at (no request to the provider starts after it). The
     * companies served, in order.
     */
    fun pass(companies: Collection<String>, serve: (code: String, until: Instant) -> Unit): List<String> {
        val started = clock()
        resting.entries.removeIf { (code, until) -> !started.isBefore(until) || code !in companies }
        val sorted = companies.distinct().filterNot { resting.containsKey(it) }.sorted()
        if (sorted.isEmpty()) return emptyList()
        val start = next?.let { code -> sorted.indexOfFirst { it >= code }.takeIf { it >= 0 } } ?: 0
        val end = clock().plus(passBudget)
        val served = ArrayList<String>()
        for (step in sorted.indices) {
            val code = sorted[(start + step) % sorted.size]
            val now = clock()
            if (!now.isBefore(end)) {
                // The time of the pass is over: the next one starts with this company.
                next = code
                return served
            }
            val until = now.plus(companyBudget).let { if (it.isAfter(end)) end else it }
            serve(code, until)
            served += code
        }
        next = sorted[(start + 1) % sorted.size]
        return served
    }

    companion object {
        /** Time of a whole pass (the job runs every minute on its own thread). */
        val PassBudget: Duration = Duration.ofSeconds(45)

        /** Most time one company gets in a pass. */
        val CompanyBudget: Duration = Duration.ofSeconds(15)

        /** How long a company whose database could not be reached stays out of the passes. */
        val RestAfterFailure: Duration = Duration.ofMinutes(5)
    }
}
