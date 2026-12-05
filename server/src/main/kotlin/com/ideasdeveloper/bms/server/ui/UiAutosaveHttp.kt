package com.ideasdeveloper.bms.server.ui

import com.ideasdeveloper.bms.server.i18n.localizedPayload
import com.ideasdeveloper.bms.ui.UiAutosaveProtocol
import com.ideasdeveloper.bms.ui.UiFormSaved
import com.ideasdeveloper.bms.ui.UiJson
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.serialization.Serializable

/** The error body of the automatic save (same shape as the modules' own error responses): [code] is one of [UiAutosaveProtocol]'s Code* or the module's. */
@Serializable
data class UiAutosaveError(val code: String, val message: String)

/** True when the app sends this request as an automatic save (header `X-Ui-Autosave: 1`): the answer is a [UiFormSaved], never a screen. */
fun ApplicationCall.isUiAutosave(): Boolean = request.headers[UiAutosaveProtocol.Header] == "1"

suspend fun ApplicationCall.respondFormSaved(status: HttpStatusCode, body: UiFormSaved) =
    respondText(UiJson.encodeToString(UiFormSaved.serializer(), localizedPayload(body)), ContentType.Application.Json, status)

suspend fun ApplicationCall.respondAutosaveError(status: HttpStatusCode, code: String, message: String) =
    respondText(UiJson.encodeToString(UiAutosaveError.serializer(), UiAutosaveError(code, message)), ContentType.Application.Json, status)
