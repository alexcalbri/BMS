package com.ideasdeveloper.bms.server.tableprefs

import com.ideasdeveloper.bms.server.http.receiveBoundedTextOr413
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModuleAccessDecision
import com.ideasdeveloper.bms.server.modules.ModuleAccessErrorResponse
import com.ideasdeveloper.bms.ui.UiJson
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.SerializationException

private const val MaxBody = 32 * 1024

/**
 * GET and PUT /ui/table-prefs/{prefsId}: the order of columns and groups that the user of the session chose for a grouped table
 * (UiGroupedTable.prefsId, Core 0.19.0). Body and answer: `{"columns":["key",...],"groups":["id",...]}`; PUT replaces it (empty lists
 * go back to the default order) and answers 204. Only the user of the session reads or writes their own.
 */
fun Route.tablePrefsRoutes(service: TablePrefsService) {
    route("/ui/table-prefs/{prefsId}") {
        get {
            call.response.headers.append(HttpHeaders.CacheControl, "no-store")
            when (val result = service.get(call, call.parameters["prefsId"].orEmpty())) {
                is TablePrefsResult.Ok -> call.respondText(UiJson.encodeToString(TablePrefs.serializer(), result.value), ContentType.Application.Json)
                else -> call.fail(result)
            }
        }
        put {
            val body = call.receiveBoundedTextOr413(MaxBody) ?: return@put
            val prefs = try {
                UiJson.decodeFromString(TablePrefs.serializer(), body)
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }?.takeIf { TablePrefsRules.valid(it) }
                ?: return@put call.respond(HttpStatusCode.BadRequest, ModuleAccessErrorResponse("invalid_request", tr("Peticion no valida.")))
            when (val result = service.put(call, call.parameters["prefsId"].orEmpty(), prefs)) {
                is TablePrefsResult.Ok -> call.respond(HttpStatusCode.NoContent)
                else -> call.fail(result)
            }
        }
    }
}

private suspend fun ApplicationCall.fail(result: TablePrefsResult<*>) {
    when (result) {
        is TablePrefsResult.Denied -> when (val decision = result.lookup.decision) {
            is ModuleAccessDecision.Unauthorized -> respond(HttpStatusCode.Unauthorized, ModuleAccessErrorResponse(decision.code, decision.message))
            is ModuleAccessDecision.Forbidden -> respond(HttpStatusCode.Forbidden, ModuleAccessErrorResponse(decision.code, decision.message))
            ModuleAccessDecision.Allowed -> respond(HttpStatusCode.Forbidden, ModuleAccessErrorResponse("forbidden", tr("No tienes acceso.")))
        }
        TablePrefsResult.NotFound -> respond(HttpStatusCode.NotFound, ModuleAccessErrorResponse("table_not_found", tr("Esa tabla no existe.")))
        TablePrefsResult.TooMany -> respond(HttpStatusCode.UnprocessableEntity, ModuleAccessErrorResponse("too_many_tables", tr("Hay demasiadas tablas con orden propio.")))
        TablePrefsResult.Unavailable -> respond(HttpStatusCode.ServiceUnavailable, ModuleAccessErrorResponse("unavailable", tr("No se pudo completar la operacion.")))
        is TablePrefsResult.Ok -> Unit
    }
}

/**
 * Installed on the routes of the modules: a JSON answer that carries a grouped table with a prefsId is rewritten before it leaves, with the
 * table's id completed with the module's and its columns and groups in the order of the user of the session. Any other answer goes as it is.
 */
fun Route.installTablePrefsOrdering(service: TablePrefsService) {
    install(TablePrefsOrdering) { this.service = service }
}

class TablePrefsOrderingConfig {
    lateinit var service: TablePrefsService
}

val TablePrefsOrdering = createRouteScopedPlugin("TablePrefsOrdering", ::TablePrefsOrderingConfig) {
    val service = pluginConfig.service
    onCallRespond { call ->
        transformBody { data ->
            if (data is TextContent && data.contentType?.match(ContentType.Application.Json) == true && data.text.contains("\"prefsId\"")) {
                TextContent(service.apply(call, data.text), data.contentType!!, data.status)
            } else {
                data
            }
        }
    }
}
