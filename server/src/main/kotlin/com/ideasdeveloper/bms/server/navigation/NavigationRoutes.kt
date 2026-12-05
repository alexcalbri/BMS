package com.ideasdeveloper.bms.server.navigation

import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModuleAccessDecision
import com.ideasdeveloper.bms.server.modules.ModuleAccessErrorResponse
import com.ideasdeveloper.bms.ui.UiJson
import com.ideasdeveloper.bms.ui.UiSidebar
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import java.sql.SQLException

private val CompanyCode = Regex("[a-z][a-z0-9_]{0,62}")

/**
 * GET /modules/navigation: the sidebar of the app for the session of the request (UiSidebar).
 *
 * - no parameters: the company of the session (or, a server session outside the workspace, all the companies it can see);
 * - `?company=<code>`: that company only (one the caller may open; otherwise a generic 404). It is also how the modules of a
 *   company with `loaded = false` are asked for when it is unfolded;
 * - `?companies=all`: every company the caller can see, with the modules of the first ones (see NavigationLimits).
 *
 * Added in Core 0.19.0: an older server answers 404 and the app keeps its module grid.
 */
fun Route.navigationRoutes(service: NavigationService) {
    get("/modules/navigation") {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        val query = call.navigationQuery()
            ?: return@get call.respond(HttpStatusCode.BadRequest, ModuleAccessErrorResponse("invalid_request", tr("Peticion no valida.")))
        val result = try {
            service.navigate(call, query)
        } catch (_: SQLException) {
            NavigationResult.Unavailable
        }
        when (result) {
            is NavigationResult.Found -> call.respondText(UiJson.encodeToString(UiSidebar.serializer(), result.sidebar), ContentType.Application.Json)
            is NavigationResult.Denied -> call.respondDenied(result.decision)
            NavigationResult.NotFound -> call.respond(HttpStatusCode.NotFound, ModuleAccessErrorResponse("company_not_found", tr("La empresa no esta disponible.")))
            NavigationResult.Busy -> call.respondBusy()
            NavigationResult.Unavailable -> call.respond(HttpStatusCode.ServiceUnavailable, ModuleAccessErrorResponse("navigation_unavailable", tr("No se pudo cargar la navegacion. Intentalo mas tarde.")))
        }
    }
}

/**
 * The companies a request asks for, with the rules of GET /modules/navigation and GET /home/summaries: nothing (the session's company),
 * `?company=<code>` or `?companies=all`; null when the parameters are not valid (both at once, a malformed code, another value).
 */
internal fun ApplicationCall.navigationQuery(): NavigationQuery? {
    val company = request.queryParameters["company"]?.trim()?.takeIf { it.isNotEmpty() }
    val companies = request.queryParameters["companies"]?.trim()?.takeIf { it.isNotEmpty() }
    return when {
        company != null && companies != null -> null
        company != null -> NavigationQuery.Company(company).takeIf { CompanyCode.matches(company) }
        companies != null -> NavigationQuery.All.takeIf { companies == "all" }
        else -> NavigationQuery.Default
    }
}

/** The answer to a request whose session was not accepted. */
internal suspend fun ApplicationCall.respondDenied(decision: ModuleAccessDecision) {
    when (decision) {
        is ModuleAccessDecision.Unauthorized -> respond(HttpStatusCode.Unauthorized, ModuleAccessErrorResponse(decision.code, decision.message))
        is ModuleAccessDecision.Forbidden -> respond(HttpStatusCode.Forbidden, ModuleAccessErrorResponse(decision.code, decision.message))
        ModuleAccessDecision.Allowed -> respond(HttpStatusCode.Forbidden, ModuleAccessErrorResponse("forbidden", tr("No tienes acceso.")))
    }
}

/** 429: the session already has an answer for several companies running; ask again in a moment. */
internal suspend fun ApplicationCall.respondBusy() {
    response.headers.append(HttpHeaders.RetryAfter, "2")
    respond(HttpStatusCode.TooManyRequests, ModuleAccessErrorResponse("too_many_requests", tr("Ya hay una peticion igual en curso. Intentalo de nuevo en unos segundos.")))
}
