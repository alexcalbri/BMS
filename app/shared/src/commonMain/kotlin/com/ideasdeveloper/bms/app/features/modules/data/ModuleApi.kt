package com.ideasdeveloper.bms.app.features.modules.data

import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.version.installAppVersionHeader
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.parameter
import io.ktor.client.request.put
import io.ktor.client.request.request
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpMethod
import io.ktor.http.isSuccess
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import com.ideasdeveloper.bms.app.core.session.SessionExpiry
import com.ideasdeveloper.bms.app.features.viewas.viewAsErrorMessage
import com.ideasdeveloper.bms.ui.UiAutosaveProtocol
import com.ideasdeveloper.bms.ui.UiFormSaved
import com.ideasdeveloper.bms.ui.UiJson
import com.ideasdeveloper.bms.ui.UiPrint
import com.ideasdeveloper.bms.ui.UiPrintReport
import com.ideasdeveloper.bms.ui.UiPrintResult
import com.ideasdeveloper.bms.ui.UiRequest
import com.ideasdeveloper.bms.ui.UiScreen
import com.ideasdeveloper.bms.ui.UiSuggestions
import com.ideasdeveloper.bms.ui.UiFileRef
import io.ktor.client.plugins.timeout
import io.ktor.http.encodeURLParameter
import io.ktor.http.encodeURLPathPart
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Cliente HTTP para consultar metadata de modulos server-driven.
class ModuleApi(serverUrl: String) {
    // Normaliza la URL base configurada durante el login.
    private val baseUrl = serverUrl.trim().trimEnd('/')

    init {
        // Valida que la URL sea parseable antes de construir endpoints.
        Url(baseUrl)
    }

    // Cliente Ktor ligero para obtener definiciones de modulo.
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

    // Cliente para imagenes externas; se crea solo si una pantalla las usa.
    private val lazyImageClient = lazy {
        HttpClient {
            expectSuccess = false
            install(HttpTimeout) {
                requestTimeoutMillis = 20_000
                connectTimeoutMillis = 10_000
            }
        }
    }
    private val imageClient by lazyImageClient

    // Carga la definicion que la UI generica usara para presentar el modulo.
    suspend fun metadata(moduleId: String): ModuleDefinition {
        try {
            val response = client.get("$baseUrl/modules/$moduleId/metadata")
            if (response.status == HttpStatusCode.OK) {
                return response.body()
            }
            throw ModuleException(tr("El servidor no encontró el módulo."))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: ModuleException) {
            throw exception
        } catch (_: Throwable) {
            throw ModuleException(tr("No se pudo cargar el módulo desde el servidor."))
        }
    }

    // [emailState] filtra por el estado del correo: verified, unverified o unknown (sin estado); null = todos.
    suspend fun customers(accessToken: String, companyCode: String, emailState: String? = null): CustomersResponse {
        try {
            val response = client.get("$baseUrl/modules/clientes/customers") {
                bearerAuth(accessToken)
                header("X-Company-Code", companyCode)
                if (!emailState.isNullOrBlank()) parameter("emailState", emailState)
            }
            if (response.status == HttpStatusCode.OK) return response.body()
            throw ModuleException(tr("No se pudieron cargar los clientes."))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: ModuleException) {
            throw exception
        } catch (_: Throwable) {
            throw ModuleException(tr("No se pudo comunicar con el servidor."))
        }
    }

    // Historial del cliente: cambios en Clientes y lo que aportan los demas modulos instalados.
    suspend fun customerHistory(accessToken: String, companyCode: String, customerId: String): List<CustomerHistoryEntry> {
        try {
            val response = client.get("$baseUrl/modules/clientes/customers/$customerId/history") {
                bearerAuth(accessToken)
                header("X-Company-Code", companyCode)
            }
            if (response.status == HttpStatusCode.OK) return response.body<CustomerHistoryResponse>().entries
            throw ModuleException(tr("No se pudo cargar el historial del cliente."))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: ModuleException) {
            throw exception
        } catch (_: Throwable) {
            throw ModuleException(tr("No se pudo comunicar con el servidor."))
        }
    }

    suspend fun createCustomer(accessToken: String, companyCode: String, request: CreateCustomerRequest): CustomerResponse {
        try {
            val response = client.post("$baseUrl/modules/clientes/customers") {
                bearerAuth(accessToken)
                header("X-Company-Code", companyCode)
                contentType(ContentType.Application.Json)
                setBody(request)
            }
            if (response.status == HttpStatusCode.Created) return response.body()
            throw ModuleException(tr("No se pudo crear el cliente. Verifica nombre, correo y teléfono."))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: ModuleException) {
            throw exception
        } catch (_: Throwable) {
            throw ModuleException(tr("No se pudo comunicar con el servidor."))
        }
    }

    suspend fun updateCustomer(accessToken: String, companyCode: String, customerId: String, request: CreateCustomerRequest): CustomerResponse {
        try {
            val response = client.put("$baseUrl/modules/clientes/customers/$customerId") {
                bearerAuth(accessToken)
                header("X-Company-Code", companyCode)
                contentType(ContentType.Application.Json)
                setBody(request)
            }
            if (response.status == HttpStatusCode.OK) return response.body()
            throw ModuleException(tr("No se pudo actualizar el cliente."))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: ModuleException) {
            throw exception
        } catch (_: Throwable) {
            throw ModuleException(tr("No se pudo comunicar con el servidor."))
        }
    }

    suspend fun deleteCustomer(accessToken: String, companyCode: String, customerId: String) {
        try {
            val response = client.delete("$baseUrl/modules/clientes/customers/$customerId") {
                bearerAuth(accessToken)
                header("X-Company-Code", companyCode)
            }
            if (response.status == HttpStatusCode.NoContent) return
            throw ModuleException(tr("No se pudo eliminar el cliente."))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: ModuleException) {
            throw exception
        } catch (_: Throwable) {
            throw ModuleException(tr("No se pudo comunicar con el servidor."))
        }
    }

    suspend fun customerFields(accessToken: String, companyCode: String): CustomerFieldsResponse {
        try {
            val response = client.get("$baseUrl/modules/clientes/fields") {
                bearerAuth(accessToken)
                header("X-Company-Code", companyCode)
            }
            if (response.status == HttpStatusCode.OK) return response.body()
            throw ModuleException(tr("No se pudieron cargar los campos dinámicos."))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: ModuleException) {
            throw exception
        } catch (_: Throwable) {
            throw ModuleException(tr("No se pudo comunicar con el servidor."))
        }
    }

    suspend fun createCustomerField(accessToken: String, companyCode: String, request: CreateCustomerFieldRequest): CustomerFieldResponse {
        try {
            val response = client.post("$baseUrl/modules/clientes/fields") {
                bearerAuth(accessToken)
                header("X-Company-Code", companyCode)
                contentType(ContentType.Application.Json)
                setBody(request)
            }
            if (response.status == HttpStatusCode.Created) return response.body()
            throw ModuleException(tr("No se pudo crear el campo dinámico."))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: ModuleException) {
            throw exception
        } catch (_: Throwable) {
            throw ModuleException(tr("No se pudo comunicar con el servidor."))
        }
    }

    // Campos de Clientes con secciones y traducciones (servidor con Clientes 0.16.0). Los mensajes de error los trae el servidor, ya en el idioma de quien mira.
    private suspend fun fieldsCall(method: HttpMethod, path: String, accessToken: String, companyCode: String, body: String? = null): String {
        try {
            val response = client.request("$baseUrl/modules/clientes/$path") {
                this.method = method
                bearerAuth(accessToken)
                header("X-Company-Code", companyCode)
                if (body != null) {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            }
            val text = response.bodyAsText()
            if (response.status.isSuccess()) return text
            val error = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
            viewAsErrorMessage((error?.get("code") as? JsonPrimitive)?.contentOrNull)?.let { throw ModuleException(it) }
            throw ModuleException((error?.get("message") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: tr("No se pudo guardar el cambio."))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: ModuleException) {
            throw exception
        } catch (_: Throwable) {
            throw ModuleException(tr("No se pudo comunicar con el servidor."))
        }
    }

    suspend fun updateCustomerField(accessToken: String, companyCode: String, fieldId: String, request: UpdateCustomerFieldRequest): CustomerFieldResponse =
        Json { ignoreUnknownKeys = true }.decodeFromString(
            fieldsCall(HttpMethod.Put, "fields/$fieldId", accessToken, companyCode, Json.encodeToString(UpdateCustomerFieldRequest.serializer(), request)),
        )

    suspend fun deleteCustomerField(accessToken: String, companyCode: String, fieldId: String) {
        fieldsCall(HttpMethod.Delete, "fields/$fieldId", accessToken, companyCode)
    }

    // Crea ([sectionId] null) o renombra una seccion de campos; devuelve la seccion guardada (con el aviso si no se pudo traducir).
    suspend fun saveCustomerFieldSection(accessToken: String, companyCode: String, sectionId: String?, request: SaveCustomerFieldSectionRequest): CustomerFieldSectionResponse =
        Json { ignoreUnknownKeys = true }.decodeFromString(
            fieldsCall(
                if (sectionId == null) HttpMethod.Post else HttpMethod.Put,
                if (sectionId == null) "field-sections" else "field-sections/$sectionId",
                accessToken, companyCode, Json.encodeToString(SaveCustomerFieldSectionRequest.serializer(), request),
            ),
        )

    // Sube o baja una seccion un lugar; devuelve las secciones en su nuevo orden.
    suspend fun moveCustomerFieldSection(accessToken: String, companyCode: String, sectionId: String, up: Boolean): List<CustomerFieldSectionResponse> =
        Json { ignoreUnknownKeys = true }.decodeFromString<CustomerFieldSectionsResponse>(
            fieldsCall(HttpMethod.Post, "field-sections/$sectionId/move", accessToken, companyCode, """{"direction":"${if (up) "up" else "down"}"}"""),
        ).sections

    // Borra una seccion propia; sus campos pasan a la seccion de sistema (Datos del cliente).
    suspend fun deleteCustomerFieldSection(accessToken: String, companyCode: String, sectionId: String) {
        fieldsCall(HttpMethod.Delete, "field-sections/$sectionId", accessToken, companyCode)
    }

    // Pide una pantalla nativa del modulo: GET {entry}/{screen}?params.
    suspend fun screen(accessToken: String, companyCode: String, entry: String, screen: String, params: Map<String, String>): UiScreen =
        decodeScreen(send("GET", "$entry/$screen", accessToken, companyCode, params))

    // Ejecuta una accion "request"; el servidor responde con la siguiente pantalla.
    suspend fun request(accessToken: String, companyCode: String, action: UiRequest, formValues: Map<String, String>?): UiScreen {
        val body = formValues?.let { values -> JsonObject(values.mapValues { JsonPrimitive(it.value) }).toString() }
        return decodeScreen(send(action.method, action.route, accessToken, companyCode, action.params, body))
    }

    // Pide los trabajos de una accion UiPrint: la ruta del modulo responde una UiPrintResult.
    suspend fun printJobs(accessToken: String, companyCode: String, action: UiPrint, formValues: Map<String, String>?): UiPrintResult {
        val body = formValues?.let { values -> JsonObject(values.mapValues { JsonPrimitive(it.value) }).toString() }
        val text = send(action.method, action.route, accessToken, companyCode, action.params, body)
        return try {
            UiJson.decodeFromString(UiPrintResult.serializer(), text)
        } catch (_: IllegalArgumentException) {
            throw ModuleException(tr("El servidor devolvió una impresión que esta versión de la app no entiende."))
        }
    }

    // Cuenta al modulo como salio cada trabajo (solo codigos). Si responde una pantalla la devuelve; si no, null.
    suspend fun printReport(accessToken: String, companyCode: String, route: String, report: UiPrintReport): UiScreen? {
        val text = send("POST", route, accessToken, companyCode, emptyMap(), UiJson.encodeToString(UiPrintReport.serializer(), report))
        return runCatching { UiJson.decodeFromString(UiScreen.serializer(), text) }.getOrNull()
    }

    /**
     * Guardado automatico de un formulario (UiAutosave): POST con la cabecera X-Ui-Autosave y el cuerpo plano {clave: texto}.
     * No lanza por el estado HTTP: el llamador decide segun [AutosaveReply] (guardado, rechazo con codigo o sin conexion).
     */
    suspend fun autosave(accessToken: String, companyCode: String, action: UiRequest, body: Map<String, String>): AutosaveReply {
        // Las rutas vienen del servidor; solo se permiten las de modulos del mismo servidor.
        if (!action.route.startsWith("/modules/") || action.route.contains("..")) return AutosaveReply.Refused(400, null, tr("La acción no es válida."))
        return try {
            val response = client.request("$baseUrl${action.route}") {
                method = HttpMethod.Post
                bearerAuth(accessToken)
                header("X-Company-Code", companyCode)
                header(UiAutosaveProtocol.Header, "1")
                action.params.forEach { (key, value) -> if (value.isNotBlank()) parameter(key, value) }
                contentType(ContentType.Application.Json)
                setBody(JsonObject(body.mapValues { JsonPrimitive(it.value) }).toString())
            }
            val text = response.bodyAsText()
            val status = response.status.value
            // 200 (guardado) y 422 (validacion) traen un UiFormSaved; cualquier otra cosa se resuelve por el codigo.
            if (response.status.isSuccess() || status == 422) {
                val saved = runCatching { UiJson.decodeFromString(UiFormSaved.serializer(), text) }.getOrNull()
                if (saved != null) return AutosaveReply.Saved(saved, status)
            }
            val error = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
            AutosaveReply.Refused(
                status,
                (error?.get("code") as? JsonPrimitive)?.contentOrNull,
                (error?.get("message") as? JsonPrimitive)?.contentOrNull,
            )
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Throwable) {
            AutosaveReply.Offline
        }
    }

    /**
     * Descarga los bytes de una imagen de pieza UiImage. Las rutas de modulo usan la sesion;
     * las URL externas se piden sin credenciales y pueden seguir redirecciones (CDN).
     */
    suspend fun image(accessToken: String, companyCode: String, url: String): ByteArray {
        val moduleRoute = url.startsWith("/modules/") && !url.contains("..")
        if (!moduleRoute && !url.startsWith("https://") && !url.startsWith("http://")) throw ModuleException(tr("Imagen inválida."))
        try {
            val response = if (moduleRoute) {
                client.get("$baseUrl$url") {
                    bearerAuth(accessToken)
                    header("X-Company-Code", companyCode)
                }
            } else {
                imageClient.get(url)
            }
            if (!response.status.isSuccess()) throw ModuleException(tr("No se pudo cargar la imagen."))
            val bytes = response.readRawBytes()
            if (bytes.size > MaxImageBytes) throw ModuleException(tr("La imagen es demasiado grande."))
            return bytes
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: ModuleException) {
            throw exception
        } catch (_: Throwable) {
            throw ModuleException(tr("No se pudo cargar la imagen."))
        }
    }

    // Sugerencias de un campo mientras se escribe; si fallan no se muestra nada en lugar de un error.
    suspend fun suggestions(accessToken: String, companyCode: String, route: String, params: Map<String, String>): UiSuggestions = try {
        UiJson.decodeFromString(UiSuggestions.serializer(), send("GET", route, accessToken, companyCode, params))
    } catch (exception: CancellationException) {
        throw exception
    } catch (_: Throwable) {
        UiSuggestions()
    }

    // Sube un archivo de un campo "files" (UiFiles.upload); el servidor responde la referencia que guarda el formulario.
    suspend fun upload(accessToken: String, companyCode: String, route: String, name: String, path: String, mimeType: String, bytes: ByteArray): UiFileRef {
        if (!route.startsWith("/modules/") || route.contains("..")) throw ModuleException(tr("La acción no es válida."))
        try {
            val response = client.post("$baseUrl$route") {
                bearerAuth(accessToken)
                header("X-Company-Code", companyCode)
                header("X-File-Name", name.encodeURLParameter())
                header("X-File-Path", path.encodeURLParameter())
                // Un archivo grande en una conexion lenta tarda mas que una pantalla.
                timeout { requestTimeoutMillis = 10 * 60_000 }
                contentType(runCatching { ContentType.parse(mimeType) }.getOrDefault(ContentType.Application.OctetStream))
                setBody(bytes)
            }
            val text = response.bodyAsText()
            if (response.status.isSuccess()) return UiJson.decodeFromString(UiFileRef.serializer(), text)
            val message = runCatching { Json.parseToJsonElement(text).jsonObject["message"]?.jsonPrimitive?.contentOrNull }.getOrNull()
            viewAsErrorMessage(runCatching { Json.parseToJsonElement(text).jsonObject["code"]?.jsonPrimitive?.contentOrNull }.getOrNull())?.let { throw ModuleException(it) }
            throw ModuleException(message ?: tr("No se pudo subir {0} ({1}).", name, response.status.value))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: ModuleException) {
            throw exception
        } catch (_: Throwable) {
            throw ModuleException(tr("No se pudo subir {0}.", name))
        }
    }

    // Descarga un adjunto de un campo "files": GET {download}/{id}.
    suspend fun downloadFile(accessToken: String, companyCode: String, route: String, id: String): ByteArray {
        if (!route.startsWith("/modules/") || route.contains("..")) throw ModuleException(tr("La acción no es válida."))
        try {
            val response = client.get("$baseUrl$route/${id.encodeURLPathPart()}") {
                bearerAuth(accessToken)
                header("X-Company-Code", companyCode)
                timeout { requestTimeoutMillis = 10 * 60_000 }
            }
            if (!response.status.isSuccess()) {
                val code = runCatching { Json.parseToJsonElement(response.bodyAsText()).jsonObject["code"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                viewAsErrorMessage(code)?.let { throw ModuleException(it) }
                throw ModuleException(tr("No se pudo descargar el archivo ({0}).", response.status.value))
            }
            return response.readRawBytes()
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: ModuleException) {
            throw exception
        } catch (_: Throwable) {
            throw ModuleException(tr("No se pudo descargar el archivo."))
        }
    }

    // Descarga un archivo de texto (p. ej. CSV) desde una ruta del modulo.
    suspend fun download(accessToken: String, companyCode: String, route: String, params: Map<String, String>): String =
        send("GET", route, accessToken, companyCode, params)

    // Cambia la sesion por un enlace de un solo uso para abrir la interfaz web del modulo.
    suspend fun webSession(accessToken: String, companyCode: String, moduleId: String): String {
        val text = send("POST", "/modules/$moduleId/web-session", accessToken, companyCode, emptyMap())
        val path = UiJson.parseToJsonElement(text).jsonObject["url"]?.jsonPrimitive?.contentOrNull
            ?: throw ModuleException(tr("El servidor no devolvió el enlace del módulo."))
        return baseUrl + path
    }

    private fun decodeScreen(text: String): UiScreen = try {
        UiJson.decodeFromString(UiScreen.serializer(), text)
    } catch (_: IllegalArgumentException) {
        throw ModuleException(tr("El servidor devolvió una pantalla que esta versión de la app no entiende."))
    }

    private suspend fun send(
        method: String,
        route: String,
        accessToken: String,
        companyCode: String,
        query: Map<String, String>,
        body: String? = null,
    ): String {
        // Las acciones vienen del servidor; solo se permiten rutas de modulos del mismo servidor.
        if (!route.startsWith("/modules/") || route.contains("..")) throw ModuleException(tr("La acción no es válida."))
        try {
            val response = client.request("$baseUrl$route") {
                this.method = HttpMethod.parse(method.uppercase())
                bearerAuth(accessToken)
                header("X-Company-Code", companyCode)
                query.forEach { (key, value) -> if (value.isNotBlank()) parameter(key, value) }
                if (body != null) {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            }
            val text = response.bodyAsText()
            if (response.status.isSuccess()) return text
            val error = runCatching {
                Json.parseToJsonElement(text).jsonObject
            }.getOrNull()
            val code = (error?.get("code") as? JsonPrimitive)?.contentOrNull
            val message = (error?.get("message") as? JsonPrimitive)?.contentOrNull
            // Rechazos propios de «ver como otro usuario»: un mensaje breve y neutro, sin codigos HTTP.
            viewAsErrorMessage(code)?.let { throw ModuleException(it) }
            val details = buildList {
                add("HTTP ${response.status.value}")
                code?.takeIf { it.isNotBlank() }?.let { add(it) }
                message?.takeIf { it.isNotBlank() }?.let { add(it) }
            }.joinToString(" · ")
            throw ModuleException(details.ifBlank { tr("El servidor rechazó la acción.") })
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: ModuleException) {
            throw exception
        } catch (_: Throwable) {
            throw ModuleException(tr("No se pudo conectar con el servidor."))
        }
    }

    // Libera recursos del cliente HTTP.
    fun close() {
        client.close()
        if (lazyImageClient.isInitialized()) imageClient.close()
    }

    private companion object {
        const val MaxImageBytes = 5 * 1024 * 1024
    }
}

class ModuleException(message: String) : Exception(message)

/** Resultado de un guardado automatico: [Saved] (200, o 422 con errores por campo), [Refused] (otro estado) u [Offline] (sin respuesta). */
sealed interface AutosaveReply {
    data class Saved(val result: UiFormSaved, val status: Int) : AutosaveReply
    data class Refused(val status: Int, val code: String?, val message: String?) : AutosaveReply
    data object Offline : AutosaveReply
}

@Serializable
data class CreateCustomerRequest(
    val displayName: String,
    val primaryEmail: String,
    val primaryPhone: String,
    val dynamicFields: JsonObject = JsonObject(emptyMap()),
    // Con lo que se dibujo el formulario (CustomerResponse.textParams, tal cual); vacio: los textos se guardan como se envian.
    val textParams: Map<String, String> = emptyMap(),
)

// Texto libre de un campo textarea tal como lo ve quien mira: [kind] "original" (lo escribio en su idioma) o "translated"; [help] explica cual es.
@Serializable
data class CustomerTextShown(val text: String, val kind: String, val help: String = "")

@Serializable
data class CustomerHistoryEntry(
    val at: String,
    val moduleId: String,
    val moduleName: String,
    val kind: String,
    val title: String,
    val detail: String = "",
    val author: String = "",
)

@Serializable
data class CustomerHistoryResponse(val entries: List<CustomerHistoryEntry> = emptyList())

@Serializable
data class CustomerResponse(
    val id: String,
    val displayName: String,
    val primaryEmail: String,
    val primaryPhone: String,
    val status: String,
    val dynamicFields: JsonObject = JsonObject(emptyMap()),
    val customerType: String = "general",
    // Random unique code generated by the server; empty on servers older than Clientes 0.4.0.
    val customerCode: String = "",
    // Estado del correo: "verified" (confirmo el codigo que se le envio), "unverified" (aun no) o vacio/null (sin estado).
    val emailStatus: String? = null,
    // Servidor con traductor: por campo textarea, el texto en el idioma de quien mira; vacio en servidores antiguos o si no hay nada que mostrar distinto.
    val textShown: Map<String, CustomerTextShown> = emptyMap(),
    val textParams: Map<String, String> = emptyMap(),
)

@Serializable
data class CustomersResponse(val customers: List<CustomerResponse>)

@Serializable
data class CreateCustomerFieldRequest(
    // Vacia: el servidor la hace del nombre.
    val fieldKey: String = "",
    // Lo que la persona escribio, en el idioma de su interfaz: el servidor lo traduce al espanol (idioma base).
    val label: String,
    val fieldType: String,
    val controlType: String = "",
    val required: Boolean = false,
    val displayOrder: Int = 0,
    // Sin seccion va a «Datos del cliente».
    val sectionId: String? = null,
    // El nombre en otro idioma, por codigo ("es", "en").
    val labelTranslations: Map<String, String>? = null,
)

// Cambios de un campo: lo que va null no cambia. La clave y el tipo no se pueden cambiar.
@Serializable
data class UpdateCustomerFieldRequest(
    val label: String? = null,
    val labelTranslations: Map<String, String>? = null,
    val required: Boolean? = null,
    val sectionId: String? = null,
)

// [label] y [section] llegan en el idioma de quien mira; [baseLabel] y [labelTranslations] sirven para editar.
@Serializable
data class CustomerFieldResponse(
    val id: String,
    val fieldKey: String,
    val label: String,
    val fieldType: String,
    val required: Boolean,
    val active: Boolean,
    val displayOrder: Int,
    val options: List<String> = emptyList(),
    val optionLabels: List<String> = emptyList(),
    val sectionId: String = "",
    val section: String = "",
    val baseLabel: String = "",
    val labelTranslations: Map<String, String> = emptyMap(),
    val notice: String = "",
)

// Una seccion de campos: [name] en el idioma de quien mira, [baseName] en espanol; [system] es «Datos del cliente» (no se renombra ni se borra).
@Serializable
data class CustomerFieldSectionResponse(
    val id: String,
    val name: String,
    val baseName: String = "",
    val translations: Map<String, String> = emptyMap(),
    val position: Int = 0,
    val system: Boolean = false,
    val fieldCount: Int = 0,
    val notice: String = "",
)

@Serializable
data class CustomerFieldSectionsResponse(val sections: List<CustomerFieldSectionResponse>)

@Serializable
data class SaveCustomerFieldSectionRequest(val name: String, val nameTranslations: Map<String, String>? = null)

// Los campos vienen seccion por seccion y [sections] en su orden; un servidor antiguo no manda secciones.
@Serializable
data class CustomerFieldsResponse(val fields: List<CustomerFieldResponse>, val sections: List<CustomerFieldSectionResponse> = emptyList())
