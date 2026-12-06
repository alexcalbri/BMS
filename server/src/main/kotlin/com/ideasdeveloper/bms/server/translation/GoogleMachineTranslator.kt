package com.ideasdeveloper.bms.server.translation

import com.ideasdeveloper.bms.server.i18n.BaseTranslation
import com.ideasdeveloper.bms.server.i18n.TextRejectedException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder

/**
 * Google Cloud Translation (v2). The key always travels in a header, never in the URL (URLs end up in logs). Any error of Google pauses the
 * translator ([TranslationProviderException]: it answers 400 to a wrong key too), except a request too large, which is about THESE texts.
 */
class GoogleMachineTranslator(private val http: TranslationHttp, private val apiKey: String) : MachineTranslator {
    private val json = Json { ignoreUnknownKeys = true }
    private val token = Regex("⟦(\\d+)⟧")

    private fun enc(value: String) = URLEncoder.encode(value, Charsets.UTF_8)

    private fun post(form: String): TranslationHttpReply = try {
        http.post(
            Url,
            mapOf("Content-Type" to "application/x-www-form-urlencoded", "Accept" to "application/json", "X-goog-api-key" to apiKey),
            form,
        )
    } catch (failure: Exception) {
        throw TranslationProviderException("no se pudo contactar a Google")
    }

    // Each element of data.translations: its text and the language Google detected (when it did).
    private fun items(reply: TranslationHttpReply, expected: Int) =
        runCatching { json.parseToJsonElement(reply.body).jsonObject["data"]!!.jsonObject["translations"]!!.jsonArray.map { it.jsonObject } }
            .getOrNull()?.takeIf { it.size == expected }

    override fun texts(texts: List<String>, source: String, target: String): List<String> {
        val form = (texts.map { "q" to it } + listOf("source" to source.substringBefore('-'), "target" to target, "format" to "text"))
            .joinToString("&") { "${it.first}=${enc(it.second)}" }
        val reply = post(form)
        if (reply.status !in 200..299) throw httpError("Google", reply)
        val items = items(reply, texts.size) ?: throw TranslationProviderException("Google respondio algo inesperado")
        return items.map { item ->
            decodeEntities(item["translatedText"]?.jsonPrimitive?.contentOrNull ?: throw TranslationProviderException("Google respondio algo inesperado"))
        }
    }

    // Google detects the source language by itself (no `source`).
    override fun toBase(texts: List<String>, target: String): List<BaseTranslation> {
        val form = (texts.map { "q" to it } + listOf("target" to target, "format" to "text")).joinToString("&") { "${it.first}=${enc(it.second)}" }
        val reply = post(form)
        // Google answers 400 to a wrong key too: any error of Google pauses it, except a request too large.
        if (reply.status == 413) throw TextRejectedException("Google rechazo la peticion (HTTP 413)")
        if (reply.status !in 200..299) throw httpError("Google", reply)
        val items = items(reply, texts.size) ?: throw TextRejectedException("Google respondio algo inesperado")
        return items.map { item ->
            val text = item["translatedText"]?.jsonPrimitive?.contentOrNull ?: throw TextRejectedException("Google respondio algo inesperado")
            BaseTranslation(decodeEntities(text), item["detectedSourceLanguage"]?.jsonPrimitive?.contentOrNull?.let(::detectedLanguage))
        }
    }

    override fun document(subject: String, body: String, isHtml: Boolean, source: String, target: String): Pair<String, String> {
        // HTML mode: tokens inside the body are wrapped so Google leaves them alone; the subject goes as escaped text.
        val wrapped = token.replace(body) { "<span class=\"notranslate\">${it.value}</span>" }
        val form = listOf(
            "q" to if (isHtml) escapeHtml(subject) else subject,
            "q" to if (isHtml) wrapped else body,
            "source" to source.substringBefore('-'),
            "target" to target,
            "format" to if (isHtml) "html" else "text",
        ).joinToString("&") { "${it.first}=${enc(it.second)}" }
        val reply = post(form)
        if (reply.status !in 200..299) throw httpError("Google", reply)
        val translations = runCatching {
            json.parseToJsonElement(reply.body).jsonObject["data"]!!.jsonObject["translations"]!!.jsonArray.map { it.jsonObject["translatedText"]!!.jsonPrimitive.content }
        }.getOrNull()?.takeIf { it.size == 2 } ?: throw TranslationProviderException("Google respondio algo inesperado")
        val translatedBody = Regex("<span[^>]*>\\s*(⟦\\d+⟧)\\s*</span>").replace(translations[1]) { it.groupValues[1] }
        return decodeEntities(translations[0]) to if (isHtml) translatedBody else decodeEntities(translatedBody)
    }

    private companion object {
        const val Url = "https://translation.googleapis.com/language/translate/v2"
    }
}
