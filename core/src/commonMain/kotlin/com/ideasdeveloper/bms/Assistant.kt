package com.ideasdeveloper.bms

import kotlinx.serialization.Serializable

/**
 * Contract of the in-app assistant (GLOBAL_AGENT.md, "Contract", Core 0.14.0): permission ids, reason and event codes
 * and the JSON of the /companies/me/assistant/... and /server/assistant/... routes. Shared by the server and the app.
 */
object AssistantIds {
    // Every active user of a company sees and uses the assistant (Core 0.27.0); its tools are the ones their permissions allow.
    // Server administrator permission: the server's assistant settings, key, allowance and usage.
    const val ManagePermission = "server.assistant.manage"
    // Server administrator permission: use the assistant in the server workspace (audit tools) and in the companies the
    // administrator may enter. The server owner always may. Not high risk.
    const val ServerUsePermission = "server.assistant.use"

    // Why the assistant is not available (AssistantStatusResponse.reason), in the order they are checked.
    const val ReasonServerDisabled = "SERVER_DISABLED"
    const val ReasonCompanyNotAllowed = "COMPANY_NOT_ALLOWED"
    // The business owner (or a server person) turned the company's switch off; it is on by default (Core 0.27.0).
    const val ReasonCompanyDisabled = "COMPANY_DISABLED"
    const val ReasonNoApiKey = "NO_API_KEY"
    const val ReasonSecretsUnavailable = "SECRETS_UNAVAILABLE"
    const val ReasonPermissionRequired = "PERMISSION_REQUIRED"
    const val ReasonLimitReached = "LIMIT_REACHED"

    // SSE event names.
    const val EventTurnStarted = "turn_started"
    const val EventTextDelta = "text_delta"
    const val EventToolStarted = "tool_started"
    const val EventToolFinished = "tool_finished"
    const val EventConfirmationRequired = "confirmation_required"
    const val EventUsage = "usage"
    const val EventNotice = "notice"
    const val EventError = "error"
    const val EventDone = "done"

    // Models the server owner may choose (the first is the default) and efforts.
    val Models: List<String> = listOf("claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5")
    val Efforts: List<String> = listOf("low", "medium", "high", "xhigh", "max")
    const val DefaultModel = "claude-opus-5-5"
    const val DefaultEffort = "medium"
}

@Serializable
data class AssistantStatusResponse(
    // Show the assistant entry (the business owner always sees it, to configure it).
    val visible: Boolean,
    // The user may send a message now.
    val available: Boolean,
    val reason: String? = null,
    val message: String? = null,
    // This session may change the assistant switch of this place (business owner, server person behind a switcher session
    // with the right, server owner / administrator with server.assistant.manage in Server mode).
    val canManage: Boolean = false,
    // The Server mode of a server person (X-Company-Code "servidor"; no company since Core 0.27.0): its switch is the server's.
    val workspace: Boolean = false,
    // The person behind the session is the server owner or an administrator.
    val serverPerson: Boolean = false,
    // Who can turn it on, when canManage is false and someone else can fix the reason.
    val manageHint: String? = null,
    val model: String? = null,
    // "company" | "server" | null
    val keySource: String? = null,
    val monthlyLimitTokens: Long? = null,
    val monthUsedTokens: Long = 0,
    val limitApplies: Boolean = true,
    val confirmationHours: Int = 24,
    val maxMessageChars: Int = 20_000,
    val disclosure: String = "",
)

@Serializable
data class AssistantConversationResponse(
    val id: String,
    val title: String,
    val createdAt: String,
    val updatedAt: String,
    val archived: Boolean,
    // idle | running | awaiting_confirmation
    val state: String,
    val pendingConfirmations: Int = 0,
)

/**
 * GET /companies/me/assistant/attention: what waits for the caller (own conversations only), cheap enough to poll every
 * 15-30 s. [conversationIds]: up to 20, the ones with a pending confirmation first.
 */
@Serializable
data class AssistantAttentionResponse(
    val pendingConfirmations: Int = 0,
    val unseenFinished: Int = 0,
    val conversationIds: List<String> = emptyList(),
)

@Serializable
data class AssistantConversationListResponse(val conversations: List<AssistantConversationResponse>, val nextBefore: String? = null)

@Serializable
data class AssistantCreateConversationRequest(val title: String? = null)

@Serializable
data class AssistantUpdateConversationRequest(val title: String? = null, val archived: Boolean? = null)

@Serializable
data class AssistantSendMessageRequest(val text: String)

@Serializable
data class AssistantDecisionRequest(
    // "approve" | "reject"
    val decision: String,
)

@Serializable
data class AssistantToolView(
    val toolUseId: String,
    val name: String,
    val label: String,
    // ok | error | rejected | expired | pending | not_run | unknown
    val status: String,
)

@Serializable
data class AssistantItem(
    val id: String,
    // user | assistant | notice
    val role: String,
    // text | tool | notice
    val kind: String,
    val text: String? = null,
    val tool: AssistantToolView? = null,
    val code: String? = null,
    val createdAt: String,
)

/**
 * One row of a confirmation card, shown in full (never cut). [hiddenCharacters]: the label or value had characters that
 * hide or reorder text (bidi, zero-width, control); they are written as [U+XXXX] and the app must say so.
 */
@Serializable
data class AssistantSummaryRow(
    val label: String,
    val value: String,
    val hiddenCharacters: Boolean = false,
    // Core 0.28.2: a row the server itself adds ("target": the target company; "unmentioned": the warning that the user never
    // named it), never one a tool or the model writes. Null for every other row; optional for older apps.
    val kind: String? = null,
)

/** An open confirmation: the `confirmation_required` event and the `pending` list of a conversation. */
@Serializable
data class AssistantConfirmation(
    val confirmationId: String,
    val toolUseId: String,
    val name: String,
    val label: String,
    val module: String,
    val destructive: Boolean,
    // Every argument as the model sent it, in full.
    val summary: List<AssistantSummaryRow>,
    val expiresAt: String,
    // The call sends something out of the company (an email, a WhatsApp message...): "envia un mensaje fuera de la empresa".
    val outbound: Boolean = false,
    // What the module resolved: the recipient's name and address, the final text, the record's name instead of its id.
    val preview: List<AssistantSummaryRow> = emptyList(),
    // Why the module could not resolve the preview (the call may still be approved or rejected).
    val previewError: String? = null,
    // Core 0.28.0: the code of the other company the call acts in (acting_company), null for the place's own. Optional for older apps.
    // Since Core 0.28.2 only when the call really acts outside the place (never the own company; "servidor" in Server mode is another one).
    val targetCompany: String? = null,
    // Core 0.28.2: the name of [targetCompany] when the person reaches it, and whether the user never named that company in the
    // conversation (the app shows its own warning). Optional for older apps.
    val targetCompanyName: String? = null,
    val unmentioned: Boolean = false,
)

@Serializable
data class AssistantConversationDetailResponse(
    val conversation: AssistantConversationResponse,
    val items: List<AssistantItem>,
    val pending: List<AssistantConfirmation>,
)

@Serializable
data class AssistantCompanySettingsResponse(
    // The company's switch: on by default (Core 0.27.0), the business owner may turn it off.
    val enabled: Boolean,
    val serverEnabled: Boolean,
    val companyAllowed: Boolean,
    val ownKeySet: Boolean,
    val ownKeyHint: String? = null,
    val serverKeySet: Boolean,
    val monthlyLimitTokens: Long? = null,
    val limitAppliesToOwnKey: Boolean,
    val model: String,
    val retentionDays: Int,
    val disclosure: String,
)

@Serializable
data class AssistantCompanySettingsRequest(
    val enabled: Boolean? = null,
    // Only the company's own key needs it (Core 0.27.0): once accepted it is recorded and not asked again.
    val acceptDisclosure: Boolean? = null,
    val apiKey: String? = null,
    val removeApiKey: Boolean? = null,
)

@Serializable
data class AssistantUserUsage(
    val userId: String,
    val name: String,
    val requests: Long,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadInputTokens: Long,
    val cacheCreationInputTokens: Long,
    val countedTokens: Long,
    val keySource: String,
)

@Serializable
data class AssistantDayUsage(val day: String, val countedTokens: Long, val requests: Long)

@Serializable
data class AssistantCompanyUsageResponse(
    val month: String,
    val monthlyLimitTokens: Long? = null,
    val usedTokens: Long,
    val users: List<AssistantUserUsage>,
    val days: List<AssistantDayUsage>,
)

@Serializable
data class AssistantServerSettingsResponse(
    val enabled: Boolean,
    val keySet: Boolean,
    val keyHint: String? = null,
    val model: String,
    val models: List<String> = AssistantIds.Models,
    val effort: String,
    val efforts: List<String> = AssistantIds.Efforts,
    // Older apps (before 0.22.1) read it as the per-company default: since Core 0.28.2 it is the equal share now (0 = no
    // cap; 1 when the share is 0, so they show a limit reached and not "no cap").
    val defaultMonthlyTokens: Long,
    val limitOwnKeyCompanies: Boolean,
    val retentionDays: Int,
    val secretsAvailable: Boolean,
    val disclosure: String,
    // Core 0.28.2: the monthly total of the server key (0 = no cap), split in equal parts among the companies without an own
    // cap and the Server mode; [monthlyShareTokens] is that part now (null = no cap).
    val monthlyTotalTokens: Long = 0,
    val monthlyShareTokens: Long? = null,
)

@Serializable
data class AssistantServerSettingsRequest(
    val enabled: Boolean? = null,
    val acceptDisclosure: Boolean? = null,
    val model: String? = null,
    val effort: String? = null,
    // Older apps only (before 0.22.1), the per-company default: a Core 0.28.2 server ignores it (only monthlyTotalTokens
    // changes the total); a 0.28.1 server still reads it.
    val defaultMonthlyTokens: Long? = null,
    val limitOwnKeyCompanies: Boolean? = null,
    val retentionDays: Int? = null,
    // Core 0.28.2: the monthly total of the server key (0 = no cap).
    val monthlyTotalTokens: Long? = null,
)

@Serializable
data class AssistantKeyRequest(val apiKey: String)

@Serializable
data class AssistantServerCompany(
    val code: String,
    val name: String,
    val allowed: Boolean,
    val monthlyTokens: Long? = null,
    val effectiveMonthlyTokens: Long? = null,
    // The company's own switch; [enabled] is the same value under its older name (0.14.0 apps), [companyEnabled] the current one.
    val enabled: Boolean,
    val companyEnabled: Boolean = enabled,
    val ownKeySet: Boolean,
    val monthUsedTokens: Long,
    // The Server mode's own row (code "servidor"; server owner only, even without a server company): its switch is the server one.
    val serverWorkspace: Boolean = false,
)

@Serializable
data class AssistantServerCompaniesResponse(val companies: List<AssistantServerCompany>)

@Serializable
data class AssistantCompanyAllowanceRequest(
    // With allowed present the allowance is replaced (monthlyTokens null clears the override); without it, untouched.
    val allowed: Boolean? = null,
    val monthlyTokens: Long? = null,
    // The company's own assistant switch, set by the server person (on by default since Core 0.27.0).
    // [companyEnabled] is the current name; [enabled] is accepted as the same thing when companyEnabled is absent.
    val companyEnabled: Boolean? = null,
    val enabled: Boolean? = null,
)

@Serializable
data class AssistantServerCompanyUsage(
    val code: String,
    val name: String,
    val requests: Long,
    val countedTokens: Long,
    val serverKeyTokens: Long,
    val ownKeyTokens: Long,
)

@Serializable
data class AssistantServerUsageResponse(val month: String, val companies: List<AssistantServerCompanyUsage>)
