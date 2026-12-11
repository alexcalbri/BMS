package com.ideasdeveloper.bms.app.features.printing.data

import com.ideasdeveloper.bms.app.core.session.SessionExpiry
import com.ideasdeveloper.bms.app.core.version.installAppVersionHeader
import com.ideasdeveloper.bms.ui.UiJson
import com.ideasdeveloper.bms.ui.UiPrintTargets
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Url
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

// Destinos de impresión que declaran los módulos y si el usuario puede configurar las impresoras de este equipo
// (GET /modules/print-targets). Solo lectura: no guarda nada en el servidor.
class PrintTargetsApi(serverUrl: String) {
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
            requestTimeoutMillis = 15_000
            connectTimeoutMillis = 8_000
        }
    }

    // Null si el servidor es antiguo (sin la ruta), no responde o la respuesta no se entiende.
    suspend fun targets(accessToken: String, companyCode: String): UiPrintTargets? = try {
        val response = client.get("$baseUrl/modules/print-targets") {
            bearerAuth(accessToken)
            header("X-Company-Code", companyCode)
        }
        if (response.status.isSuccess()) UiJson.decodeFromString(UiPrintTargets.serializer(), response.bodyAsText()) else null
    } catch (exception: CancellationException) {
        throw exception
    } catch (_: Throwable) {
        null
    }

    fun close() {
        client.close()
    }
}

// Copia en memoria de la última respuesta (un minuto) para no pedir los destinos en cada impresión; la pantalla de impresoras la fuerza.
object PrintTargetsCache {
    private const val TtlSeconds = 60L
    private var key: String? = null
    private var mark: TimeMark? = null
    private var value: UiPrintTargets? = null

    suspend fun get(serverUrl: String, accessToken: String, companyCode: String, force: Boolean = false): UiPrintTargets? {
        val wanted = "$serverUrl|$companyCode|$accessToken"
        val cached = value
        val age = mark?.elapsedNow()
        if (!force && cached != null && key == wanted && age != null && age < TtlSeconds.seconds) return cached
        val api = PrintTargetsApi(serverUrl)
        val fresh = try {
            api.targets(accessToken, companyCode)
        } finally {
            api.close()
        }
        key = wanted
        value = fresh
        mark = TimeSource.Monotonic.markNow()
        return fresh
    }

    // Al cambiar de sesión no debe quedar nada del usuario anterior.
    fun clear() {
        key = null
        value = null
        mark = null
    }
}
