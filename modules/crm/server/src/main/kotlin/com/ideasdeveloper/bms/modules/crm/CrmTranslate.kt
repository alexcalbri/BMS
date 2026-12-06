package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.modules.crm.fields.answersTo

import com.ideasdeveloper.bms.server.i18n.TextTranslation
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.translation.CompanyTranslationSettings
import com.ideasdeveloper.bms.server.translation.TranslationProviderIds
import com.ideasdeveloper.bms.server.translation.TranslationSettingsException
import com.ideasdeveloper.bms.server.translation.TranslatorStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.sql.Connection
import java.time.Duration
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmField
import com.ideasdeveloper.bms.modules.crm.api.CrmFieldType
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException

// ---- HTTP behind an interface (tests use fakes) ----

data class CrmHttpReply(val status: Int, val body: String)

interface CrmHttp {
    fun post(url: String, headers: Map<String, String>, body: String): CrmHttpReply
}

/** java.net.http client with [connect] and [request] time limits, no redirects. */
class CrmTimedHttp(connect: Duration, private val request: Duration) : CrmHttp {
    private val client = HttpClient.newBuilder().connectTimeout(connect).followRedirects(HttpClient.Redirect.NEVER).build()

    override fun post(url: String, headers: Map<String, String>, body: String): CrmHttpReply {
        val builder = HttpRequest.newBuilder(URI.create(url)).timeout(request).POST(HttpRequest.BodyPublishers.ofString(body))
        headers.forEach { (name, value) -> builder.header(name, value) }
        val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        return CrmHttpReply(response.statusCode(), response.body())
    }
}

/** java.net.http client: connect 10 s, request 25 s, no redirects. */
object CrmJavaHttp : CrmHttp by CrmTimedHttp(Duration.ofSeconds(10), Duration.ofSeconds(25))

/** The translation of a template cannot be trusted or could not be made (no translator now, a provider error, an answer that changed the variables). */
class CrmTranslateException(message: String) : Exception(message)

/** Translates the text of a template. Receives text whose placeholders are already protected as tokens and must return the same structure. */
fun interface CrmTranslator {
    fun translate(subject: String, body: String, isHtml: Boolean, source: String, target: String): Pair<String, String>
}

/**
 * What the CRM keeps about the translation: which lead field holds the guest's language and what its values mean. The translator itself
 * (provider, key, model, notes, pauses, limits) is Core's (TRADUCTOR_SERVIDOR_DISENO.md): `text_translation_settings` and the server's.
 */
data class CrmTranslationSettings(
    // Key of the custom lead field that holds the guest's language.
    val languageField: String = "",
    // "Español" -> "es"
    val languageMap: Map<String, String> = emptyMap(),
)

/** What the form of Integraciones > Traduccion asks to save: the CRM's part and the company's translator for Core. */
data class CrmTranslationForm(
    val settings: CrmTranslationSettings,
    // "server" (the translator of the server) or "own" (the company's key).
    val mode: String,
    val provider: String,
    // The new key; null keeps the saved one.
    val apiKey: String?,
    val model: String,
)

/** Cache of translated templates (crm_template_translations). */
interface CrmTranslationCache {
    fun get(language: String, hash: String): Pair<String, String>?
    fun put(language: String, hash: String, subject: String, body: String)
}

/** Automatic translation of email templates into the guest's language (language settings, token protection, cache); the translator is Core's. */
object CrmTranslate {
    val NoField = msg("(ninguno)")

    /** Core's translation service (names, notes, the free text of leads, templates); [CrmServerModule] sets it when the module starts. */
    @Volatile
    var service: TextTranslation? = null

    /** The option of the form -> the key of the provider ("" is the translator of the server, which has no key of the company). */
    val providerLabels = linkedMapOf(
        "" to msg("Traductor del servidor"),
        TranslationProviderIds.Google to msg("Google Cloud Translation (clave propia)"),
        TranslationProviderIds.Claude to msg("IA por API (Claude, clave propia)"),
    )

    private val languageCode = Regex("^[a-z]{2}(-[A-Za-z]{2,4})?$")
    private val token = Regex("⟦(\\d+)⟧")
    private val tagName = Regex("<(/?)([a-zA-Z][a-zA-Z0-9-]*)")
    private val json = Json { ignoreUnknownKeys = true }

    fun isLanguageCode(value: String) = languageCode.matches(value)

    /** "EN", "en_us", "en-US" -> "en", "en", "en-US"; null when it is not a language code. */
    fun normalizeLanguage(value: String): String? {
        val parts = value.trim().replace('_', '-').split('-')
        if (parts.size !in 1..2) return null
        val primary = parts[0].lowercase()
        val normalized = if (parts.size == 2) "$primary-${parts[1]}" else primary
        return normalized.takeIf { isLanguageCode(it) }
    }

    fun sameLanguage(a: String, b: String) = a.substringBefore('-').equals(b.substringBefore('-'), ignoreCase = true)

    /** Language code of the guest from the value of the language field: the map first, else the value itself when it is a code. */
    fun resolveLanguage(value: String?, map: Map<String, String>): String? {
        val text = value?.trim().orEmpty()
        if (text.isEmpty()) return null
        map.entries.firstOrNull { it.key.trim().equals(text, ignoreCase = true) }?.let { return normalizeLanguage(it.value) }
        return normalizeLanguage(text)
    }

    /** Hash of what is translated: editing the subject, the body or the base language changes it. */
    fun contentHash(subject: String, body: String, baseLanguage: String): String =
        MessageDigest.getInstance("SHA-256").digest("$baseLanguage\u0000$subject\u0000$body".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    // ---- Settings ----

    fun load(tenant: Connection): CrmTranslationSettings = tenant.prepareStatement(
        "SELECT language_field, language_map::text FROM crm_settings WHERE id = 1"
    ).use { query ->
        query.executeQuery().use { rows ->
            if (rows.next()) {
                val map = runCatching { json.parseToJsonElement(rows.getString(2)).jsonObject.mapValues { it.value.jsonPrimitive.content } }.getOrDefault(emptyMap())
                CrmTranslationSettings(rows.getString(1), map)
            } else {
                CrmTranslationSettings()
            }
        }
    }

    /** How the company is translated, from Core (`text_translation_settings`); the defaults (the translator of the server) without Core or without the table. */
    fun company(tenant: Connection): CompanyTranslationSettings =
        runCatching { service?.companySettings?.read(tenant) }.getOrNull() ?: CompanyTranslationSettings()

    /** Why the translator of the company can or cannot translate now (Core decides: key, pauses, limits, the server's switch). */
    fun status(tenant: Connection): TranslatorStatus =
        runCatching { service?.status(tenant) }.getOrNull() ?: TranslatorStatus.NotConfigured

    /**
     * The translator of the templates: Core's, which pauses itself after a failure of the provider, counts the characters against the daily
     * limit and uses the key of the company or of the server. Null without Core (tests). Throws [CrmTranslateException] when there is no
     * translator now or it fails (the original goes out); the message never carries a key or the text.
     */
    fun coreTranslator(tenant: Connection): CrmTranslator? = service?.let { core ->
        CrmTranslator { subject, body, isHtml, source, target ->
            try {
                core.translateDocument(tenant, subject, body, isHtml, source, target)
            } catch (failure: Exception) {
                throw CrmTranslateException(failure.message ?: "el traductor fallo")
            } ?: throw CrmTranslateException("no hay traductor disponible ahora")
        }
    }

    private val TranslationLabels = linkedMapOf("languageField" to "Campo del idioma del huesped", "languageMap" to "Equivalencias de idioma")

    private fun translationValues(settings: CrmTranslationSettings) =
        mapOf("languageField" to settings.languageField, "languageMap" to formatLanguageMap(settings.languageMap))

    /**
     * Saves the form in ONE transaction: the translator of the company in Core (its own log row; the key only as "changed") and the language
     * field and its values in the CRM, whose log row says only what is the CRM's. The shape of a key is checked, never against the provider.
     */
    fun save(tenant: Connection, form: CrmTranslationForm, actor: com.ideasdeveloper.bms.server.activity.ActivityActor) {
        val core = service?.companySettings ?: throw CrmValidationException(tr("El traductor del servidor no esta disponible."))
        try {
            CrmAudit.atomically(tenant) {
                val before = load(tenant)
                core.save(tenant, form.mode, form.provider, form.apiKey, form.model, actor)
                val settings = form.settings
                val map = buildJsonObject { settings.languageMap.forEach { (name, code) -> put(name, code) } }.toString()
                tenant.prepareStatement(
                    """
                    INSERT INTO crm_settings (id, language_field, language_map) VALUES (1, ?, CAST(? AS jsonb))
                    ON CONFLICT (id) DO UPDATE SET language_field = EXCLUDED.language_field, language_map = EXCLUDED.language_map, updated_at = CURRENT_TIMESTAMP
                    """.trimIndent()
                ).use { update ->
                    update.setString(1, settings.languageField)
                    update.setString(2, map)
                    update.executeUpdate()
                }
                CrmAudit.settingsChanged(
                    tenant, actor, "Traduccion", "Cambio los ajustes de traduccion del CRM.", translationValues(before), translationValues(settings), TranslationLabels,
                )
            }
        } catch (failure: TranslationSettingsException) {
            throw CrmValidationException(failure.message.orEmpty())
        }
    }

    /** Lead fields that can hold the guest's language: text and lists. */
    fun languageFields(fields: List<CrmField>) = fields.filter { it.type == CrmFieldType.Text || it.type == CrmFieldType.Dropdown }

    /** The option of the form for how the company is translated now. */
    fun providerLabel(core: CompanyTranslationSettings): String =
        (providerLabels[core.provider].takeIf { core.mode == "own" } ?: providerLabels.getValue(""))

    fun toFormValues(settings: CrmTranslationSettings, core: CompanyTranslationSettings, fields: List<CrmField>): Map<String, String> = mapOf(
        "provider" to providerLabel(core),
        "apiKey" to if (core.mode == "own" && core.keySet) CrmMail.SecretMask else "",
        "model" to core.model.ifBlank { TranslationProviderIds.DefaultClaudeModel },
        "languageField" to (languageFields(fields).firstOrNull { it.key == settings.languageField }?.label ?: NoField),
        "languageMap" to formatLanguageMap(settings.languageMap),
    )

    fun formatLanguageMap(map: Map<String, String>) = map.entries.joinToString("\n") { "${it.key} = ${it.value}" }

    /** Lines "Valor = codigo" (blank lines are ignored). */
    fun parseLanguageMap(text: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        text.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
            val name = line.substringBefore('=', "").trim()
            val code = normalizeLanguage(line.substringAfter('=', ""))
            if (!line.contains('=') || name.isEmpty() || name.length > 80 || code == null) {
                throw CrmValidationException(tr("Cada linea de equivalencias va como Valor = codigo (por ejemplo Ingles = en). Revisa: {0}", line))
            }
            result[name] = code
        }
        if (result.size > 100) throw CrmValidationException(tr("Maximo 100 equivalencias de idioma."))
        return result
    }

    /**
     * Applies the form on what is saved: a blank or masked key keeps the saved one; what the form does not send stays as it is. The shape of the
     * key and of the model is checked when it is saved (Core).
     */
    fun merge(current: CrmTranslationSettings, core: CompanyTranslationSettings, values: Map<String, String>, fields: List<CrmField>): CrmTranslationForm {
        val chosen = providerLabels.entries.firstOrNull { it.value == values["provider"] }?.key
        val provider = chosen ?: core.provider.takeIf { core.mode == "own" }.orEmpty()
        val key = values["apiKey"]?.trim()?.takeIf { it.isNotEmpty() && !CrmSecrets.isPlaceholder(it) }
        // A form without the model (a read-only field that is not sent) keeps the saved one.
        val model = values["model"]?.trim()?.takeIf { it != TranslationProviderIds.DefaultClaudeModel }.let { it ?: if ("model" in values) "" else core.model }
        val field = languageFields(fields).firstOrNull { it.label == values["languageField"] || it.answersTo(values["languageField"].orEmpty()) }?.key.orEmpty()
        return CrmTranslationForm(
            CrmTranslationSettings(field, parseLanguageMap(values["languageMap"].orEmpty())),
            if (provider.isEmpty()) "server" else "own", provider, key, model,
        )
    }

    // ---- Protecting placeholders ----

    /** Replaces each {placeholder} with an opaque token ⟦n⟧; [found] collects the originals in order. */
    fun protect(text: String, found: MutableList<String>): String =
        CrmMail.placeholder.replace(text) { match ->
            found += match.value
            "⟦${found.size - 1}⟧"
        }

    /** Puts the original placeholders back; null when a token is unknown. */
    fun restore(text: String, found: List<String>): String? {
        var unknown = false
        val restored = token.replace(text) { match ->
            val original = found.getOrNull(match.groupValues[1].toInt())
            if (original == null) unknown = true
            original ?: ""
        }
        return restored.takeUnless { unknown }
    }

    private fun tokens(text: String) = token.findAll(text).map { it.value }.sorted().toList()
    private fun tags(text: String) = tagName.findAll(text).map { it.groupValues[1] + it.groupValues[2].lowercase() }.sorted().toList()

    /** The translation keeps every token and the same HTML tags (same names and counts) as the source. */
    fun isValid(source: String, translated: String) = translated.isNotBlank() && tokens(source) == tokens(translated) && tags(source) == tags(translated)

    /**
     * Translates [subject] and [body] with [translator]: placeholders are protected first, so the translator never sees
     * lead data, and the result is checked. Throws [CrmTranslateException] when the answer cannot be trusted.
     */
    fun translateTemplate(translator: CrmTranslator, subject: String, body: String, source: String, target: String): Pair<String, String> {
        val found = mutableListOf<String>()
        val protectedSubject = protect(subject, found)
        val protectedBody = protect(body, found)
        val isHtml = Regex("<[a-zA-Z][^>]*>").containsMatchIn(body)
        val (translatedSubject, translatedBody) = translator.translate(protectedSubject, protectedBody, isHtml, source, target)
        if (!isValid(protectedSubject, translatedSubject) || !isValid(protectedBody, translatedBody)) {
            throw CrmTranslateException("la traduccion cambio las variables o el formato")
        }
        val subjectBack = restore(translatedSubject, found)
        val bodyBack = restore(translatedBody, found)
        if (subjectBack == null || bodyBack == null) throw CrmTranslateException("la traduccion cambio las variables")
        // A translator must not invent variables of its own.
        if (CrmMail.placeholder.findAll(subjectBack + bodyBack).count() != CrmMail.placeholder.findAll(subject + body).count()) {
            throw CrmTranslateException("la traduccion cambio las variables")
        }
        return subjectBack.replace(Regex("[\\r\\n]+"), " ").trim() to bodyBack
    }

    // ---- Cache (crm_template_translations) ----

    fun cache(tenant: Connection, templateId: UUID): CrmTranslationCache = object : CrmTranslationCache {
        override fun get(language: String, hash: String): Pair<String, String>? = tenant.prepareStatement(
            "SELECT subject, body FROM crm_template_translations WHERE template_id = ? AND language = ? AND content_hash = ?"
        ).use { query ->
            query.setObject(1, templateId)
            query.setString(2, language)
            query.setString(3, hash)
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) to rows.getString(2) else null }
        }

        override fun put(language: String, hash: String, subject: String, body: String) {
            tenant.prepareStatement(
                "INSERT INTO crm_template_translations (template_id, language, content_hash, subject, body) VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING"
            ).use { insert ->
                insert.setObject(1, templateId)
                insert.setString(2, language)
                insert.setString(3, hash)
                insert.setString(4, subject)
                insert.setString(5, body)
                insert.executeUpdate()
            }
        }
    }

    fun clearCache(tenant: Connection, templateId: UUID) {
        tenant.prepareStatement("DELETE FROM crm_template_translations WHERE template_id = ?").use { it.setObject(1, templateId); it.executeUpdate() }
    }
}
