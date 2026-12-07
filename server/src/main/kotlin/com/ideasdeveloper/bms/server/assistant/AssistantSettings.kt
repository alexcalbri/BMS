package com.ideasdeveloper.bms.server.assistant

import com.ideasdeveloper.bms.AssistantIds
import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.activity.ActivityLog
import com.ideasdeveloper.bms.server.activity.CoreActivity
import com.ideasdeveloper.bms.server.admins.AuditActor
import com.ideasdeveloper.bms.server.company.application.ProvisioningAudit
import com.ideasdeveloper.bms.server.company.application.auditDetails
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.security.SecretBox
import java.sql.Connection
import javax.sql.DataSource

/** A settings request that cannot be applied; [code] is the API error code, [message] for people. */
class AssistantSettingsException(val code: String, message: String, val status: Int = 400) : Exception(message)

/** The server owner's settings (server_settings, no migration; GLOBAL_AGENT.md "Storage"). */
data class AssistantServerSettings(
    val enabled: Boolean = false,
    val model: String = AssistantIds.DefaultModel,
    val effort: String = AssistantIds.DefaultEffort,
    // The monthly total of the server key, split among the companies (AssistantMonthlyLimits, Core 0.28.2); 0 = no cap.
    val monthlyTotalTokens: Long = 0,
    // The limit also applies to companies that use their own key.
    val limitOwnKeyCompanies: Boolean = false,
    val retentionDays: Int = DefaultRetentionDays,
    val keySet: Boolean = false,
    val keyHint: String? = null,
) {
    companion object {
        // The per-company default before Core 0.28.2 (when none was saved): the total starts as this times the participants.
        const val LegacyMonthlyTokens = 2_000_000L
        const val DefaultRetentionDays = 90
    }
}

/** What the server says about one company: allowed (default yes) and its own monthly limit (null = its share of the total). */
data class AssistantAllowance(val allowed: Boolean = true, val monthlyTokens: Long? = null)

/** The disclosure every settings screen shows before enabling (GLOBAL_AGENT.md §5). */
fun assistantDisclosure(): String = tr("Los datos que el asistente consulte se envían a Anthropic para generar la respuesta.")

/**
 * The disclosure accepted when the server owner (or an administrator) enables the assistant at server level: the common one
 * plus what only the server workspace adds (the audit and the activity of the companies the person may see).
 */
fun serverAssistantDisclosure(): String =
    assistantDisclosure() + " " + tr("El asistente del espacio del servidor puede leer la auditoría y la actividad de las empresas que la persona puede ver.")

/** Checks an API key's shape (never its value against anything) and builds the hint shown instead of it. */
object AssistantKeys {
    private val pattern = Regex("^sk-ant-[A-Za-z0-9_-]{16,300}$")

    fun validate(value: String): String {
        val key = value.trim()
        if (!pattern.matches(key)) throw AssistantSettingsException("API_KEY_INVALID", tr("La clave de API no tiene el formato de una clave de Anthropic (sk-ant-...)."))
        return key
    }

    fun hint(key: String): String = "sk-ant-…" + key.takeLast(4)
}

/**
 * Server-level settings in the control database's server_settings. The API key is sealed with BMS_MASTER_KEY and the
 * control database's data key (SecretBox on the central connection) and only its hint is ever returned. Every change
 * is audited in provisioning_audit_log in the same transaction, never with the key.
 */
class AssistantServerConfig(private val central: DataSource, private val secrets: SecretBox) {
    val secretsAvailable: Boolean get() = secrets.available

    private fun values(connection: Connection): Map<String, String> =
        connection.prepareStatement("SELECT setting_key, setting_value FROM server_settings WHERE setting_key LIKE 'assistant.%'").use { query ->
            query.executeQuery().use { rows -> buildMap { while (rows.next()) put(rows.getString(1), rows.getString(2)) } }
        }

    fun read(): AssistantServerSettings = central.connection.use { connection -> settings(converted(connection, values(connection))) }

    // The codes of the active companies (never the server company: its staff share the Server mode's entry "servidor").
    private fun activeCompanies(connection: Connection): List<String> =
        connection.prepareStatement("SELECT code FROM companies WHERE is_active AND NOT is_server_workspace").use { query ->
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }

    // Who shares the total: the active companies the server allows, and the Server mode as one more.
    private fun participants(values: Map<String, String>, companies: List<String>): Map<String, Long?> =
        (companies + com.ideasdeveloper.bms.server.platform.ServerWorkspace.Code).map { it to allowance(values, it) }
            .filter { it.second.allowed }.associate { (code, allowance) -> code to allowance.monthlyTokens }

    /**
     * Core 0.28.2: the per-company default (`assistant.monthly_tokens.default`) becomes the monthly TOTAL the first time the
     * settings are read, so every company keeps what it had: that value (or the old default, 2,000,000, when none was saved)
     * times the participants without an own cap, plus the own caps (exact arithmetic, at most [MaxMonthlyTokens]); 0 stays 0
     * (no cap). Once: under a transaction lock, inserted only if no total exists (a saved total is never overwritten), and
     * the old key deleted and the conversion audited as the system only by whoever inserted it. Going back to Core 0.28.1
     * afterwards finds no per-company default (it uses its own built-in one).
     */
    private fun converted(connection: Connection, values: Map<String, String>): Map<String, String> {
        if (Total in values) return values
        if (connection.autoCommit) transaction(connection, ::convert) else convert(connection)
        return values(connection)
    }

    private fun convert(connection: Connection) {
        connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))").use { lock ->
            lock.setString(1, "server-settings/$Total")
            lock.execute()
        }
        val values = values(connection)
        if (Total in values) return
        val legacy = values[DefaultLimit]?.toLongOrNull()?.takeIf { it >= 0 } ?: AssistantServerSettings.LegacyMonthlyTokens
        val total = totalOf(legacy, participants(values, activeCompanies(connection)).values)
        val inserted = connection.prepareStatement(
            "INSERT INTO server_settings (setting_key, setting_value, updated_at) VALUES (?, ?, CURRENT_TIMESTAMP) ON CONFLICT (setting_key) DO NOTHING",
        ).use { insert ->
            insert.setString(1, Total)
            insert.setString(2, total.toString())
            insert.executeUpdate()
        }
        if (inserted == 0) return
        delete(connection, DefaultLimit)
        ProvisioningAudit.insert(
            connection, AuditActor.system(), "assistant.settings_changed", null, null,
            auditDetails("monthlyTotalTokens.from" to null, "monthlyTotalTokens.to" to total, "convertedFrom" to "defaultMonthlyTokens", "perCompany" to legacy),
        )
    }

    /** The monthly limits of every company now (AssistantMonthlyLimits): one connection, the settings and the companies. */
    fun monthlyLimits(): AssistantMonthlyLimits = central.connection.use { connection ->
        val values = converted(connection, values(connection))
        val own = values.keys.filter { it.startsWith(CompanyPrefix) && it.endsWith(".monthly_tokens") }
            .map { it.removePrefix(CompanyPrefix).removeSuffix(".monthly_tokens") }.associateWith { allowance(values, it).monthlyTokens }
        AssistantMonthlyLimits.of(settings(values).monthlyTotalTokens, participants(values, activeCompanies(connection)), own)
    }

    private fun settings(values: Map<String, String>) = AssistantServerSettings(
        enabled = values[Enabled] == "true",
        model = values[Model]?.takeIf(AssistantModels::allowed) ?: AssistantIds.DefaultModel,
        effort = values[Effort]?.takeIf { it in AssistantIds.Efforts } ?: AssistantIds.DefaultEffort,
        monthlyTotalTokens = values[Total]?.toLongOrNull()?.takeIf { it >= 0 } ?: 0,
        limitOwnKeyCompanies = values[LimitOwnKey] == "true",
        retentionDays = values[Retention]?.toIntOrNull()?.takeIf { it in 1..MaxRetentionDays } ?: AssistantServerSettings.DefaultRetentionDays,
        keySet = !values[ApiKey].isNullOrEmpty(),
        keyHint = values[ApiKeyHint],
    )

    /** The server's API key in clear, for one request; null when none is set. Throws when it cannot be opened. */
    fun apiKey(): String? = central.connection.use { connection ->
        val sealed = values(connection)[ApiKey]?.takeIf { it.isNotEmpty() } ?: return null
        secrets.open(connection, sealed)
    }

    fun allowance(companyCode: String): AssistantAllowance = central.connection.use { allowance(values(it), companyCode) }

    fun allowances(): Map<String, AssistantAllowance> = central.connection.use { connection ->
        val values = values(connection)
        values.keys.mapNotNull { key -> key.removePrefix(CompanyPrefix).takeIf { key.startsWith(CompanyPrefix) }?.substringBeforeLast('.') }
            .distinct().associateWith { allowance(values, it) }
    }

    private fun allowance(values: Map<String, String>, code: String) = AssistantAllowance(
        allowed = values["$CompanyPrefix$code.allowed"] != "false",
        monthlyTokens = values["$CompanyPrefix$code.monthly_tokens"]?.toLongOrNull()?.takeIf { it >= 0 },
    )

    /** The monthly limit of company [code] now (null = none; 0 = nothing left of the total). */
    fun monthlyLimit(code: String): Long? = monthlyLimits().of(code)

    fun update(
        enabled: Boolean?, acceptDisclosure: Boolean?, model: String?, effort: String?, monthlyTotalTokens: Long?,
        limitOwnKeyCompanies: Boolean?, retentionDays: Int?, actor: AuditActor,
    ): AssistantServerSettings {
        if (model != null && !AssistantModels.allowed(model)) throw AssistantSettingsException("MODEL_INVALID", tr("Ese modelo no está permitido."))
        if (effort != null && effort !in AssistantIds.Efforts) throw AssistantSettingsException("EFFORT_INVALID", tr("Ese nivel de esfuerzo no existe."))
        if (monthlyTotalTokens != null && (monthlyTotalTokens < 0 || monthlyTotalTokens > MaxMonthlyTokens)) {
            throw AssistantSettingsException("VALUE_INVALID", tr("El límite mensual debe estar entre 0 (sin límite) y 100000000000 tokens."))
        }
        if (retentionDays != null && retentionDays !in 1..MaxRetentionDays) throw AssistantSettingsException("VALUE_INVALID", tr("La conservación debe estar entre 1 y 3650 días."))
        return transaction { connection ->
            val before = settings(converted(connection, values(connection)))
            if (enabled == true && !before.enabled && acceptDisclosure != true) {
                throw AssistantSettingsException("DISCLOSURE_REQUIRED", tr("Para activar el asistente acepta el aviso: los datos que consulte se envían a Anthropic."))
            }
            enabled?.let { write(connection, Enabled, it.toString()) }
            model?.let { write(connection, Model, it) }
            effort?.let { write(connection, Effort, it) }
            monthlyTotalTokens?.let { write(connection, Total, it.toString()) }
            limitOwnKeyCompanies?.let { write(connection, LimitOwnKey, it.toString()) }
            retentionDays?.let { write(connection, Retention, it.toString()) }
            val after = settings(values(connection))
            val changed = listOf(
                Triple("enabled", before.enabled, after.enabled), Triple("model", before.model, after.model),
                Triple("effort", before.effort, after.effort), Triple("monthlyTotalTokens", before.monthlyTotalTokens, after.monthlyTotalTokens),
                Triple("limitOwnKeyCompanies", before.limitOwnKeyCompanies, after.limitOwnKeyCompanies), Triple("retentionDays", before.retentionDays, after.retentionDays),
            ).filter { it.second != it.third }
            if (changed.isNotEmpty()) {
                ProvisioningAudit.insert(
                    connection, actor, "assistant.settings_changed", null, null,
                    auditDetails(*changed.flatMap { (field, from, to) -> listOf("$field.from" to from, "$field.to" to to) }.toTypedArray()),
                )
            }
            after
        }
    }

    fun setKey(apiKey: String, actor: AuditActor): AssistantServerSettings {
        val key = AssistantKeys.validate(apiKey)
        if (!secrets.available) throw AssistantSettingsException("SECRETS_UNAVAILABLE", tr("El servidor no tiene BMS_MASTER_KEY: no puede guardar la clave."), 503)
        return transaction { connection ->
            write(connection, ApiKey, secrets.seal(connection, key))
            write(connection, ApiKeyHint, AssistantKeys.hint(key))
            ProvisioningAudit.insert(connection, actor, "assistant.key_set", null, null, auditDetails("key" to "(cambiada)"))
            settings(values(connection))
        }
    }

    fun removeKey(actor: AuditActor): AssistantServerSettings = transaction { connection ->
        val had = !values(connection)[ApiKey].isNullOrEmpty()
        delete(connection, ApiKey)
        delete(connection, ApiKeyHint)
        if (had) ProvisioningAudit.insert(connection, actor, "assistant.key_removed", null, null, auditDetails("key" to "(quitada)"))
        settings(values(connection))
    }

    fun setAllowance(companyCode: String, allowed: Boolean, monthlyTokens: Long?, actor: AuditActor): AssistantAllowance {
        if (monthlyTokens != null && (monthlyTokens < 0 || monthlyTokens > MaxMonthlyTokens)) {
            throw AssistantSettingsException("VALUE_INVALID", tr("El límite mensual debe estar entre 0 (sin límite) y 100000000000 tokens."))
        }
        return transaction { connection ->
            val before = allowance(values(connection), companyCode)
            write(connection, "$CompanyPrefix$companyCode.allowed", allowed.toString())
            if (monthlyTokens == null) delete(connection, "$CompanyPrefix$companyCode.monthly_tokens")
            else write(connection, "$CompanyPrefix$companyCode.monthly_tokens", monthlyTokens.toString())
            val after = allowance(values(connection), companyCode)
            if (after != before) {
                ProvisioningAudit.insert(
                    connection, actor, "company.assistant_changed", companyCode, null,
                    auditDetails("allowed.from" to before.allowed, "allowed.to" to after.allowed, "monthlyTokens.from" to before.monthlyTokens, "monthlyTokens.to" to after.monthlyTokens),
                )
            }
            after
        }
    }

    /**
     * A server person changes a company's assistant (its switch or its own key) from the server list or from a switcher
     * session. Two databases cannot share one transaction, so the order is what keeps the audit honest: the audit row
     * `company.assistant_changed` (the real person's kind, never the key) is COMMITTED FIRST, in its own central transaction,
     * and only then [apply] runs, the company's own change with its activity row. A company change can therefore never be
     * left without its audit row, whatever fails after it. The price is the opposite case, and it is recorded instead of
     * hidden: when [apply] fails, a second row `company.assistant_change_failed` (same details, plus the error class) says the
     * change did not happen, and the failure goes on to the caller. [details] says what changes (empty: nothing to audit).
     */
    fun <T> auditedCompanyChange(actor: AuditActor, companyCode: String, details: List<Pair<String, Any?>>, precheck: () -> Unit = {}, apply: () -> T): T {
        // What can be refused without writing anything is refused before the audit row exists.
        precheck()
        if (details.isNotEmpty()) {
            transaction { connection -> ProvisioningAudit.insert(connection, actor, "company.assistant_changed", companyCode, null, auditDetails(*details.toTypedArray())) }
        }
        try {
            return apply()
        } catch (failure: Throwable) {
            if (details.isNotEmpty()) {
                runCatching {
                    transaction { connection ->
                        ProvisioningAudit.insert(
                            connection, actor, "company.assistant_change_failed", companyCode, null,
                            auditDetails(*(details + ("error" to failure.javaClass.simpleName)).toTypedArray()),
                        )
                    }
                }
            }
            throw failure
        }
    }

    /**
     * The server audit row of a write the assistant of a server person made ("Asistente de <persona>"): the person's own kind
     * (server_owner / server_admin), the tool, how it ended and the argument names (never their values). [target]: the
     * company a module tool acted in through acting_company (action `assistant.company_tool`, Core 0.28.0); null for a server
     * tool (action `assistant.server_tool`, the company code the tool acted on). The tool also wrote its own row, as the person.
     * [optedIn] false (Core 0.28.2): the company does not allow the assistant and the person approved the card that said so.
     */
    fun auditAssistantCall(actor: AuditActor, personName: String, tool: String, target: String?, arguments: kotlinx.serialization.json.JsonObject, ok: Boolean, optedIn: Boolean = true) {
        val company = target?.takeIf { it.matches(CompanyCode) }
            ?: (arguments["code"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content?.take(63)?.takeIf { it.matches(CompanyCode) }
        central.connection.use { connection ->
            ProvisioningAudit.insert(
                connection, actor, if (target == null) "assistant.server_tool" else "assistant.company_tool", company, null,
                auditDetails(
                    "via" to "assistant", "actor" to "Asistente de ${personName.take(80)}", "tool" to tool, "result" to if (ok) "ok" else "error",
                    "arguments" to (arguments.keys - AssistantActingCompany.Key).sorted().take(30),
                    *(if (optedIn) emptyArray() else arrayOf("assistantOff" to true)),
                ),
            )
        }
    }

    // Company and conversation of the reads already audited since the start (a bounded memory; the table answers after a restart).
    private val readsAudited: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * The server audit row of a read the assistant of a server person made in another company (Core 0.28.2): action
     * `assistant.company_read`, ONE per company and conversation (the first tool that read; never a value nor an argument).
     * In a company that does not allow the assistant ([optedIn] false: the person approved a card), one per read, marked.
     */
    fun auditAssistantRead(actor: AuditActor, personName: String, tool: String, target: String, conversationId: java.util.UUID?, optedIn: Boolean) {
        val company = target.takeIf { it.matches(CompanyCode) } ?: return
        val once = optedIn && conversationId != null
        val key = "${actor.userId}|$conversationId|$company"
        if (once && key in readsAudited) return
        central.connection.use { connection ->
            val seen = once && connection.prepareStatement(
                "SELECT 1 FROM provisioning_audit_log WHERE company_code = ? AND action = 'assistant.company_read' AND details ->> 'conversation' = ? LIMIT 1",
            ).use { query ->
                query.setString(1, company)
                query.setString(2, conversationId.toString())
                query.executeQuery().use { it.next() }
            }
            if (!seen) {
                ProvisioningAudit.insert(
                    connection, actor, "assistant.company_read", company, null,
                    auditDetails(
                        "via" to "assistant", "actor" to "Asistente de ${personName.take(80)}", "tool" to tool, "conversation" to conversationId?.toString(),
                        *(if (optedIn) emptyArray() else arrayOf("assistantOff" to true)),
                    ),
                )
            }
        }
        if (once) {
            if (readsAudited.size > 10_000) readsAudited.clear()
            readsAudited += key
        }
    }

    private fun <T> transaction(block: (Connection) -> T): T = central.connection.use { connection -> transaction(connection, block) }

    private fun <T> transaction(connection: Connection, block: (Connection) -> T): T {
        connection.autoCommit = false
        return try {
            block(connection).also { connection.commit() }
        } catch (failure: Throwable) {
            runCatching { connection.rollback() }
            throw failure
        } finally {
            runCatching { connection.autoCommit = true }
        }
    }

    private fun write(connection: Connection, key: String, value: String) {
        connection.prepareStatement(
            """
            INSERT INTO server_settings (setting_key, setting_value, updated_at) VALUES (?, ?, CURRENT_TIMESTAMP)
            ON CONFLICT (setting_key) DO UPDATE SET setting_value = EXCLUDED.setting_value, updated_at = CURRENT_TIMESTAMP
            """.trimIndent(),
        ).use { upsert ->
            upsert.setString(1, key)
            upsert.setString(2, value)
            upsert.executeUpdate()
        }
    }

    private fun delete(connection: Connection, key: String) {
        connection.prepareStatement("DELETE FROM server_settings WHERE setting_key = ?").use { it.setString(1, key); it.executeUpdate() }
    }

    companion object {
        const val Enabled = "assistant.enabled"
        const val Model = "assistant.model"
        const val Effort = "assistant.effort"
        // Before Core 0.28.2 (converted once into [Total] and deleted).
        const val DefaultLimit = "assistant.monthly_tokens.default"
        const val Total = "assistant.monthly_tokens.total"

        /**
         * The total that keeps every company's old limit (Core 0.28.2): [perCompany] for each participant without an own cap
         * ([ownCaps] null) plus each own cap; 0 per company (no cap) stays 0. Values out of range are brought in first; a
         * sum of 0 with a limit per company (no participants, or only own caps of 0) keeps one company's limit, never "no cap".
         */
        internal fun totalOf(perCompany: Long, ownCaps: Collection<Long?>): Long {
            val legacy = perCompany.coerceIn(0, MaxMonthlyTokens)
            if (legacy == 0L) return 0
            return try {
                ownCaps.fold(0L) { sum, own -> Math.addExact(sum, own?.coerceIn(0, MaxMonthlyTokens) ?: legacy) }.coerceAtMost(MaxMonthlyTokens).takeIf { it > 0 } ?: legacy
            } catch (overflow: ArithmeticException) {
                MaxMonthlyTokens
            }
        }
        const val LimitOwnKey = "assistant.limit_own_key"
        const val Retention = "assistant.retention_days"
        const val ApiKey = "assistant.api_key"
        const val ApiKeyHint = "assistant.api_key_hint"
        const val CompanyPrefix = "assistant.company."
        const val MaxRetentionDays = 3650
        const val MaxMonthlyTokens = 100_000_000_000L
        private val CompanyCode = Regex("[a-z][a-z0-9_]{0,62}")
    }
}

/**
 * The company's own switch and key (tenant assistant_settings, one row). The switch is on by default (Core 0.27.0, tenant V030):
 * without a row the assistant is on; only a business owner (or a server person) who turns it off leaves it off.
 * [disclosureAccepted]: the disclosure was accepted once (needed to put the company's own key).
 */
data class AssistantCompanySettings(
    val enabled: Boolean = true,
    val ownKeySet: Boolean = false,
    val ownKeyHint: String? = null,
    val disclosureAccepted: Boolean = false,
)

object AssistantCompanyConfig {
    fun read(tenant: Connection): AssistantCompanySettings = try {
        tenant.prepareStatement("SELECT enabled, api_key_enc, api_key_hint, disclosure_accepted_at IS NOT NULL FROM public.assistant_settings WHERE id = 1").use { query ->
            query.executeQuery().use { rows ->
                if (rows.next()) AssistantCompanySettings(rows.getBoolean(1), !rows.getString(2).isNullOrEmpty(), rows.getString(3), rows.getBoolean(4)) else AssistantCompanySettings()
            }
        }
    } catch (failure: java.sql.SQLException) {
        // Before tenant V018 the company has no assistant yet: off (Core 0.28.2), never the default of the class (on), so a company
        // whose migrations did not finish never counts as opted in. Any other failure is a real error and goes up.
        if (failure.sqlState == "42P01") AssistantCompanySettings(enabled = false) else throw failure
    }

    /** The company's own key in clear, for one request; null when none. */
    fun ownKey(tenant: Connection, secrets: SecretBox): String? {
        val sealed = tenant.prepareStatement("SELECT api_key_enc FROM public.assistant_settings WHERE id = 1").use { query ->
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }?.takeIf { it.isNotEmpty() } ?: return null
        return secrets.open(tenant, sealed)
    }

    /**
     * The refusals of [update] that need nothing to be written (a malformed key, no master key, the disclosure not accepted for the
     * company's own key): checked before anything is audited, so a refused request leaves no audit row. Returns the validated key.
     * Turning the switch on or off never needs the disclosure (it is in the terms of use, Core 0.27.0); putting the company's own key
     * does, once: [acceptDisclosure] now, or accepted before.
     */
    fun check(tenant: Connection, secrets: SecretBox, acceptDisclosure: Boolean?, apiKey: String?): String? {
        val key = apiKey?.takeIf { it.isNotBlank() }?.let(AssistantKeys::validate)
        if (key != null && !secrets.available) throw AssistantSettingsException("SECRETS_UNAVAILABLE", tr("El servidor no tiene BMS_MASTER_KEY: no puede guardar la clave."), 503)
        if (key != null && acceptDisclosure != true && !read(tenant).disclosureAccepted) throw disclosureRequired()
        return key
    }

    private fun disclosureRequired() =
        AssistantSettingsException("DISCLOSURE_REQUIRED", tr("Para usar una clave propia acepta el aviso: los datos que consulte el asistente se envían a Anthropic."))

    /**
     * Applies the business owner's change in one transaction with its activity row (module "core", the key only as
     * "changed"). The company's own key needs the disclosure ([check]).
     */
    fun update(
        tenant: Connection, secrets: SecretBox, actor: ActivityActor,
        enabled: Boolean?, acceptDisclosure: Boolean?, apiKey: String?, removeApiKey: Boolean?,
    ): AssistantCompanySettings {
        val key = check(tenant, secrets, acceptDisclosure, apiKey)
        return ActivityLog.atomically(tenant) {
            val before = read(tenant)
            if (key != null && acceptDisclosure != true && !before.disclosureAccepted) throw disclosureRequired()
            tenant.prepareStatement("INSERT INTO public.assistant_settings (id) VALUES (1) ON CONFLICT (id) DO NOTHING").use { it.executeUpdate() }
            if (enabled != null) {
                tenant.prepareStatement("UPDATE public.assistant_settings SET enabled = ?, updated_at = CURRENT_TIMESTAMP WHERE id = 1").use {
                    it.setBoolean(1, enabled)
                    it.executeUpdate()
                }
            }
            val keyChanged = when {
                key != null -> {
                    tenant.prepareStatement(
                        "UPDATE public.assistant_settings SET api_key_enc = ?, api_key_hint = ?, disclosure_accepted_at = COALESCE(disclosure_accepted_at, CURRENT_TIMESTAMP), updated_at = CURRENT_TIMESTAMP WHERE id = 1",
                    ).use {
                        it.setString(1, secrets.seal(tenant, key))
                        it.setString(2, AssistantKeys.hint(key))
                        it.executeUpdate()
                    }
                    true
                }
                removeApiKey == true && before.ownKeySet -> {
                    tenant.prepareStatement("UPDATE public.assistant_settings SET api_key_enc = NULL, api_key_hint = NULL, updated_at = CURRENT_TIMESTAMP WHERE id = 1").use { it.executeUpdate() }
                    true
                }
                else -> false
            }
            val after = read(tenant)
            val changes = buildList {
                if (before.enabled != after.enabled) add(ActivityChange.of("enabled", "Asistente activado", before.enabled, after.enabled))
                if (keyChanged) add(ActivityChange.secret("apiKey", "Clave de API propia"))
            }
            if (changes.isNotEmpty()) {
                val summary = when {
                    before.enabled != after.enabled && after.enabled -> "Activo el asistente de IA de la empresa."
                    before.enabled != after.enabled -> "Desactivo el asistente de IA de la empresa."
                    key != null -> "Cambio la clave de API propia del asistente de IA."
                    else -> "Quito la clave de API propia del asistente de IA."
                }
                CoreActivity.record(tenant, actor, "assistant_settings", null, "Asistente de IA", ActivityActions.SettingsChanged, summary, changes)
            }
            after
        }
    }
}
