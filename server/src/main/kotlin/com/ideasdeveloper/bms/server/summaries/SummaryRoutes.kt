package com.ideasdeveloper.bms.server.summaries

import com.ideasdeveloper.bms.server.http.receiveBoundedTextOr413
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModuleAccessErrorResponse
import com.ideasdeveloper.bms.server.navigation.navigationQuery
import com.ideasdeveloper.bms.server.navigation.respondBusy
import com.ideasdeveloper.bms.server.navigation.respondDenied
import com.ideasdeveloper.bms.ui.UiHomeSummaries
import com.ideasdeveloper.bms.ui.UiJson
import com.ideasdeveloper.bms.ui.UiSummarySelection
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import kotlinx.serialization.SerializationException
import java.sql.SQLException

private const val MaxBody = 4 * 1024

/**
 * GET /home/summaries: the summaries of the main view (UiHomeSummaries) for the session of the request. The companies are asked as in
 * GET /modules/navigation: no parameters (the company of the session), `?company=<code>` or `?companies=all` (the sum of the companies
 * the caller can see, with each company's own value). Added in Core 0.20.0: an older server answers 404.
 *
 * PUT /home/summaries/selection: body `{"ids":["<moduleId>.<id>",...]}`, the summaries the person wants to see in order (empty = none);
 * answers 204. Only the person of the session reads or writes their own, kept in the company of their session.
 */
fun Route.summaryRoutes(service: HomeSummaryService) {
    get("/home/summaries") {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        val query = call.navigationQuery()
            ?: return@get call.respond(HttpStatusCode.BadRequest, ModuleAccessErrorResponse("invalid_request", tr("Peticion no valida.")))
        val result = try {
            service.summaries(call, query)
        } catch (_: SQLException) {
            SummaryResult.Unavailable
        }
        when (result) {
            is SummaryResult.Found -> call.respondText(UiJson.encodeToString(UiHomeSummaries.serializer(), result.summaries), ContentType.Application.Json)
            is SummaryResult.Denied -> call.respondDenied(result.decision)
            SummaryResult.NotFound -> call.respond(HttpStatusCode.NotFound, ModuleAccessErrorResponse("company_not_found", tr("La empresa no esta disponible.")))
            SummaryResult.Busy -> call.respondBusy()
            SummaryResult.Unavailable -> call.respond(HttpStatusCode.ServiceUnavailable, ModuleAccessErrorResponse("summaries_unavailable", tr("No se pudieron cargar los resumenes. Intentalo mas tarde.")))
        }
    }
    put("/home/summaries/selection") {
        val body = call.receiveBoundedTextOr413(MaxBody) ?: return@put
        val selection = try {
            UiJson.decodeFromString(UiSummarySelection.serializer(), body)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } ?: return@put call.respond(HttpStatusCode.BadRequest, ModuleAccessErrorResponse("invalid_request", tr("Peticion no valida.")))
        when (val result = service.saveSelection(call, selection.ids)) {
            SelectionResult.Saved -> call.respond(HttpStatusCode.NoContent)
            is SelectionResult.Denied -> call.respondDenied(result.decision)
            SelectionResult.Invalid -> call.respond(HttpStatusCode.BadRequest, ModuleAccessErrorResponse("invalid_request", tr("Peticion no valida.")))
            SelectionResult.TooLong -> call.respond(HttpStatusCode.UnprocessableEntity, ModuleAccessErrorResponse("too_many_summaries", tr("Hay demasiados resumenes elegidos.")))
            SelectionResult.Unavailable -> call.respond(HttpStatusCode.ServiceUnavailable, ModuleAccessErrorResponse("unavailable", tr("No se pudo completar la operacion.")))
        }
    }
}
