package com.ideasdeveloper.bms.server.assistant

/**
 * The monthly limits of the server key (Core 0.28.2, GLOBAL_AGENT.md "Core 0.28.2"): the server sets ONE monthly total of tokens
 * (`assistant.monthly_tokens.total`, 0 = no cap) and it is split in equal parts among the participants: every active company
 * the server allows, plus the Server mode (code "servidor") as one more. A company with its own cap set by the server
 * (`assistant.company.<code>.monthly_tokens`) keeps it, and it is taken out of the total first:
 *
 *     share = max(0, total - sum of the own caps of the participants) / (participants without an own cap)   (rounded down)
 *
 * An own cap of 0 means "no cap" for that company (as before) and adds 0 to the sum. A share of 0 means nothing is left (the
 * company has reached its limit), never "no cap". Always counted per company (never per module nor per user); the usage with
 * a company's own key counts only with `limitOwnKeyCompanies`, as before.
 */
class AssistantMonthlyLimits(val total: Long, val share: Long?, private val own: Map<String, Long?>) {
    /** The limit of [code] (null = none): its own cap when the server set one (0: none), else the share. */
    fun of(code: String): Long? = if (own[code] != null) own.getValue(code)!!.takeIf { it > 0 } else share

    companion object {
        /**
         * [participants]: each participant's own cap (null: none, it takes the share). [own]: every company's own cap, also of
         * one that does not take part now (not allowed, inactive), so its limit is still its own.
         */
        fun of(total: Long, participants: Map<String, Long?>, own: Map<String, Long?> = participants): AssistantMonthlyLimits {
            if (total <= 0) return AssistantMonthlyLimits(0, null, own)
            val withoutOwn = participants.count { it.value == null }
            val left = (total - participants.values.sumOf { it ?: 0L }).coerceAtLeast(0)
            return AssistantMonthlyLimits(total, if (withoutOwn == 0) left else left / withoutOwn, own)
        }
    }
}
