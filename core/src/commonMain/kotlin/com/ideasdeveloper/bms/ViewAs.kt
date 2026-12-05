package com.ideasdeveloper.bms

import kotlinx.serialization.Serializable

/**
 * Contract of "ver como otro usuario" (Core 0.21.0, VER_COMO_DISENO.md): a read-only session that shows a company's user the app exactly as
 * another user of the same company sees it, to find out why something is missing or is there too much. Shared by the server and the app.
 */
object ViewAsIds {
    /** Company permission: see the app as a user who holds fewer permissions than the person who asks. High risk. */
    const val Permission = "empresa.users.view_as"

    /** Company permissions the screens flag as high risk (the server sends risk = "high" with them). */
    val HighRiskPermissions: Set<String> = setOf(Permission)

    /** An observation never lasts longer than this, nor than the session it was opened from. */
    const val MaxMinutes = 30

    // Error codes ({"code", "message"}); every refusal of the start uses VIEW_AS_NOT_ALLOWED so the answer never says why a user cannot be seen.
    const val NotAllowed = "VIEW_AS_NOT_ALLOWED"
    const val PermissionRequired = "VIEW_AS_PERMISSION_REQUIRED"
    const val Nested = "VIEW_AS_NESTED"
    /** Any request that is not a read (403): nothing is written while observing. */
    const val ReadOnly = "VIEW_AS_READ_ONLY"
    /** A read that is not offered while observing (403): files, exports, the assistant, agents, two-step verification. */
    const val Unavailable = "VIEW_AS_UNAVAILABLE"
    /** The observation ended (401): expired, exited, or a condition changed (the session it came from, the permission, the observed user). */
    const val Ended = "VIEW_AS_ENDED"
    /** The company of the request is not the one of the observation (403). */
    const val CompanyMismatch = "VIEW_AS_COMPANY_MISMATCH"
    const val TwoFactorReauthRequired = "TWO_FACTOR_REAUTH_REQUIRED"
}

/** What the app shows in its permanent banner: who looks, as whom, since when and for how long. */
@Serializable
data class ViewAsInfo(
    val viewerName: String,
    val targetUserId: String,
    val targetName: String,
    val startedAt: String,
    val expiresInSeconds: Long,
    val readOnly: Boolean = true,
)

/** A user the caller may see the app as. */
@Serializable
data class ViewAsTarget(val userId: String, val name: String, val username: String)

@Serializable
data class ViewAsTargetsResponse(val targets: List<ViewAsTarget>, val maxMinutes: Int = ViewAsIds.MaxMinutes)

@Serializable
data class ViewAsRequest(val userId: String)

/** GET /companies/me/view-as: [active] is true only with the token of an observation, which then also carries [viewAs]. */
@Serializable
data class ViewAsStatus(val active: Boolean, val viewAs: ViewAsInfo? = null)
