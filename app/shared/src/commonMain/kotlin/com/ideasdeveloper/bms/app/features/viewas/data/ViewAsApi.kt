package com.ideasdeveloper.bms.app.features.viewas.data

import com.ideasdeveloper.bms.ViewAsRequest
import com.ideasdeveloper.bms.ViewAsStatus
import com.ideasdeveloper.bms.ViewAsTargetsResponse
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.session.SessionExpiry
import com.ideasdeveloper.bms.app.core.version.installAppVersionHeader
import com.ideasdeveloper.bms.app.features.auth.data.LoginResponse
import com.ideasdeveloper.bms.app.features.company.data.CompanyErrorResponse
import com.ideasdeveloper.bms.app.features.viewas.viewAsErrorMessage
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json

/**
 * Cliente de «ver como otro usuario» (Core 0.21.0). Las rutas de empresa usan la sesion de quien mira (Authorization y
 * X-Company-Code); las del servidor, una sesion de servidor y la empresa en la ruta. Nunca se registran tokens.
 */
class ViewAsApi(serverUrl: String) {
    private val baseUrl = serverUrl.trim().trimEnd('/')

    init {
        Url(baseUrl)
    }

    private val client = HttpClient {
        installAppVersionHeader()
        expectSuccess = false
        followRedirects = false
        install(SessionExpiry)
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
        install(HttpTimeout) {
            requestTimeoutMillis = 20_000
            connectTimeoutMillis = 10_000
        }
    }

    // Usuarios a los que la sesion puede ver como otros. Con [serverCompany] va por la ruta del servidor para esa empresa.
    suspend fun targets(accessToken: String, companyCode: String?, serverCompany: String? = null): ViewAsTargetsResponse =
        call(tr("No se pudo cargar la lista de usuarios.")) {
            if (serverCompany != null) {
                client.get("$baseUrl/server/companies/${serverCompany.encodeURLPathPart()}/view-as/targets") { bearerAuth(accessToken) }
            } else {
                client.get("$baseUrl/companies/me/view-as/targets") {
                    bearerAuth(accessToken)
                    companyCode?.let { header("X-Company-Code", it) }
                }
            }
        }

    // Abre la observacion: la respuesta es la sesion completa del observado (con su propio token y `viewAs`).
    suspend fun start(accessToken: String, companyCode: String?, serverCompany: String?, userId: String): LoginResponse =
        call(tr("No se pudo abrir la vista de ese usuario.")) {
            if (serverCompany != null) {
                client.post("$baseUrl/server/companies/${serverCompany.encodeURLPathPart()}/view-as") {
                    bearerAuth(accessToken)
                    contentType(ContentType.Application.Json)
                    setBody(ViewAsRequest(userId))
                }
            } else {
                client.post("$baseUrl/companies/me/view-as") {
                    bearerAuth(accessToken)
                    companyCode?.let { header("X-Company-Code", it) }
                    contentType(ContentType.Application.Json)
                    setBody(ViewAsRequest(userId))
                }
            }
        }

    // Estado con el token de la sesion: activo solo con el de una observacion.
    suspend fun status(accessToken: String, companyCode: String?): ViewAsStatus = call(tr("No se pudo comprobar la vista.")) {
        client.get("$baseUrl/companies/me/view-as") {
            bearerAuth(accessToken)
            companyCode?.let { header("X-Company-Code", it) }
        }
    }

    // Termina la observacion en el servidor (204). Si falla, la observacion caduca sola: no se bloquea la salida.
    suspend fun exit(accessToken: String, companyCode: String?) {
        try {
            client.post("$baseUrl/companies/me/view-as/exit") {
                bearerAuth(accessToken)
                companyCode?.let { header("X-Company-Code", it) }
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Throwable) {
            // Sin red: igual se vuelve a la sesion de origen.
        }
    }

    private suspend inline fun <reified T> call(failure: String, request: () -> HttpResponse): T {
        try {
            val response = request()
            if (response.status.isSuccess()) return response.body()
            val error = runCatching { response.body<CompanyErrorResponse>() }.getOrNull()
            throw ViewAsException(viewAsErrorMessage(error?.code) ?: error?.message ?: failure, code = error?.code, status = response.status.value)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: ViewAsException) {
            throw exception
        } catch (_: Throwable) {
            throw ViewAsException(tr("No se pudo comunicar con el servidor."), network = true)
        }
    }

    fun close() {
        client.close()
    }
}

class ViewAsException(message: String, val code: String? = null, val status: Int? = null, val network: Boolean = false) : Exception(message)

internal suspend inline fun <T> ViewAsApi.use(block: (ViewAsApi) -> T): T = try {
    block(this)
} finally {
    close()
}
