package com.ideasdeveloper.bms.server.translation

import com.ideasdeveloper.bms.server.i18n.BaseTranslation
import com.ideasdeveloper.bms.server.i18n.msg
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** The answer of a provider: status and body (never logged: it may echo text of clients). */
data class TranslationHttpReply(val status: Int, val body: String)

/** HTTP behind an interface (tests use fakes). */
fun interface TranslationHttp {
    fun post(url: String, headers: Map<String, String>, body: String): TranslationHttpReply
}

/** java.net.http client with [connect] and [request] time limits, no redirects. */
class TimedTranslationHttp(connect: Duration, private val request: Duration) : TranslationHttp {
    private val client = HttpClient.newBuilder().connectTimeout(connect).followRedirects(HttpClient.Redirect.NEVER).build()

    override fun post(url: String, headers: Map<String, String>, body: String): TranslationHttpReply {
        val builder = HttpRequest.newBuilder(URI.create(url)).timeout(request).POST(HttpRequest.BodyPublishers.ofString(body))
        headers.forEach { (name, value) -> builder.header(name, value) }
        val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        return TranslationHttpReply(response.statusCode(), response.body())
    }
}

object TranslationHttps {
    /** connect 10 s, request 25 s, no redirects: names, notes and templates. */
    val Default: TranslationHttp = TimedTranslationHttp(Duration.ofSeconds(10), Duration.ofSeconds(25))

    /** connect 5 s, request 15 s: the free text of records, so one call never takes much more than the time left of a run of the job. */
    val Intake: TranslationHttp = TimedTranslationHttp(Duration.ofSeconds(5), Duration.ofSeconds(15))
}

/**
 * The provider itself failed (network, HTTP 401/403/429/5xx, a key it refuses, an account without balance): the translator pauses for a while.
 * A text it could not handle is [com.ideasdeveloper.bms.server.i18n.TextRejectedException] instead, which pauses nothing. The message never
 * carries the key, client text or the body of the answer.
 */
class TranslationProviderException(message: String) : Exception(message)

object TranslationProviderIds {
    const val Google = "google"
    const val Claude = "anthropic"
    const val DefaultClaudeModel = "claude-haiku-5-5"

    /** Provider id -> name shown to people. */
    val labels: Map<String, String> = linkedMapOf(Google to "Google Cloud Translation", Claude to msg("IA por API (Claude)"))

    fun isProvider(id: String?): Boolean = id == Google || id == Claude
}

/** A provider of machine translation with a key: the three ways Core asks for text. */
interface MachineTranslator {
    /** Short texts written by staff, from [source] to [target]; same size and order. */
    fun texts(texts: List<String>, source: String, target: String): List<String>

    /** Free text of records (already masked) to [target]; the provider detects the source. Same size and order. */
    fun toBase(texts: List<String>, target: String): List<BaseTranslation>

    /** A template: [subject] and [body] with their variables hidden as tokens (⟦n⟧), which must come back untouched. */
    fun document(subject: String, body: String, isHtml: Boolean, source: String, target: String): Pair<String, String>
}

private val errorJson = Json { ignoreUnknownKeys = true }

/** "<provider> answered HTTP <status>": nothing of the body is kept (it may echo the text sent). */
internal fun httpError(provider: String, reply: TranslationHttpReply): TranslationProviderException =
    TranslationProviderException("$provider respondio HTTP ${reply.status}")

internal fun decodeEntities(text: String) =
    text.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")

internal fun escapeHtml(text: String) =
    text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

/** The `error.message` of an answer of a provider, for deciding what it means (never shown nor logged). */
internal fun errorMessage(reply: TranslationHttpReply): String? = runCatching {
    when (val error = errorJson.parseToJsonElement(reply.body).jsonObject["error"]) {
        is JsonObject -> error["message"]?.jsonPrimitive?.contentOrNull
        is JsonPrimitive -> error.contentOrNull
        else -> null
    }
}.getOrNull()

private val languageCode = Regex("^[a-z]{2}(-[A-Za-z]{2,4})?$")

/** "EN", "en_us", "en-US" -> "en", "en", "en-US"; null when it is not a language code (or "und"). */
internal fun detectedLanguage(value: String): String? {
    val parts = value.trim().replace('_', '-').split('-')
    if (parts.size !in 1..2) return null
    val primary = parts[0].lowercase()
    val normalized = if (parts.size == 2) "$primary-${parts[1]}" else primary
    return normalized.takeIf { languageCode.matches(it) && it != "und" }
}
