package com.ideasdeveloper.bms.app.features.shell.data

import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.session.SessionExpiry
import com.ideasdeveloper.bms.app.core.version.installAppVersionHeader
import com.ideasdeveloper.bms.ui.UiHomeSummaries
import com.ideasdeveloper.bms.ui.UiJson
import com.ideasdeveloper.bms.ui.UiSummarySelection
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

// Resultado de pedir los resumenes. [NotFound] con la consulta normal es un servidor anterior al Core 0.20.0; con ?company= es una
// empresa que ya no esta disponible.
sealed interface HomeSummariesLoad {
    data class Loaded(val summaries: UiHomeSummaries) : HomeSummariesLoad

    data object NotFound : HomeSummariesLoad

    // 429: el servidor ya tiene una peticion igual en curso; se reintenta solo en un momento.
    data class Busy(val message: String) : HomeSummariesLoad

    data class Failed(val message: String) : HomeSummariesLoad
}

// Resultado de guardar la eleccion. [TooMany] es el 422 too_many_summaries.
sealed interface HomeSummariesSave {
    data object Saved : HomeSummariesSave

    data object TooMany : HomeSummariesSave

    data class Failed(val message: String) : HomeSummariesSave
}

// Cliente de los resumenes de la vista principal (Core 0.20.0): GET /home/summaries y PUT /home/summaries/selection.
class HomeSummariesApi(serverUrl: String) {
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

    // [companyCode] es la empresa de la sesion (cabecera X-Company-Code); [query] elige la empresa de la respuesta como en la barra lateral.
    suspend fun load(accessToken: String, companyCode: String?, query: SidebarQuery): HomeSummariesLoad {
        try {
            val response = client.get("$baseUrl/home/summaries") {
                bearerAuth(accessToken)
                companyCode?.takeIf { it.isNotBlank() }?.let { header("X-Company-Code", it) }
                when (query) {
                    SidebarQuery.Default -> Unit
                    is SidebarQuery.Company -> parameter("company", query.code)
                    SidebarQuery.All -> parameter("companies", "all")
                }
            }
            val text = response.bodyAsText()
            return when {
                response.status.isSuccess() -> HomeSummariesLoad.Loaded(UiJson.decodeFromString(UiHomeSummaries.serializer(), text))
                response.status == HttpStatusCode.NotFound -> HomeSummariesLoad.NotFound
                response.status == HttpStatusCode.TooManyRequests ->
                    HomeSummariesLoad.Busy(errorMessage(text) ?: tr("No se pudieron cargar los resúmenes."))
                else -> HomeSummariesLoad.Failed(errorMessage(text) ?: tr("No se pudieron cargar los resúmenes."))
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Throwable) {
            return HomeSummariesLoad.Failed(tr("No se pudieron cargar los resúmenes."))
        }
    }

    // Guarda los ids que la persona quiere ver, en orden. Restablecer = mandar los ids predeterminados del catalogo.
    suspend fun saveSelection(accessToken: String, companyCode: String?, ids: List<String>): HomeSummariesSave {
        try {
            val response = client.put("$baseUrl/home/summaries/selection") {
                bearerAuth(accessToken)
                companyCode?.takeIf { it.isNotBlank() }?.let { header("X-Company-Code", it) }
                contentType(ContentType.Application.Json)
                setBody(UiJson.encodeToString(UiSummarySelection.serializer(), UiSummarySelection(ids)))
            }
            if (response.status.isSuccess()) return HomeSummariesSave.Saved
            if (response.status == HttpStatusCode.UnprocessableEntity) return HomeSummariesSave.TooMany
            return HomeSummariesSave.Failed(errorMessage(response.bodyAsText()) ?: tr("No se pudo guardar la elección."))
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Throwable) {
            return HomeSummariesSave.Failed(tr("No se pudo comunicar con el servidor."))
        }
    }

    fun close() {
        client.close()
    }

    private fun errorMessage(text: String): String? =
        runCatching { Json.parseToJsonElement(text).jsonObject["message"] }.getOrNull()
            .let { it as? JsonPrimitive }?.contentOrNull?.takeIf { it.isNotBlank() }
}
