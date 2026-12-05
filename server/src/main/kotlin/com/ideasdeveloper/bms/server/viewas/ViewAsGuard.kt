package com.ideasdeveloper.bms.server.viewas

import com.ideasdeveloper.bms.AssistantStatusResponse
import com.ideasdeveloper.bms.ViewAsIds
import com.ideasdeveloper.bms.server.http.ClientAddresses
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.uri
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.response.respond
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal class ViewAsError(val code: String, val message: String)

/**
 * The central guard of the read-only observation (VER_COMO_DISENO.md §3): runs before the routing on EVERY request, so a route (of the
 * Core, a module or an extension) that exists today or tomorrow is covered without having to remember it. Closed by default:
 * a request carrying the token of an observation goes on only when [ViewAsPolicy] says it is a read, runs inside [ViewAsContext] (read-only
 * database connections) and its response is filtered. Requests without such a token are not touched.
 */
internal fun Application.installViewAsGuard(service: ViewAsService) {
    val json = Json
    intercept(ApplicationCallPipeline.Plugins) {
        val tokens = candidateTokens(call)
        if (tokens.isEmpty()) return@intercept
        var live: ViewAsRecord? = null
        val client = ClientAddresses.group(ClientAddresses.of(call))
        for (token in tokens) {
            when (val verdict = withContext(Dispatchers.IO) { service.verify(service.hashOf(token)) { service.lookups.tryAcquire(client) } }) {
                ViewAsVerdict.Plain -> Unit
                ViewAsVerdict.Throttled -> {
                    call.response.headers.append(HttpHeaders.RetryAfter, "5")
                    call.respond(HttpStatusCode.TooManyRequests, ViewAsError("RATE_LIMITED", tr("Demasiadas peticiones en poco tiempo. Espera unos segundos e intentalo de nuevo.")))
                    return@intercept finish()
                }
                ViewAsVerdict.Unavailable -> {
                    call.respond(HttpStatusCode.ServiceUnavailable, ViewAsError(ViewAsIds.Unavailable, tr("No se pudo comprobar la vista como otro usuario. Intentalo mas tarde.")))
                    return@intercept finish()
                }
                is ViewAsVerdict.Over -> {
                    // An exit that arrives after the end is still an exit (idempotent); any other request learns that it is over.
                    if (ViewAsPolicy.rule(call.request.httpMethod.value, call.request.uri) is ViewAsPolicy.Rule.Exit) call.respond(HttpStatusCode.NoContent)
                    else call.respond(HttpStatusCode.Unauthorized, ViewAsError(ViewAsIds.Ended, tr("La vista como otro usuario termino. Vuelve a tu sesion.")))
                    return@intercept finish()
                }
                is ViewAsVerdict.Live -> if (live == null) live = verdict.record
            }
        }
        val record = live ?: return@intercept
        val method = call.request.httpMethod.value
        val uri = call.request.uri
        val company = (call.request.header("X-Company-Code") ?: call.request.cookies[ModuleAccessService.CompanyCookie])?.trim()?.takeIf { it.isNotEmpty() }
        if (company != null && company != record.companyCode) {
            call.respond(HttpStatusCode.Forbidden, ViewAsError(ViewAsIds.CompanyMismatch, tr("La vista como otro usuario pertenece a otra empresa.")))
            return@intercept finish()
        }
        when (ViewAsPolicy.rule(method, uri)) {
            ViewAsPolicy.Rule.Exit -> {
                withContext(Dispatchers.IO) { service.end(record, ViewAsRecord.Exit) }
                call.respond(HttpStatusCode.NoContent)
                return@intercept finish()
            }
            ViewAsPolicy.Rule.RefuseWrite -> {
                withContext(Dispatchers.IO) { service.writeRefused(record, method, uri) }
                val nested = method.equals("POST", true) && ViewAsPolicy.normalize(uri) == ViewAsPolicy.StatusPath
                call.respond(
                    HttpStatusCode.Forbidden,
                    if (nested) ViewAsError(ViewAsIds.Nested, tr("Ya estas viendo la app como otro usuario."))
                    else ViewAsError(ViewAsIds.ReadOnly, tr("Mientras ves la app como otro usuario solo puedes mirar: no se puede cambiar nada.")),
                )
                return@intercept finish()
            }
            ViewAsPolicy.Rule.RefuseRead -> {
                call.respond(HttpStatusCode.Forbidden, ViewAsError(ViewAsIds.Unavailable, tr("Esto no esta disponible mientras ves la app como otro usuario.")))
                return@intercept finish()
            }
            ViewAsPolicy.Rule.AssistantStatus -> {
                call.respond(
                    AssistantStatusResponse(visible = false, available = false, reason = "view_as", message = tr("El asistente no esta disponible mientras ves la app como otro usuario.")),
                )
                return@intercept finish()
            }
            ViewAsPolicy.Rule.Read -> Unit
        }
        val active = ViewAsContext.Active(record.tokenHash, record.companyCode)
        call.attributes.put(ViewAsContext.CallKey, active)
        // Whatever leaves is checked at the very end: a file, an export or any other binary never goes out to an observation.
        call.response.pipeline.intercept(ApplicationSendPipeline.After) { message ->
            if (message is OutgoingContent) {
                val status = message.status ?: call.response.status() ?: HttpStatusCode.OK
                val disposition = message.headers[HttpHeaders.ContentDisposition] ?: call.response.headers[HttpHeaders.ContentDisposition]
                if (!ViewAsPolicy.responseAllowed(message.contentType, status, uri, disposition)) {
                    proceedWith(
                        TextContent(
                            json.encodeToString(ViewAsError(ViewAsIds.Unavailable, tr("Esto no esta disponible mientras ves la app como otro usuario."))),
                            ContentType.Application.Json, HttpStatusCode.Forbidden,
                        ),
                    )
                }
            }
        }
        withContext(ViewAsContext.element(active)) { proceed() }
    }
}

// The session tokens a request carries (header and cookie, in the order the Core reads them); only well-formed ones.
private fun candidateTokens(call: ApplicationCall): List<String> = buildList {
    call.request.header(HttpHeaders.Authorization)?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substringAfter(' ')?.trim()?.let(::add)
    call.request.cookies[ModuleAccessService.TokenCookie]?.trim()?.let(::add)
}.filter { SessionToken.matches(it) }.distinct()

private val SessionToken = Regex("^[A-Za-z0-9_-]{43}$")
