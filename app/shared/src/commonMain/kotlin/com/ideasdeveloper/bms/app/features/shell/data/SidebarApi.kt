package com.ideasdeveloper.bms.app.features.shell.data

import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.session.SessionExpiry
import com.ideasdeveloper.bms.app.core.version.installAppVersionHeader
import com.ideasdeveloper.bms.ui.UiJson
import com.ideasdeveloper.bms.ui.UiSidebar
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

// Que pide la app a GET /modules/navigation: la empresa de la sesion (sin parametros), una empresa o todas.
sealed interface SidebarQuery {
    data object Default : SidebarQuery

    // ?company=<codigo>
    data class Company(val code: String) : SidebarQuery

    // ?companies=all
    data object All : SidebarQuery
}

// Resultado de pedir la barra lateral. [NotFound] es un 404: con la consulta normal es un servidor anterior al Core 0.19.0
// (la app sigue con la rejilla); con ?company= es una empresa que ya no esta disponible.
sealed interface SidebarLoad {
    data class Loaded(val sidebar: UiSidebar) : SidebarLoad

    data object NotFound : SidebarLoad

    data class Failed(val message: String) : SidebarLoad
}

// Cliente de la barra lateral de navegacion (Core 0.19.0).
class SidebarApi(serverUrl: String) {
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

    // [companyCode] es la empresa de la sesion (cabecera X-Company-Code); una sesion de servidor fuera de su espacio no la tiene.
    suspend fun load(accessToken: String, companyCode: String?, query: SidebarQuery): SidebarLoad {
        try {
            val response = client.get("$baseUrl/modules/navigation") {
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
                response.status.isSuccess() -> SidebarLoad.Loaded(UiJson.decodeFromString(UiSidebar.serializer(), text))
                response.status == HttpStatusCode.NotFound -> SidebarLoad.NotFound
                else -> {
                    val message = runCatching { Json.parseToJsonElement(text).jsonObject["message"] }.getOrNull()
                        .let { it as? JsonPrimitive }?.contentOrNull
                    SidebarLoad.Failed(message?.takeIf { it.isNotBlank() } ?: tr("No se pudo cargar el menú."))
                }
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Throwable) {
            return SidebarLoad.Failed(tr("No se pudo cargar el menú."))
        }
    }

    fun close() {
        client.close()
    }
}
