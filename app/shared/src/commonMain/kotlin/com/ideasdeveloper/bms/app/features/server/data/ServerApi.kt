package com.ideasdeveloper.bms.app.features.server.data

import com.ideasdeveloper.bms.TranslationCompanyRequest
import com.ideasdeveloper.bms.TranslationKeyRequest
import com.ideasdeveloper.bms.TranslationServerSettingsRequest
import com.ideasdeveloper.bms.TranslationServerSettingsResponse
import com.ideasdeveloper.bms.TranslationTestResponse
import com.ideasdeveloper.bms.TranslationUsageResponse
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.features.company.data.AuthorizeUnsignedModuleRequest
import com.ideasdeveloper.bms.app.features.company.data.CompanyApi
import com.ideasdeveloper.bms.app.features.company.data.CompanyErrorResponse
import com.ideasdeveloper.bms.app.features.company.data.CompanyException
import com.ideasdeveloper.bms.app.features.company.data.CoreUpdateTargetRequest
import com.ideasdeveloper.bms.app.features.company.data.DefaultStorageQuotaRequest
import com.ideasdeveloper.bms.app.features.company.data.ModuleUnsignedAuthorizationResponse
import com.ideasdeveloper.bms.app.features.company.data.ServerNameRequest
import com.ideasdeveloper.bms.app.features.company.data.UpdateCompanyModuleRequest
import com.ideasdeveloper.bms.app.features.company.data.UpdateServerModuleCatalogRequest
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import kotlinx.coroutines.CancellationException

// Endpoints del espacio del servidor (modulos, registro, actualizacion y almacenamiento), sobre el mismo cliente de CompanyApi.

// Lista los modulos instalados en el servidor y su uso en empresas.
suspend fun CompanyApi.listServerModules(accessToken: String): List<ServerModuleResponse> {
    try {
        val response = client.get("$baseUrl/server/modules") {
            bearerAuth(accessToken)
        }

        if (response.status == HttpStatusCode.OK) {
            return response.body()
        }

        if (
            response.status == HttpStatusCode.Forbidden ||
            response.status == HttpStatusCode.ServiceUnavailable
        ) {
            val error = response.body<CompanyErrorResponse>()
            throw CompanyException(error.message)
        }

        throw CompanyException(tr("El servidor no pudo cargar los módulos."))
    } catch (exception: CancellationException) {
        throw exception
    } catch (exception: CompanyException) {
        throw exception
    } catch (_: Throwable) {
        throw CompanyException(tr("No se pudo comunicar con el servidor."))
    }
}

suspend fun CompanyApi.serverModuleCatalog(accessToken: String): ServerModuleCatalogResponse {
    try {
        val response = client.get("$baseUrl/server/modules/catalog") {
            bearerAuth(accessToken)
        }

        if (response.status == HttpStatusCode.OK) {
            return response.body()
        }

        if (
            response.status == HttpStatusCode.Forbidden ||
            response.status == HttpStatusCode.ServiceUnavailable
        ) {
            val error = response.body<CompanyErrorResponse>()
            throw CompanyException(error.message)
        }

        throw CompanyException(tr("El servidor no pudo cargar el catálogo."))
    } catch (exception: CancellationException) {
        throw exception
    } catch (exception: CompanyException) {
        throw exception
    } catch (_: Throwable) {
        throw CompanyException(tr("No se pudo comunicar con el servidor."))
    }
}

suspend fun CompanyApi.updateServerModuleCatalog(accessToken: String, catalogUrl: String): ServerModuleCatalogResponse {
    try {
        val response = client.put("$baseUrl/server/modules/catalog") {
            bearerAuth(accessToken)
            contentType(ContentType.Application.Json)
            setBody(UpdateServerModuleCatalogRequest(catalogUrl))
        }

        if (response.status == HttpStatusCode.OK) {
            return response.body()
        }

        if (
            response.status == HttpStatusCode.BadRequest ||
            response.status == HttpStatusCode.Forbidden ||
            response.status == HttpStatusCode.Conflict ||
            response.status == HttpStatusCode.ServiceUnavailable
        ) {
            val error = response.body<CompanyErrorResponse>()
            throw CompanyException(error.message)
        }

        throw CompanyException(tr("El servidor no pudo actualizar el catálogo."))
    } catch (exception: CancellationException) {
        throw exception
    } catch (exception: CompanyException) {
        throw exception
    } catch (_: Throwable) {
        throw CompanyException(tr("No se pudo comunicar con el servidor."))
    }
}

// Elimina del catalogo activo del servidor un modulo que no esta en uso.
suspend fun CompanyApi.deleteServerModule(accessToken: String, moduleId: String) {
    try {
        val response = client.delete("$baseUrl/server/modules/$moduleId") {
            bearerAuth(accessToken)
        }

        if (response.status == HttpStatusCode.NoContent) {
            return
        }

        if (
            response.status == HttpStatusCode.Forbidden ||
            response.status == HttpStatusCode.Conflict ||
            response.status == HttpStatusCode.ServiceUnavailable
        ) {
            val error = response.body<CompanyErrorResponse>()
            throw CompanyException(error.message)
        }

        throw CompanyException(tr("El servidor no pudo eliminar el módulo."))
    } catch (exception: CancellationException) {
        throw exception
    } catch (exception: CompanyException) {
        throw exception
    } catch (_: Throwable) {
        throw CompanyException(tr("No se pudo comunicar con el servidor."))
    }
}

// Recompila un modulo instalado desde su codigo fijado contra el Core del servidor (sale de "Incompatible").
suspend fun CompanyApi.rebuildServerModule(accessToken: String, moduleId: String): ServerModuleResponse {
    try {
        val response = client.post("$baseUrl/server/modules/${moduleId.encodeURLPathPart()}/rebuild") {
            bearerAuth(accessToken)
        }

        if (response.status == HttpStatusCode.OK) {
            return response.body()
        }

        if (
            response.status == HttpStatusCode.Forbidden ||
            response.status == HttpStatusCode.NotFound ||
            response.status == HttpStatusCode.Conflict ||
            response.status == HttpStatusCode.ServiceUnavailable
        ) {
            val error = response.body<CompanyErrorResponse>()
            throw CompanyException(error.message)
        }

        throw CompanyException(tr("El servidor no pudo recompilar el módulo."))
    } catch (exception: CancellationException) {
        throw exception
    } catch (exception: CompanyException) {
        throw exception
    } catch (_: Throwable) {
        throw CompanyException(tr("No se pudo comunicar con el servidor."))
    }
}

// Instala en el catalogo activo un modulo disponible en el repositorio del servidor.
suspend fun CompanyApi.installServerModule(accessToken: String, moduleId: String): ServerModuleResponse {
    try {
        val response = client.post("$baseUrl/server/modules/$moduleId/install") {
            bearerAuth(accessToken)
        }

        if (response.status == HttpStatusCode.OK) {
            return response.body()
        }

        if (
            response.status == HttpStatusCode.Forbidden ||
            response.status == HttpStatusCode.Conflict ||
            response.status == HttpStatusCode.ServiceUnavailable
        ) {
            val error = response.body<CompanyErrorResponse>()
            throw CompanyException(error.message)
        }

        throw CompanyException(tr("El servidor no pudo instalar el módulo."))
    } catch (exception: CancellationException) {
        throw exception
    } catch (exception: CompanyException) {
        throw exception
    } catch (_: Throwable) {
        throw CompanyException(tr("No se pudo comunicar con el servidor."))
    }
}

// Crea la empresa del servidor si aun no existe y devuelve su codigo.
// Descarga el modulo del catalogo y devuelve su commit, el enlace al commit y el hash para revisarlo antes de autorizarlo sin firma.
suspend fun CompanyApi.inspectServerModule(accessToken: String, moduleId: String): ModulePackageInspection = call(tr("No se pudo revisar el módulo.")) {
    client.get("$baseUrl/server/modules/${moduleId.encodeURLPathPart()}/inspect") { bearerAuth(accessToken) }
}

// Autoriza el hash y el commit revisados de un modulo sin firma (409 PACKAGE_CHANGED si lo descargado ahora es otra cosa).
suspend fun CompanyApi.authorizeUnsignedServerModule(
    accessToken: String,
    moduleId: String,
    confirmationText: String,
    expectedPackageSha256: String,
    expectedCommit: String,
): ModuleUnsignedAuthorizationResponse = call(tr("No se pudo autorizar el módulo.")) {
    client.post("$baseUrl/server/modules/${moduleId.encodeURLPathPart()}/authorize-unsigned") {
        bearerAuth(accessToken)
        contentType(ContentType.Application.Json)
        setBody(AuthorizeUnsignedModuleRequest(confirmationText, expectedPackageSha256, expectedCommit))
    }
}

suspend fun CompanyApi.createServerWorkspace(accessToken: String): ServerWorkspaceResponse {
    try {
        val response = client.post("$baseUrl/server/workspace") {
            bearerAuth(accessToken)
        }
        if (response.status == HttpStatusCode.OK) {
            return response.body()
        }
        if (
            response.status == HttpStatusCode.Forbidden ||
            response.status == HttpStatusCode.Conflict ||
            response.status == HttpStatusCode.ServiceUnavailable
        ) {
            throw CompanyException(response.body<CompanyErrorResponse>().message)
        }
        throw CompanyException(tr("El servidor no pudo crear la empresa del servidor."))
    } catch (exception: CancellationException) {
        throw exception
    } catch (exception: CompanyException) {
        throw exception
    } catch (_: Throwable) {
        throw CompanyException(tr("No se pudo comunicar con el servidor."))
    }
}

// Activa o desactiva un modulo en el espacio del servidor (se crea al activar el primero).
suspend fun CompanyApi.setServerModuleUsage(accessToken: String, moduleId: String, enabled: Boolean): ServerModuleResponse {
    try {
        val response = client.put("$baseUrl/server/modules/$moduleId/server-usage") {
            bearerAuth(accessToken)
            contentType(ContentType.Application.Json)
            setBody(UpdateCompanyModuleRequest(enabled))
        }
        if (response.status == HttpStatusCode.OK) {
            return response.body()
        }
        if (
            response.status == HttpStatusCode.Forbidden ||
            response.status == HttpStatusCode.Conflict ||
            response.status == HttpStatusCode.ServiceUnavailable
        ) {
            throw CompanyException(response.body<CompanyErrorResponse>().message)
        }
        throw CompanyException(tr("El servidor no pudo cambiar el uso del módulo."))
    } catch (exception: CancellationException) {
        throw exception
    } catch (exception: CompanyException) {
        throw exception
    } catch (_: Throwable) {
        throw CompanyException(tr("No se pudo comunicar con el servidor."))
    }
}

// Nombre del servidor (solo el dueno del servidor).
suspend fun CompanyApi.updateServerName(accessToken: String, name: String): ServerNameResponse = call(tr("No se pudo cambiar el nombre del servidor.")) {
    client.put("$baseUrl/server/name") {
        bearerAuth(accessToken)
        contentType(ContentType.Application.Json)
        setBody(ServerNameRequest(name.trim()))
    }
}

suspend fun CompanyApi.serverLogs(accessToken: String): ServerLogsResponse = call(tr("No se pudieron cargar los errores del servidor.")) {
    client.get("$baseUrl/server/logs") {
        bearerAuth(accessToken)
    }
}

suspend fun CompanyApi.coreUpdateStatus(accessToken: String): CoreUpdateStatusResponse = call(tr("No se pudo consultar el estado de la actualización.")) {
    client.get("$baseUrl/server/core-update") {
        bearerAuth(accessToken)
    }
}

// Solicita actualizar el Core; el servidor responde 202 con la solicitud creada. [targetCommit] es el commit
// (latestCommit del GET) que el dueno reviso: el servidor lo fija y responde 409 CORE_UPDATE_COMMIT_CHANGED si la
// rama avanzo. Sin commit (servidor anterior, que no devuelve latestCommit) se envia sin cuerpo como antes.
suspend fun CompanyApi.requestCoreUpdate(accessToken: String, targetCommit: String? = null): CoreUpdateRequestDto = call(tr("No se pudo solicitar la actualización.")) {
    client.post("$baseUrl/server/core-update") {
        bearerAuth(accessToken)
        if (targetCommit != null) {
            contentType(ContentType.Application.Json)
            setBody(CoreUpdateTargetRequest(targetCommit))
        }
    }
}

// Estado del correo del servidor (solo quien administra los ajustes del servidor).
suspend fun CompanyApi.serverMail(accessToken: String): ServerMailResponse = call(tr("No se pudo cargar el estado del correo del servidor.")) {
    client.get("$baseUrl/server/mail") { bearerAuth(accessToken) }
}

// Envia una prueba a la cuenta de quien la pide; el servidor limita a una cada 60 s (429 MAIL_TEST_TOO_SOON).
suspend fun CompanyApi.sendServerMailTest(accessToken: String): ServerMailTestResponse = call(tr("No se pudo enviar el correo de prueba.")) {
    client.post("$baseUrl/server/mail/test") { bearerAuth(accessToken) }
}

// Almacenamiento de las empresas (STORAGE_QUOTA.md, solo el dueno del servidor): cuota por defecto, espacio libre y uso.
suspend fun CompanyApi.serverStorage(accessToken: String): ServerStorageResponse = call(tr("No se pudo cargar el almacenamiento.")) {
    client.get("$baseUrl/server/storage") { bearerAuth(accessToken) }
}

// Cambia la cuota por defecto de todas las empresas (0 = sin limite).
suspend fun CompanyApi.updateDefaultStorageQuota(accessToken: String, defaultQuotaBytes: Long): ServerStorageResponse = call(tr("No se pudo guardar la cuota de almacenamiento.")) {
    client.put("$baseUrl/server/storage") {
        bearerAuth(accessToken)
        contentType(ContentType.Application.Json)
        setBody(DefaultStorageQuotaRequest(defaultQuotaBytes))
    }
}

// Traductor del servidor (TRADUCTOR_SERVIDOR_DISENO.md, permiso server.translation.manage): ajustes, clave, prueba, consumo mensual y cuota por empresa.
suspend fun CompanyApi.translationSettings(accessToken: String): TranslationServerSettingsResponse = call(tr("No se pudo cargar la configuración del traductor.")) {
    client.get("$baseUrl/server/translation/settings") { bearerAuth(accessToken) }
}

suspend fun CompanyApi.updateTranslationSettings(accessToken: String, request: TranslationServerSettingsRequest): TranslationServerSettingsResponse =
    call(tr("No se pudo guardar la configuración del traductor.")) {
        client.put("$baseUrl/server/translation/settings") {
            bearerAuth(accessToken)
            contentType(ContentType.Application.Json)
            setBody(request)
        }
    }

// La clave viaja una vez en el cuerpo y el servidor nunca la devuelve.
suspend fun CompanyApi.setTranslationKey(accessToken: String, request: TranslationKeyRequest): TranslationServerSettingsResponse =
    call(tr("No se pudo guardar la clave.")) {
        client.put("$baseUrl/server/translation/key") {
            bearerAuth(accessToken)
            contentType(ContentType.Application.Json)
            setBody(request)
        }
    }

suspend fun CompanyApi.removeTranslationKey(accessToken: String): TranslationServerSettingsResponse = call(tr("No se pudo quitar la clave.")) {
    client.delete("$baseUrl/server/translation/key") { bearerAuth(accessToken) }
}

suspend fun CompanyApi.testTranslation(accessToken: String): TranslationTestResponse = call(tr("No se pudo probar la conexión.")) {
    client.post("$baseUrl/server/translation/test") { bearerAuth(accessToken) }
}

// Consumo del mes (formato YYYY-MM; null = el mes actual) y reparto por empresa. Hasta 12 meses atras.
suspend fun CompanyApi.translationUsage(accessToken: String, month: String?): TranslationUsageResponse = call(tr("No se pudo cargar el consumo del traductor.")) {
    client.get("$baseUrl/server/translation/usage") {
        bearerAuth(accessToken)
        if (month != null) parameter("month", month)
    }
}

// Fija la cuota mensual de una empresa (null = vuelve a parte igual); responde con el consumo del mes actual.
// Si la suma de cuotas ajustadas pasa del presupuesto el servidor responde 409 con su mensaje.
suspend fun CompanyApi.updateTranslationCompany(accessToken: String, code: String, monthlyChars: Long?): TranslationUsageResponse =
    call(tr("No se pudo guardar la cuota.")) {
        client.put("$baseUrl/server/translation/companies/${code.encodeURLPathPart()}") {
            bearerAuth(accessToken)
            contentType(ContentType.Application.Json)
            setBody(TranslationCompanyRequest(monthlyChars))
        }
    }
