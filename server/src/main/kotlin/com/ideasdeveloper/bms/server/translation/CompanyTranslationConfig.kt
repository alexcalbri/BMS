package com.ideasdeveloper.bms.server.translation

import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.activity.ActivityLog
import com.ideasdeveloper.bms.server.activity.CoreActivity
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.security.SecretBox
import com.ideasdeveloper.bms.server.security.SecretDecryptionException
import com.ideasdeveloper.bms.server.security.SecretsUnavailableException
import java.sql.Connection
import java.sql.SQLException
import java.sql.Timestamp
import java.time.Instant

/**
 * How a company is translated (tenant `text_translation_settings`, V028): [mode] "server" (default: the key of the server) or "own" (a key of
 * the company, paid by it). Only the hint of the key is ever returned.
 */
data class CompanyTranslationSettings(
    val mode: String = "server",
    val provider: String = "",
    val keySet: Boolean = false,
    val keyHint: String? = null,
    val model: String = "",
)

/**
 * The company's own translator settings. The key of a company is sealed with the data key of ITS database (SecretBox on the company's
 * connection). A value that is not sealed (it comes from before the CRM sealed its keys) is read as it is and sealed on the next save; one
 * that cannot be opened is [TranslationKeyUnreadableException] (the translator then reports [TranslatorStatus.KeyUnreadable]).
 */
class CompanyTranslationConfig(private val secrets: SecretBox) {
    // Database name -> (sealed value, key in clear): a key is opened once and again only when the sealed value changes (a new key, another mode). A save of the
    // settings drops the company's one and [forgetKeys] all of them (a company deactivated or deleted): no key in clear stays in memory once it is of no use.
    private val opened = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

    /** The keys in clear kept in memory now (for the tests). */
    internal val openedKeys: Int get() = opened.size

    /** Drops every key in clear kept in memory: called when a company is activated, deactivated or deleted (the next request opens its key again). */
    fun forgetKeys() = opened.clear()

    private class Raw(val settings: CompanyTranslationSettings, val sealedKey: String, val keyChangedAt: Instant?)

    // A read that finds no table (a company before tenant V028) is the default settings; inside a transaction it must not abort it.
    private fun raw(tenant: Connection): Raw {
        val savepoint = if (tenant.autoCommit) null else tenant.setSavepoint()
        try {
            val raw = tenant.prepareStatement(
                "SELECT mode, provider, api_key_enc, api_key_hint, model, key_changed_at FROM public.text_translation_settings WHERE id = 1"
            ).use { query ->
                query.executeQuery().use { rows ->
                    if (rows.next()) {
                        val sealed = rows.getString(3).orEmpty()
                        Raw(
                            CompanyTranslationSettings(rows.getString(1), rows.getString(2), sealed.isNotEmpty(), rows.getString(4), rows.getString(5)),
                            sealed, rows.getTimestamp(6)?.toInstant(),
                        )
                    } else {
                        Raw(CompanyTranslationSettings(), "", null)
                    }
                }
            }
            savepoint?.let { runCatching { tenant.releaseSavepoint(it) } }
            return raw
        } catch (failure: SQLException) {
            savepoint?.let { runCatching { tenant.rollback(it) } }
            if (failure.sqlState == "42P01") return Raw(CompanyTranslationSettings(), "", null)
            throw failure
        }
    }

    fun read(tenant: Connection): CompanyTranslationSettings = raw(tenant).settings

    /** The company's own key in clear, for one request; null unless the mode is "own". Throws [TranslationKeyUnreadableException] when it cannot be opened. */
    fun ownKey(tenant: Connection): ResolvedKey? {
        val raw = raw(tenant)
        val database = tenant.catalog.orEmpty()
        // Without its own key (another mode, or none saved) no key in clear of the company stays in memory: a save made by another server instance is seen here.
        if (raw.settings.mode != "own" || raw.sealedKey.isEmpty()) return null.also { opened.remove(database) }
        val key = opened[database]?.takeIf { it.first == raw.sealedKey }?.second ?: try {
            secrets.open(tenant, raw.sealedKey).also { if (database.isNotEmpty()) opened[database] = raw.sealedKey to it }
        } catch (failure: SecretDecryptionException) {
            throw TranslationKeyUnreadableException()
        } catch (failure: SecretsUnavailableException) {
            throw TranslationKeyUnreadableException()
        }
        return ResolvedKey(raw.settings.provider, key, raw.settings.model.ifBlank { TranslationProviderIds.DefaultClaudeModel }, "own")
    }

    /** When the key or the provider of the company last changed; null when never. */
    fun keyChangedAt(tenant: Connection): Instant? = raw(tenant).keyChangedAt

    /**
     * Whether [actor] may change the translator of the company: it translates the free text of EVERY module, so only its business owner (also a switcher
     * session of the server, which acts as it) may, never a module's administrator nor an AI agent (a key is a credential).
     */
    fun mayChange(actor: ActivityActor): Boolean = actor.kind == ActivityActor.Kinds.BusinessOwner && actor.agentName == null

    /**
     * Applies the change in ONE transaction with its row of the company's activity log (module "core"; the key only as "changed"). [apiKey]
     * null or blank keeps the saved key. Mode "server" removes the company's key. The shape of the key is checked, never against the provider.
     * A change of the mode, the provider, the model or the key needs [mayChange] ([TranslationSettingsException] `TRANSLATOR_FORBIDDEN`, 403); saving the
     * same settings again (a module that saves its own form with them) is no change and anybody may.
     */
    fun save(
        tenant: Connection, mode: String, provider: String, apiKey: String?, model: String, actor: ActivityActor,
    ): CompanyTranslationSettings {
        if (mode != "server" && mode != "own") throw TranslationSettingsException("MODE_INVALID", tr("Ese modo de traducción no existe."))
        val own = mode == "own"
        if (own && !TranslationProviderIds.isProvider(provider)) throw TranslationSettingsException("PROVIDER_INVALID", tr("Ese proveedor de traducción no existe."))
        val newKey = if (own) apiKey?.takeIf { it.isNotBlank() }?.let { TranslationKeys.validate(provider, it) } else null
        val newModel = if (own && provider == TranslationProviderIds.Claude) TranslationKeys.validateModel(model).takeIf { it != TranslationProviderIds.DefaultClaudeModel }.orEmpty() else ""
        var modeBefore = ""
        val saved = ActivityLog.atomically(tenant) {
            val before = raw(tenant)
            val wantsChange = newKey != null || mode != before.settings.mode || (own && (provider != before.settings.provider || newModel != before.settings.model))
            if (wantsChange && !mayChange(actor)) {
                throw TranslationSettingsException("TRANSLATOR_FORBIDDEN", tr("Solo el business owner puede cambiar el traductor de la empresa."), 403)
            }
            val kept = before.settings.provider == provider && before.sealedKey.isNotEmpty() && before.settings.mode == "own"
            if (own && newKey == null && !kept) throw TranslationSettingsException("KEY_REQUIRED", tr("Escribe la clave de API del traductor."))
            if (own && !secrets.available) throw TranslationSettingsException("SECRETS_UNAVAILABLE", tr("El servidor no tiene BMS_MASTER_KEY: no puede guardar la clave."), 503)
            val sealed = when {
                !own -> ""
                newKey != null -> secrets.seal(tenant, newKey)
                // The key that was saved, as it is; sealed now when it was not yet (an old plain value).
                secrets.isSealed(before.sealedKey) -> before.sealedKey
                else -> secrets.seal(tenant, before.sealedKey)
            }
            val hint = when {
                !own -> null
                newKey != null -> TranslationKeys.hint(newKey)
                else -> before.settings.keyHint
            }
            val changedKey = newKey != null || own != (before.settings.mode == "own") || (own && provider != before.settings.provider)
            val changedAt = if (changedKey) Instant.now() else before.keyChangedAt
            tenant.prepareStatement(
                """
                INSERT INTO public.text_translation_settings (id, mode, provider, api_key_enc, api_key_hint, model, key_changed_at, updated_at)
                VALUES (1, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
                ON CONFLICT (id) DO UPDATE SET mode = EXCLUDED.mode, provider = EXCLUDED.provider, api_key_enc = EXCLUDED.api_key_enc,
                    api_key_hint = EXCLUDED.api_key_hint, model = EXCLUDED.model,
                    key_changed_at = EXCLUDED.key_changed_at, updated_at = CURRENT_TIMESTAMP
                """.trimIndent()
            ).use { upsert ->
                upsert.setString(1, mode)
                upsert.setString(2, if (own) provider else "")
                upsert.setString(3, sealed)
                upsert.setString(4, hint)
                upsert.setString(5, newModel)
                upsert.setTimestamp(6, changedAt?.let(Timestamp::from))
                upsert.executeUpdate()
            }
            val after = raw(tenant).settings
            val changes = buildList {
                if (before.settings.mode != after.mode) add(ActivityChange.of("mode", "Traductor", before.settings.mode, after.mode))
                if (before.settings.provider != after.provider) add(ActivityChange.of("provider", "Proveedor del traductor", before.settings.provider, after.provider))
                if (before.settings.model != after.model) add(ActivityChange.of("model", "Modelo del traductor", before.settings.model, after.model))
                if (newKey != null) add(ActivityChange.secret("apiKey", "Clave API propia del traductor"))
            }
            if (changes.isNotEmpty()) {
                CoreActivity.record(
                    tenant, actor, "translation_settings", null, "Traductor", ActivityActions.SettingsChanged,
                    "Cambio los ajustes del traductor de la empresa.", changes,
                )
            }
            modeBefore = before.settings.mode
            after
        }
        // The key in clear of before goes (removed, replaced or of another provider): the next request opens the one saved now, if any.
        tenant.catalog?.let { opened.remove(it) }
        // The server splits its budget without the companies of their own key: it is told when the mode changes, once the change is saved.
        if (modeBefore != saved.mode) runCatching { ownKeyChanged?.invoke(tenant, own) }
        return saved
    }

    /** Called with the connection of the tenant and whether it now uses its own key, when the mode changes; set by the application. */
    var ownKeyChanged: ((Connection, Boolean) -> Unit)? = null
}
