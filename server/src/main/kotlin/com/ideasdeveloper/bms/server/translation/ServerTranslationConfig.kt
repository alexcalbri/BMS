package com.ideasdeveloper.bms.server.translation

import com.ideasdeveloper.bms.server.admins.AuditActor
import com.ideasdeveloper.bms.server.assistant.AssistantKeys
import com.ideasdeveloper.bms.server.assistant.AssistantSettingsException
import com.ideasdeveloper.bms.server.company.application.ProvisioningAudit
import com.ideasdeveloper.bms.server.company.application.auditDetails
import com.ideasdeveloper.bms.server.i18n.TextIntake
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.security.SecretBox
import java.sql.Connection
import java.time.Instant
import javax.sql.DataSource

/** A settings request that cannot be applied; [code] is the API error code, [message] for people. */
class TranslationSettingsException(val code: String, message: String, val status: Int = 400) : Exception(message)

/** A stored key that cannot be opened (the master key is missing or is not the one that sealed it). Never carries the key. */
class TranslationKeyUnreadableException : Exception("la clave del traductor no se puede leer")

/**
 * The key a request is made with, in clear, for ONE request ([source] is "server" or "own"). It is never logged or shown: [toString] hides it.
 */
class ResolvedKey(val provider: String, val apiKey: String, val model: String, val source: String) {
    override fun toString() = "ResolvedKey(provider=$provider, source=$source)"
}

data class ServerTranslationSettings(
    val provider: String = TranslationProviderIds.Google,
    val model: String = TranslationProviderIds.DefaultClaudeModel,
    val keySet: Boolean = false,
    val keyHint: String? = null,
    // The monthly budget of the server (UTC), split between the companies that use its key.
    val monthlyChars: Long = defaultMonthlyChars(),
    // The daily safety limit of a company with a key of its own.
    val ownDailyChars: Long = defaultOwnDailyChars(),
    val keyChangedAt: Instant? = null,
)

internal fun defaultOwnDailyChars(): Long =
    System.getenv("BMS_TEXT_INTAKE_DAILY_CHARS")?.trim()?.toLongOrNull()?.takeIf { it >= 0 } ?: TextIntake.DefaultDailyCharacters

internal fun defaultMonthlyChars(): Long =
    System.getenv("BMS_TRANSLATION_MONTHLY_CHARS")?.trim()?.toLongOrNull()?.takeIf { it >= 0 } ?: ServerTranslationConfig.DefaultMonthlyChars

/** The shape of a provider key (never checked against the provider) and the hint shown instead of it. */
object TranslationKeys {
    private val google = Regex("^AIza[0-9A-Za-z_-]{35}$")

    fun validate(provider: String, value: String): String {
        val key = value.trim()
        when (provider) {
            TranslationProviderIds.Google ->
                if (!google.matches(key)) throw TranslationSettingsException("TRANSLATION_KEY_INVALID", tr("La clave no tiene el formato de una clave de Google (AIza...)."))
            TranslationProviderIds.Claude ->
                try {
                    AssistantKeys.validate(key)
                } catch (failure: AssistantSettingsException) {
                    throw TranslationSettingsException("TRANSLATION_KEY_INVALID", tr("La clave no tiene el formato de una clave de Anthropic (sk-ant-...)."))
                }
            else -> throw TranslationSettingsException("PROVIDER_INVALID", tr("Ese proveedor de traducción no existe."))
        }
        return key
    }

    /** "…" and the last 4 characters. */
    fun hint(key: String): String = "…" + key.takeLast(4)

    fun validateModel(model: String): String {
        val value = model.trim()
        if (value.length > 100 || !value.all { it.isLetterOrDigit() || it in "-._:/" }) throw TranslationSettingsException("MODEL_INVALID", tr("El modelo de IA no es válido."))
        return value
    }
}

/**
 * The server's translator settings in the control database's server_settings (keys `translation.*`, no migration: the same pattern as the
 * assistant). The provider key is sealed with BMS_MASTER_KEY and the control database's data key (SecretBox on the central connection) and
 * only its hint ever leaves. Every change is audited in provisioning_audit_log in the same transaction, never with the key. Reads are
 * cached for [CacheMillis] and the cache is dropped on every write.
 */
class ServerTranslationConfig(
    private val central: DataSource,
    private val secrets: SecretBox,
    private val clock: () -> Long = System::currentTimeMillis,
    private val defaultMonthlyChars: Long = defaultMonthlyChars(),
    private val defaultOwnDailyChars: Long = defaultOwnDailyChars(),
) {
    val secretsAvailable: Boolean get() = secrets.available

    // Who wants to know that a setting changed (the split of the quotas drops its cache).
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun onChange(listener: () -> Unit) {
        listeners.add(listener)
    }

    private fun changed() {
        snapshot = null
        opened = null
        listeners.forEach { runCatching { it() } }
    }

    private class Snapshot(val at: Long, val values: Map<String, String>)

    @Volatile
    private var snapshot: Snapshot? = null

    // The key in clear of the sealed value it came from: it is opened once (not on every request or status), and again only when the sealed value changes.
    private class Opened(val sealed: String, val key: String)

    @Volatile
    private var opened: Opened? = null

    private fun values(): Map<String, String> {
        snapshot?.takeIf { clock() - it.at < CacheMillis }?.let { return it.values }
        val read = central.connection.use { values(it) }
        snapshot = Snapshot(clock(), read)
        return read
    }

    private fun values(connection: Connection): Map<String, String> =
        connection.prepareStatement("SELECT setting_key, setting_value FROM server_settings WHERE setting_key LIKE 'translation.%'").use { query ->
            query.executeQuery().use { rows -> buildMap { while (rows.next()) put(rows.getString(1), rows.getString(2)) } }
        }

    fun read(): ServerTranslationSettings = settings(values())

    private fun settings(values: Map<String, String>) = ServerTranslationSettings(
        provider = values[Provider]?.takeIf(TranslationProviderIds::isProvider) ?: TranslationProviderIds.Google,
        model = values[Model]?.takeIf { it.isNotBlank() } ?: TranslationProviderIds.DefaultClaudeModel,
        keySet = !values[ApiKey].isNullOrEmpty(),
        keyHint = values[ApiKeyHint],
        monthlyChars = values[MonthlyChars]?.toLongOrNull()?.takeIf { it >= 0 } ?: defaultMonthlyChars,
        ownDailyChars = values[OwnDailyChars]?.toLongOrNull()?.takeIf { it >= 0 } ?: defaultOwnDailyChars,
        keyChangedAt = values[KeyChangedAt]?.let { runCatching { Instant.parse(it) }.getOrNull() },
    )

    /**
     * The server's key in clear, for one request; null when none is set. Throws [TranslationKeyUnreadableException] when it cannot be opened.
     * The model is the one of the settings.
     */
    fun credentials(): ResolvedKey? {
        val values = values()
        val sealed = values[ApiKey]?.takeIf { it.isNotEmpty() } ?: return null
        val settings = settings(values)
        val key = opened?.takeIf { it.sealed == sealed }?.key ?: try {
            central.connection.use { secrets.open(it, sealed) }.also { opened = Opened(sealed, it) }
        } catch (failure: com.ideasdeveloper.bms.server.security.SecretDecryptionException) {
            throw TranslationKeyUnreadableException()
        } catch (failure: com.ideasdeveloper.bms.server.security.SecretsUnavailableException) {
            throw TranslationKeyUnreadableException()
        }
        return ResolvedKey(settings.provider, key, settings.model, "server")
    }

    /** Whether the server has a key and can open it. */
    fun status(): TranslatorStatus {
        if (!read().keySet) return TranslatorStatus.NotConfigured
        return try {
            credentials()?.let { TranslatorStatus.Ready } ?: TranslatorStatus.NotConfigured
        } catch (failure: TranslationKeyUnreadableException) {
            TranslatorStatus.KeyUnreadable
        }
    }

    fun keyChangedAt(): Instant? = read().keyChangedAt

    /** The monthly characters the server pays in total. */
    fun budget(): Long = read().monthlyChars

    /** The daily safety limit of a company with a key of its own. */
    fun ownDailyCap(): Long = read().ownDailyChars

    private fun adjustments(values: Map<String, String>): Map<String, Long> = companyValues(values, AdjustmentSuffix)
        .mapNotNull { (code, value) -> value.toLongOrNull()?.takeIf { it >= 0 }?.let { code to it } }.toMap()

    private fun companyValues(values: Map<String, String>, suffix: String): Map<String, String> =
        values.filterKeys { it.startsWith(CompanyPrefix) && it.endsWith(suffix) && it.length > CompanyPrefix.length + suffix.length }
            .mapKeys { (key, _) -> key.removePrefix(CompanyPrefix).removeSuffix(suffix) }

    /** The quotas an administrator fixed, by company code (a company without one has an equal part). */
    fun adjustments(): Map<String, Long> = adjustments(values())

    /** The companies that use a key of their own (a mirror kept by the translator; nobody edits it). */
    fun ownKeyCompanies(): Set<String> = companyValues(values(), OwnKeySuffix).filterValues { it == "true" }.keys

    /** Writes the mirror of "this company uses its own key"; nothing when it is already so. Not audited: a technical mirror. */
    fun setOwnKey(code: String, own: Boolean) {
        if ((code in ownKeyCompanies()) == own) return
        transaction { connection ->
            if (own) write(connection, "$CompanyPrefix$code$OwnKeySuffix", "true") else delete(connection, "$CompanyPrefix$code$OwnKeySuffix")
        }
        changed()
    }

    private fun quotaOverBudget(sum: Long, budget: Long) = TranslationSettingsException(
        "QUOTA_OVER_BUDGET", tr("La suma de las cuotas ajustadas ({0}) pasa del presupuesto mensual ({1}).", sum, budget), 409,
    )

    /**
     * Fixes the monthly quota of [companyCode] ([monthlyChars] null = back to an equal part). The sum of the adjusted quotas of [activeEligible]
     * (the active companies without a key of their own) must stay within the budget.
     */
    fun setAdjustment(companyCode: String, monthlyChars: Long?, activeEligible: Set<String>, actor: AuditActor): Long? {
        val result = transaction { connection ->
            val values = values(connection)
            val budget = settings(values).monthlyChars
            if (monthlyChars != null && monthlyChars < 0) throw TranslationSettingsException("VALUE_INVALID", tr("Los caracteres deben estar entre 0 y 100000000000."))
            if (monthlyChars != null && monthlyChars > budget) throw quotaOverBudget(monthlyChars, budget)
            val before = adjustments(values)
            val after = if (monthlyChars == null) before - companyCode else before + (companyCode to monthlyChars)
            val sum = after.filterKeys { it in activeEligible }.values.sum()
            if (monthlyChars != null && sum > budget) throw quotaOverBudget(sum, budget)
            val key = "$CompanyPrefix$companyCode$AdjustmentSuffix"
            if (monthlyChars == null) delete(connection, key) else write(connection, key, monthlyChars.toString())
            if (before[companyCode] != monthlyChars) {
                ProvisioningAudit.insert(
                    connection, actor, "company.translation_quota_changed", companyCode, null,
                    auditDetails("monthlyChars.from" to before[companyCode], "monthlyChars.to" to monthlyChars),
                )
            }
            monthlyChars
        }
        changed()
        return result
    }

    /**
     * Changes the provider, the model or the limits. [activeEligible] is the set of companies whose adjusted quotas count against a lower budget
     * (null = every stored one).
     */
    fun update(
        provider: String?, model: String?, monthlyChars: Long?, ownDailyChars: Long?, actor: AuditActor, activeEligible: Set<String>? = null,
    ): ServerTranslationSettings {
        if (provider != null && !TranslationProviderIds.isProvider(provider)) throw TranslationSettingsException("PROVIDER_INVALID", tr("Ese proveedor de traducción no existe."))
        val newModel = model?.let(TranslationKeys::validateModel)
        listOf(monthlyChars, ownDailyChars).forEach { value ->
            if (value != null && (value < 0 || value > MaxChars)) throw TranslationSettingsException("VALUE_INVALID", tr("Los caracteres deben estar entre 0 y 100000000000."))
        }
        return transaction { connection ->
            val values = values(connection)
            val before = settings(values)
            if (provider != null && provider != before.provider && before.keySet) {
                throw TranslationSettingsException("KEY_REQUIRED", tr("Para cambiar de proveedor pon la clave del nuevo proveedor."))
            }
            if (monthlyChars != null) {
                val sum = adjustments(values).filterKeys { activeEligible == null || it in activeEligible }.values.sum()
                if (monthlyChars < sum) throw quotaOverBudget(sum, monthlyChars)
            }
            provider?.let { write(connection, Provider, it) }
            // A blank model goes back to the default one.
            newModel?.let { if (it.isEmpty()) delete(connection, Model) else write(connection, Model, it) }
            monthlyChars?.let { write(connection, MonthlyChars, it.toString()) }
            ownDailyChars?.let { write(connection, OwnDailyChars, it.toString()) }
            val after = settings(values(connection))
            val changed = listOf(
                Triple("provider", before.provider, after.provider), Triple("model", before.model, after.model),
                Triple("monthlyChars", before.monthlyChars, after.monthlyChars), Triple("ownDailyChars", before.ownDailyChars, after.ownDailyChars),
            ).filter { it.second != it.third }
            if (changed.isNotEmpty()) {
                ProvisioningAudit.insert(
                    connection, actor, "translation.settings_changed", null, null,
                    auditDetails(*changed.flatMap { (field, from, to) -> listOf("$field.from" to from, "$field.to" to to) }.toTypedArray()),
                )
            }
            after
        }.also { changed() }
    }

    /**
     * Sets the key of [provider] (which becomes the active one). The first key needs [acceptDisclosure]: the masked free text of the records of
     * every company is sent to the provider. The shape is checked, never the key against the provider.
     */
    fun setKey(provider: String, apiKey: String, actor: AuditActor, acceptDisclosure: Boolean = false): ServerTranslationSettings {
        val key = TranslationKeys.validate(provider, apiKey)
        if (!secrets.available) throw TranslationSettingsException("SECRETS_UNAVAILABLE", tr("El servidor no tiene BMS_MASTER_KEY: no puede guardar la clave."), 503)
        return transaction { connection ->
            val before = settings(values(connection))
            if (!before.keySet && !acceptDisclosure) {
                throw TranslationSettingsException(
                    "DISCLOSURE_REQUIRED",
                    tr("Para poner la primera clave acepta el aviso: el texto libre de los registros, enmascarado, se envía al proveedor."),
                )
            }
            write(connection, ApiKey, secrets.seal(connection, key))
            write(connection, ApiKeyHint, TranslationKeys.hint(key))
            write(connection, Provider, provider)
            write(connection, KeyChangedAt, Instant.ofEpochMilli(clock()).toString())
            ProvisioningAudit.insert(
                connection, actor, "translation.key_set", null, null,
                auditDetails("key" to "(cambiada)", "provider" to provider, "disclosureAccepted" to acceptDisclosure),
            )
            settings(values(connection))
        }.also { changed() }
    }

    fun removeKey(actor: AuditActor): ServerTranslationSettings = transaction { connection ->
        val had = !values(connection)[ApiKey].isNullOrEmpty()
        delete(connection, ApiKey)
        delete(connection, ApiKeyHint)
        if (had) ProvisioningAudit.insert(connection, actor, "translation.key_removed", null, null, auditDetails("key" to "(quitada)"))
        settings(values(connection))
    }.also { changed() }

    private fun <T> transaction(block: (Connection) -> T): T = central.connection.use { connection ->
        connection.autoCommit = false
        try {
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
        const val Provider = "translation.provider"
        const val ApiKey = "translation.api_key"
        const val ApiKeyHint = "translation.api_key_hint"
        const val Model = "translation.model"
        const val MonthlyChars = "translation.monthly_chars"
        const val OwnDailyChars = "translation.own_daily_chars"
        const val KeyChangedAt = "translation.key_changed_at"
        const val CompanyPrefix = "translation.company."
        const val AdjustmentSuffix = ".monthly_chars"
        const val OwnKeySuffix = ".own_key"
        const val DefaultMonthlyChars = 500_000L
        const val MaxChars = 100_000_000_000L
        const val CacheMillis = 30_000L
    }
}
