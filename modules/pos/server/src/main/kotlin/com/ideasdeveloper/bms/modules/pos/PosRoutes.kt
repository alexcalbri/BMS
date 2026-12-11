// Rutas HTTP del Punto de venta: conectan cada peticion con su servicio. El permiso exacto se comprueba antes de abrir la base de datos y otra vez en el
// servicio; todo va por la empresa de la sesion (X-Company-Code), con una conexion que se abre, se usa y se cierra dentro de una sola tarea de IO.

package com.ideasdeveloper.bms.modules.pos

import com.ideasdeveloper.bms.modules.pos.api.Actor
import com.ideasdeveloper.bms.modules.pos.api.PosModule
import com.ideasdeveloper.bms.modules.pos.api.PosValidationException
import com.ideasdeveloper.bms.modules.pos.printing.PosPrintActions
import com.ideasdeveloper.bms.modules.pos.screens.PosCatalogActions
import com.ideasdeveloper.bms.modules.pos.screens.PosCatalogScreens
import com.ideasdeveloper.bms.modules.pos.screens.PosContext
import com.ideasdeveloper.bms.modules.pos.screens.PosImages
import com.ideasdeveloper.bms.modules.pos.screens.PosScreenSet
import com.ideasdeveloper.bms.modules.pos.screens.PosScreens
import com.ideasdeveloper.bms.modules.pos.screens.PosSettingsActions
import com.ideasdeveloper.bms.server.http.receiveBoundedBytes
import com.ideasdeveloper.bms.server.i18n.localizedPayload
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.modules.requireModuleAccess
import com.ideasdeveloper.bms.server.viewas.ViewAsContext
import com.ideasdeveloper.bms.ui.UiJson
import com.ideasdeveloper.bms.ui.UiFileRef
import com.ideasdeveloper.bms.ui.UiPrintReport
import com.ideasdeveloper.bms.ui.UiPrintResult
import com.ideasdeveloper.bms.ui.UiScreen
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import kotlin.coroutines.cancellation.CancellationException

/** Lo que el cliente recibe cuando una peticion se rechaza: un codigo estable y el mensaje ya traducido. */
@Serializable
data class PosErrorResponse(val code: String, val message: String)

internal object PosRoutes {
    private val log = LoggerFactory.getLogger(PosRoutes::class.java)

    // Tope del cuerpo de los formularios y de los informes de impresion (256 KB).
    private const val MaxBodyBytes = 256 * 1024

    // ── Rutas ──

    fun install(route: Route, access: ModuleAccessService) {
        route.route("/modules/pos") {
            screenRoutes(access)
            catalogRoutes(access)
            settingsRoutes(access)
            imageRoutes(access)
            printRoutes(access)
        }
    }

    // ── Pantallas ──

    private fun Route.screenRoutes(access: ModuleAccessService) {
        // Una pantalla del modulo: cada una pide su permiso (los ajustes, pos.settings.manage; editar una categoria, pos.catalog.manage; el resto, pos.view).
        get("/ui/{screen}") {
            val permissions = call.requireModuleAccess(access, PosModule.id) ?: return@get
            val screen = call.parameters["screen"].orEmpty()
            if (!PosScreens.isScreen(screen)) return@get call.respond(HttpStatusCode.NotFound, PosErrorResponse("not_found", tr("Seccion no encontrada.")))
            if (!PosScreens.canOpen(screen) { PosGuards.allows(permissions, it) }) return@get call.forbidden()
            val params = call.request.queryParameters.entries().associate { it.key to it.value.first() }
            call.respondJson(access, permissions) { tenant, actor ->
                UiJson.encodeToString(UiScreen.serializer(), localizedPayload(PosScreenSet.build(tenant, actor, contextOf(call, access), screen, params)))
            }
        }
    }

    // ── Catalogo ──

    private fun Route.catalogRoutes(access: ModuleAccessService) {
        // Una operacion del catalogo: el formulario va en el cuerpo (JSON de texto) y los parametros en la ruta; responde la pantalla que sigue.
        post("/catalog/{op}") {
            val permissions = call.requireModuleAccess(access, PosModule.id) ?: return@post
            val op = call.parameters["op"].orEmpty()
            if (!PosCatalogActions.isOperation(op)) return@post call.respond(HttpStatusCode.NotFound, PosErrorResponse("not_found", tr("Operacion no encontrada.")))
            if (!PosCatalogActions.permitted(op) { PosGuards.allows(permissions, it) }) return@post call.forbidden()
            val form = call.receiveForm() ?: return@post
            val params = call.request.queryParameters.entries().associate { it.key to it.value.first() }
            call.respondJson(access, permissions) { tenant, actor ->
                val ctx = contextOf(call, access)
                val outcome = PosCatalogActions.run(tenant, actor, ctx, op, params, form)
                UiJson.encodeToString(UiScreen.serializer(), localizedPayload(PosScreenSet.build(tenant, actor, ctx, outcome)))
            }
        }
    }

    // ── Ajustes ──

    private fun Route.settingsRoutes(access: ModuleAccessService) {
        // Una operacion de ajustes: siempre pide pos.settings.manage.
        post("/settings/{op}") {
            val permissions = call.requireModuleAccess(access, PosModule.id) ?: return@post
            val op = call.parameters["op"].orEmpty()
            if (!PosSettingsActions.isOperation(op)) return@post call.respond(HttpStatusCode.NotFound, PosErrorResponse("not_found", tr("Operacion no encontrada.")))
            if (!PosGuards.allows(permissions, PosModule.SettingsManage)) return@post call.forbidden()
            val form = call.receiveForm() ?: return@post
            val params = call.request.queryParameters.entries().associate { it.key to it.value.first() }
            call.respondJson(access, permissions) { tenant, actor ->
                val ctx = contextOf(call, access)
                val outcome = PosSettingsActions.run(tenant, actor, ctx, op, params, form)
                UiJson.encodeToString(UiScreen.serializer(), localizedPayload(PosScreenSet.build(tenant, actor, ctx, outcome)))
            }
        }
    }

    // ── Imagenes ──

    private fun Route.imageRoutes(access: ModuleAccessService) {
        // Sube la imagen de ?product=: el cuerpo son los bytes del archivo. Se guarda al subirla y responde la referencia que la app conserva en el campo.
        post("/images/upload") {
            val permissions = call.requireModuleAccess(access, PosModule.id) ?: return@post
            if (!PosGuards.allows(permissions, PosModule.CatalogManage)) return@post call.forbidden()
            // "Ver como" no escribe: se rechaza antes de leer el cuerpo y de guardar nada.
            if (ViewAsContext.active) {
                return@post call.respond(HttpStatusCode.BadRequest, PosErrorResponse("invalid", tr("No se puede cambiar la imagen de un producto mientras se ve la app como otro usuario.")))
            }
            val productId = PosScreens.uuid(call.request.queryParameters["product"])
                ?: return@post call.respond(HttpStatusCode.BadRequest, PosErrorResponse("invalid", tr("El producto no existe.")))
            val bytes = call.receiveBoundedBytes(PosCatalogScreens.ImageMaxBytes.toInt()) ?: return@post call.tooLarge()
            call.respondJson(access, permissions) { tenant, actor ->
                UiJson.encodeToString(UiFileRef.serializer(), PosImages.upload(tenant, actor, contextOf(call, access), productId, bytes))
            }
        }

        // La imagen del producto {id} (con pos.view): sin cache compartida y con el tipo que se reconoce de sus bytes.
        get("/images/{id}") {
            val permissions = call.requireModuleAccess(access, PosModule.id) ?: return@get
            if (!PosGuards.allows(permissions, PosModule.View)) return@get call.forbidden()
            val productId = PosScreens.uuid(call.parameters["id"])
                ?: return@get call.respond(HttpStatusCode.NotFound, PosErrorResponse("not_found", tr("La imagen no existe.")))
            val companyCode = access.companyCode(call)
                ?: return@get call.respond(HttpStatusCode.BadRequest, PosErrorResponse("MISSING_COMPANY", tr("La empresa es requerida.")))
            val image = try {
                withContext(Dispatchers.IO) {
                    access.tenantConnectionForCompany(companyCode)?.use { tenant ->
                        PosImages.read(tenant, actorOf(tenant, access, permissions), contextOf(call, access), productId)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: PosValidationException) {
                null
            } catch (failure: Exception) {
                log.warn("No se pudo leer la imagen de un producto ({}).", failure.javaClass.simpleName)
                return@get call.respond(HttpStatusCode.InternalServerError, PosErrorResponse("DATABASE_ERROR", tr("No se pudo completar la operacion.")))
            } ?: return@get call.respond(HttpStatusCode.NotFound, PosErrorResponse("not_found", tr("La imagen no existe.")))
            call.response.headers.append("X-Content-Type-Options", "nosniff")
            call.response.headers.append("Cache-Control", "private, no-cache")
            call.respondBytes(image.second, ContentType.parse(image.first))
        }
    }

    // ── Impresion ──

    private fun Route.printRoutes(access: ModuleAccessService) {
        // Un trabajo de prueba (recibo o comanda) del destino ?target=. No guarda nada.
        post("/print/test") {
            val permissions = call.requireModuleAccess(access, PosModule.id) ?: return@post
            if (!PosGuards.allows(permissions, PosModule.View)) return@post call.forbidden()
            val target = call.request.queryParameters["target"].orEmpty().take(80)
            call.respondJson(access, permissions) { tenant, actor ->
                UiJson.encodeToString(UiPrintResult.serializer(), PosPrintActions.test(tenant, actor, target))
            }
        }

        // Lo que la app cuenta de cada trabajo (solo codigos).
        post("/print/report") {
            val permissions = call.requireModuleAccess(access, PosModule.id) ?: return@post
            if (!PosGuards.allows(permissions, PosModule.View)) return@post call.forbidden()
            val body = call.receiveBoundedBytes(MaxBodyBytes) ?: return@post call.tooLarge()
            val report = runCatching { UiJson.decodeFromString(UiPrintReport.serializer(), String(body, Charsets.UTF_8)) }.getOrNull()
                ?: return@post call.respond(HttpStatusCode.BadRequest, PosErrorResponse("invalid_report", tr("El informe de impresion no es valido.")))
            call.respondJson(access, permissions) { _, actor -> """{"received":${PosPrintActions.report(actor, report)}}""" }
        }
    }

    // ── Apoyo ──

    /** Los archivos del modulo en la empresa de la peticion y su numerador. */
    fun contextOf(call: ApplicationCall, access: ModuleAccessService): PosContext =
        PosContext(access.files(access.companyCode(call).orEmpty(), PosModule.id), access.documentNumbersFor(PosModule.id))

    /** El formulario del cuerpo como texto por clave (una lista o un objeto va como su JSON); responde 413 o 400 y devuelve nulo si no se puede leer. */
    private suspend fun ApplicationCall.receiveForm(): Map<String, String>? {
        val body = receiveBoundedBytes(MaxBodyBytes) ?: run { tooLarge(); return null }
        if (body.isEmpty()) return emptyMap()
        val parsed = runCatching { Json.parseToJsonElement(String(body, Charsets.UTF_8)) as? JsonObject }.getOrNull()
        if (parsed == null) {
            respond(HttpStatusCode.BadRequest, PosErrorResponse("invalid", tr("El formulario no es valido.")))
            return null
        }
        return parsed.mapValues { (_, value) -> if (value is JsonNull) "" else (value as? JsonPrimitive)?.content ?: value.toString() }
    }

    /** Abre la base de la empresa autorizada, corre [block] en un hilo de IO y responde su texto JSON; los rechazos de negocio salen como 400. */
    suspend fun ApplicationCall.respondJson(access: ModuleAccessService, permissions: ModulePermissions, block: (Connection, Actor) -> String) {
        val companyCode = access.companyCode(this)
            ?: return respond(HttpStatusCode.BadRequest, PosErrorResponse("MISSING_COMPANY", tr("La empresa es requerida.")))
        try {
            val text = withContext(Dispatchers.IO) {
                access.tenantConnectionForCompany(companyCode)?.use { tenant ->
                    try {
                        block(tenant, actorOf(tenant, access, permissions))
                    } catch (failure: IllegalStateException) {
                        // "Ver como" no escribe: la barrera del Core lo dice con IllegalStateException.
                        if (ViewAsContext.active) throw PosValidationException(failure.message.orEmpty()) else throw failure
                    }
                }
            } ?: return respond(HttpStatusCode.Forbidden, PosErrorResponse("TENANT_UNAVAILABLE", tr("No se pudo abrir la empresa.")))
            respondText(text, ContentType.Application.Json)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: PosValidationException) {
            respond(HttpStatusCode.BadRequest, PosErrorResponse("invalid", failure.message.orEmpty()))
        } catch (failure: Exception) {
            // Sin detalles para el cliente: el error queda solo en el registro del servidor.
            log.warn("Error en el punto de venta ({}).", (failure as? SQLException)?.sqlState ?: failure.javaClass.simpleName, failure)
            respond(HttpStatusCode.InternalServerError, PosErrorResponse("DATABASE_ERROR", tr("No se pudo completar la operacion.")))
        }
    }

    /** El actor de la peticion: quien es, sus permisos vivos y su fila del registro de actividad. */
    fun actorOf(tenant: Connection, access: ModuleAccessService, permissions: ModulePermissions): Actor =
        Actor(permissions.userId, access.userIdentity(tenant, permissions)?.name ?: "Usuario", permissions, permissions.activityActor)

    suspend fun ApplicationCall.forbidden() =
        respond(HttpStatusCode.Forbidden, PosErrorResponse("missing_permission", tr("No tienes permiso para esta accion.")))

    suspend fun ApplicationCall.tooLarge() =
        respond(HttpStatusCode.PayloadTooLarge, PosErrorResponse("too_large", tr("La peticion es demasiado grande.")))
}
