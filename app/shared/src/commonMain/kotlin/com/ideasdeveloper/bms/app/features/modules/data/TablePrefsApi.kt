package com.ideasdeveloper.bms.app.features.modules.data

import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.session.SessionExpiry
import com.ideasdeveloper.bms.app.core.version.installAppVersionHeader
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Orden de columnas y grupos de una tabla agrupada, por usuario: `PUT /ui/table-prefs/{prefsId}` con
 * `{"columns":[claves],"groups":[ids]}`. Las listas vacias vuelven al orden por defecto. Es generico: [prefsId] lo da la tabla.
 */
class TablePrefsApi(serverUrl: String) {
    private val baseUrl = serverUrl.trim().trimEnd('/')

    init {
        Url(baseUrl)
    }

    private val client = HttpClient {
        installAppVersionHeader()
        expectSuccess = false
        followRedirects = false
        install(SessionExpiry)
        install(HttpTimeout) {
            requestTimeoutMillis = 20_000
            connectTimeoutMillis = 10_000
        }
    }

    // Lanza ModuleException con el motivo si el servidor no lo acepta.
    suspend fun save(accessToken: String, companyCode: String, prefsId: String, columns: List<String>, groups: List<String>) {
        val body = JsonObject(
            mapOf(
                "columns" to JsonArray(columns.map { JsonPrimitive(it) }),
                "groups" to JsonArray(groups.map { JsonPrimitive(it) }),
            ),
        ).toString()
        try {
            val response = client.put("$baseUrl/ui/table-prefs/${prefsId.encodeURLPathPart()}") {
                bearerAuth(accessToken)
                header("X-Company-Code", companyCode)
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            if (response.status.isSuccess()) return
            val message = runCatching { Json.parseToJsonElement(response.bodyAsText()).jsonObject["message"] }.getOrNull()
                .let { it as? JsonPrimitive }?.contentOrNull
            throw ModuleException(message?.takeIf { it.isNotBlank() } ?: tr("No se pudo guardar el orden de la tabla."))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: ModuleException) {
            throw exception
        } catch (_: Exception) {
            throw ModuleException(tr("No se pudo comunicar con el servidor."))
        }
    }

    fun close() {
        client.close()
    }
}
