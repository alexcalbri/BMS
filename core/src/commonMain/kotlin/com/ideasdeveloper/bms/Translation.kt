package com.ideasdeveloper.bms

import kotlinx.serialization.Serializable

/**
 * Contract of the server's translator (TRADUCTOR_SERVIDOR_DISENO.md, Core 0.26.0): the JSON of the /server/translation/... routes.
 * Shared by the server and the app. The provider key never travels back: only [TranslationServerSettingsResponse.keySet] and its hint.
 */
object TranslationIds {
    const val Google = "google"
    const val Claude = "anthropic"
}

@Serializable
data class TranslationServerSettingsResponse(
    // "google" or "anthropic".
    val provider: String,
    // The Claude model (only used with "anthropic").
    val model: String,
    val keySet: Boolean,
    // "…" and the last 4 characters of the key; null without key.
    val keyHint: String? = null,
    // The characters the server pays per month (UTC), split between the companies that use its key.
    val monthlyChars: Long,
    // The daily safety limit of a company with a key of its own.
    val ownDailyChars: Long,
    // Ready | NotConfigured | KeyUnreadable.
    val status: String,
    // False when the server has no BMS_MASTER_KEY: the key cannot be stored.
    val secretsAvailable: Boolean,
)

@Serializable
data class TranslationServerSettingsRequest(
    val provider: String? = null,
    val model: String? = null,
    val monthlyChars: Long? = null,
    val ownDailyChars: Long? = null,
)

@Serializable
data class TranslationKeyRequest(
    val provider: String,
    val apiKey: String,
    // The first key needs it: the masked free text of the records is sent to the provider.
    val acceptDisclosure: Boolean = false,
)

@Serializable
data class TranslationTestResponse(val ok: Boolean, val message: String)

@Serializable
data class TranslationCompanyUsage(
    val code: String,
    val name: String,
    // "share" (an equal part) | "adjusted" (set by an administrator) | "own" (a key of its own: out of the split). Null for a past month: the server does
    // not keep how the split was then, only what was used.
    val mode: String? = null,
    // The quota of the current month (after the split); null for a past month.
    val quotaChars: Long? = null,
    val usedChars: Long,
    val requests: Long,
    // The notice of 80 % already went out this month / the quota was spent this month.
    val warned: Boolean,
    val exhausted: Boolean,
    // The quota an administrator fixed for the company, as saved (before any scaling when the adjusted ones pass the budget); null when it has none and
    // for a past month. What the server adds up when another quota is changed.
    val adjustedChars: Long? = null,
)

@Serializable
data class TranslationUsageResponse(
    // YYYY-MM (UTC).
    val month: String,
    // The budget of the server now; null for a past month.
    val monthlyChars: Long? = null,
    // The total of the server; for an administrator who does not see every company, the sum of theirs.
    val serverUsed: Long,
    val companies: List<TranslationCompanyUsage>,
    // Whether the person may change the quotas: only with every company in scope (the quota of one changes the share of the others).
    val canManageQuotas: Boolean = false,
    // A past month: only what was used (companies inactive today included), without quotas nor modes.
    val past: Boolean = false,
)

// monthlyChars null = back to an equal part.
@Serializable
data class TranslationCompanyRequest(val monthlyChars: Long? = null)
