package com.ideasdeveloper.bms.server.viewas

import com.ideasdeveloper.bms.ViewAsIds
import com.ideasdeveloper.bms.ViewAsRequest
import com.ideasdeveloper.bms.ViewAsStatus
import com.ideasdeveloper.bms.server.admins.ServerActorResolver
import com.ideasdeveloper.bms.server.admins.bearerToken
import com.ideasdeveloper.bms.server.admins.serverActor
import com.ideasdeveloper.bms.server.company.api.CompanyErrorResponse
import com.ideasdeveloper.bms.server.i18n.tr
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.SQLException
import java.util.UUID

private val CodePattern = Regex("[a-z][a-z0-9_]{0,62}")

/**
 * The routes of "ver como otro usuario" (Core 0.21.0). The ones of a company use the caller's own session (header Authorization and
 * X-Company-Code); the ones of the server use a server session and the server permission server.companies.view_as (ServerRoutePolicies).
 * The exit of an observation is answered by the guard before it gets here; this one only answers the exit of a token that is not one.
 */
internal fun Route.viewAsRoutes(service: ViewAsService?, serverActors: ServerActorResolver) {
    suspend fun ApplicationCall.noService() = respond(HttpStatusCode.ServiceUnavailable, CompanyErrorResponse(ViewAsIds.Unavailable, tr("No se pudo abrir la vista. Intentalo mas tarde.")))

    fun ApplicationCall.session(): Pair<String, String>? {
        val code = request.headers["X-Company-Code"]?.trim()?.takeIf { CodePattern.matches(it) }
        val token = bearerToken()
        return if (code == null || token == null) null else code to token
    }

    suspend fun <T : Any> ApplicationCall.answer(outcome: () -> ViewAsOutcome<T>) {
        response.headers.append(HttpHeaders.CacheControl, "no-store")
        val result = try {
            withContext(Dispatchers.IO) { outcome() }
        } catch (_: SQLException) {
            return respond(HttpStatusCode.ServiceUnavailable, CompanyErrorResponse("AUTH_UNAVAILABLE", tr("No se pudo abrir la vista. Intentalo mas tarde.")))
        }
        when (result) {
            is ViewAsOutcome.Ok -> respond(HttpStatusCode.OK, result.value as Any)
            is ViewAsOutcome.Refused -> respond(result.refusal.status, CompanyErrorResponse(result.refusal.code, result.refusal.message))
        }
    }

    suspend fun ApplicationCall.target(): UUID? {
        val body = try {
            receive<ViewAsRequest>()
        } catch (_: Exception) {
            null
        }
        val id = body?.userId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        if (id == null) respond(HttpStatusCode.BadRequest, CompanyErrorResponse("INVALID_REQUEST", tr("Debes enviar el usuario que quieres ver.")))
        return id
    }

    get("/companies/me/view-as/targets") {
        val (code, token) = call.session() ?: return@get call.respond(HttpStatusCode.Unauthorized, CompanyErrorResponse("invalid_session", tr("La sesion no es valida.")))
        val svc = service ?: return@get call.noService()
        call.answer { svc.targets(code, token) }
    }

    post("/companies/me/view-as") {
        val (code, token) = call.session() ?: return@post call.respond(HttpStatusCode.Unauthorized, CompanyErrorResponse("invalid_session", tr("La sesion no es valida.")))
        val target = call.target() ?: return@post
        val svc = service ?: return@post call.noService()
        call.answer { svc.start(code, token, target) }
    }

    // With the token of an observation: who looks, as whom and how long is left. With any other token: nothing is being observed.
    // The guard has already verified the token and left what it found on the call: this route only reads it, it never verifies (a verification
    // that finds the end of an observation closes it, and that work belongs outside the observation it runs in).
    get("/companies/me/view-as") {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        val live = call.attributes.getOrNull(ViewAsContext.CallKey)
        val record = live?.takeIf { service != null }?.let { active ->
            try {
                withContext(Dispatchers.IO) { service!!.store.find(active.tokenHash)?.takeIf { it.endedAt == null } }
            } catch (_: SQLException) {
                null
            }
        }
        if (record == null) return@get call.respond(HttpStatusCode.OK, ViewAsStatus(active = false))
        call.respond(HttpStatusCode.OK, ViewAsStatus(active = true, viewAs = withContext(Dispatchers.IO) { service!!.infoOf(record) }))
    }

    post("/companies/me/view-as/exit") {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        call.respond(HttpStatusCode.NoContent)
    }

    // From the server: a server owner, or an administrator with server.companies.view_as for the company, sees a company's app as one of its users.
    get("/server/companies/{code}/view-as/targets") {
        val actor = call.serverActor(serverActors, tr("Solo el dueno o un administrador del servidor puede hacerlo.")) ?: return@get
        val code = call.parameters["code"].orEmpty().trim()
        val token = call.bearerToken() ?: return@get call.respond(HttpStatusCode.Unauthorized, CompanyErrorResponse("invalid_session", tr("La sesion no es valida.")))
        val svc = service ?: return@get call.noService()
        call.answer { svc.targetsFromServer(code, token, actor) }
    }

    post("/server/companies/{code}/view-as") {
        val actor = call.serverActor(serverActors, tr("Solo el dueno o un administrador del servidor puede hacerlo.")) ?: return@post
        val code = call.parameters["code"].orEmpty().trim()
        val token = call.bearerToken() ?: return@post call.respond(HttpStatusCode.Unauthorized, CompanyErrorResponse("invalid_session", tr("La sesion no es valida.")))
        val target = call.target() ?: return@post
        val svc = service ?: return@post call.noService()
        call.answer { svc.startFromServer(code, token, actor, target) }
    }
}
