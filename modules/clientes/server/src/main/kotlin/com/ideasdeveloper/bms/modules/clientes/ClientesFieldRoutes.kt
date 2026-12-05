package com.ideasdeveloper.bms.modules.clientes

import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.util.UUID
import com.ideasdeveloper.bms.modules.clientes.ClientesServerModule.failure
import com.ideasdeveloper.bms.modules.clientes.ClientesServerModule.json
import com.ideasdeveloper.bms.modules.clientes.ClientesServerModule.noContent
import com.ideasdeveloper.bms.modules.clientes.ClientesServerModule.requirePermission
import com.ideasdeveloper.bms.modules.clientes.ClientesServerModule.tenantReply

/**
 * Routes of the custom fields of Clientes and their sections (under /modules/clientes). The field routes are the ones the app already used
 * (GET/POST /fields, DELETE /fields/{id}), now with the section and the translations as optional extras: an app that sends neither gets the
 * same answer as before, and its field goes to "Datos del cliente". PUT /fields/{id} and /field-sections* are new.
 */
object ClientesFieldRoutes {
    private fun uuid(call: ApplicationCall, name: String): UUID? = call.parameters[name]?.let { runCatching { UUID.fromString(it) }.getOrNull() }

    // The routes answer the exceptions of the fields as a normal error body.
    private fun guarded(block: () -> ClientesReply): ClientesReply = try {
        block()
    } catch (failure: ClientesFieldException) {
        failure(failure.status, failure.code, failure.message.orEmpty())
    }

    fun install(route: Route, access: ModuleAccessService) = route.run {
        get("/fields") {
            val permissions = call.requirePermission(access, "clientes.view") ?: return@get
            val answer = withContext(Dispatchers.IO) {
                tenantReply(access, call) { tenant -> json(HttpStatusCode.OK, ClientesFields.localized(ClientesFieldTexts.env(access, tenant, permissions.companyCode), tenant)) }
            }
            answer(call)
        }

        post("/fields") {
            val permissions = call.requirePermission(access, "clientes.fields.manage") ?: return@post
            val request = call.receive<CreateCustomerFieldRequest>()
            if (!ClientesServerModule.validField(request)) {
                call.respond(HttpStatusCode.BadRequest, ClientesErrorResponse("INVALID_FIELD", tr("El campo dinamico no es valido.")))
                return@post
            }
            val answer = withContext(Dispatchers.IO) {
                tenantReply(access, call) { tenant ->
                    guarded {
                        val author = ClientesActivity.author(tenant, permissions, access)
                        json(HttpStatusCode.Created, ClientesFields.create(tenant, request, ClientesFieldTexts.env(access, tenant, permissions.companyCode), author, writtenByStaff = true))
                    }
                }
            }
            answer(call)
        }

        put("/fields/{fieldId}") {
            val permissions = call.requirePermission(access, "clientes.fields.manage") ?: return@put
            val fieldId = uuid(call, "fieldId") ?: return@put call.respond(HttpStatusCode.BadRequest, ClientesErrorResponse("INVALID_FIELD", tr("Campo invalido.")))
            val request = call.receive<UpdateCustomerFieldRequest>()
            val answer = withContext(Dispatchers.IO) {
                tenantReply(access, call) { tenant ->
                    guarded {
                        val author = ClientesActivity.author(tenant, permissions, access)
                        val updated = ClientesFields.update(tenant, fieldId, request, ClientesFieldTexts.env(access, tenant, permissions.companyCode), author)
                            ?: return@guarded failure(HttpStatusCode.NotFound, "FIELD_NOT_FOUND", tr("Campo no encontrado."))
                        json(HttpStatusCode.OK, updated)
                    }
                }
            }
            answer(call)
        }

        delete("/fields/{fieldId}") {
            val permissions = call.requirePermission(access, "clientes.fields.manage") ?: return@delete
            val fieldId = uuid(call, "fieldId") ?: return@delete call.respond(HttpStatusCode.BadRequest, ClientesErrorResponse("INVALID_FIELD", tr("Campo invalido.")))
            val answer = withContext(Dispatchers.IO) {
                tenantReply(access, call) { tenant ->
                    ClientesServerModule.deleteFieldLogged(tenant, fieldId, ClientesActivity.author(tenant, permissions, access))
                        ?: return@tenantReply failure(HttpStatusCode.NotFound, "FIELD_NOT_FOUND", tr("Campo no encontrado."))
                    noContent()
                }
            }
            answer(call)
        }

        get("/field-sections") {
            val permissions = call.requirePermission(access, "clientes.view") ?: return@get
            val answer = withContext(Dispatchers.IO) {
                tenantReply(access, call) { tenant -> json(HttpStatusCode.OK, CustomerFieldSectionsResponse(sectionsFor(access, tenant, permissions.companyCode))) }
            }
            answer(call)
        }

        post("/field-sections") {
            val permissions = call.requirePermission(access, "clientes.fields.manage") ?: return@post
            val request = call.receive<SaveCustomerFieldSectionRequest>()
            val answer = withContext(Dispatchers.IO) {
                tenantReply(access, call) { tenant -> guarded { json(HttpStatusCode.Created, saveSection(access, tenant, permissions, null, request)) } }
            }
            answer(call)
        }

        put("/field-sections/{sectionId}") {
            val permissions = call.requirePermission(access, "clientes.fields.manage") ?: return@put
            val sectionId = uuid(call, "sectionId") ?: return@put call.respond(HttpStatusCode.BadRequest, ClientesErrorResponse("INVALID_SECTION", tr("Seccion invalida.")))
            val request = call.receive<SaveCustomerFieldSectionRequest>()
            val answer = withContext(Dispatchers.IO) {
                tenantReply(access, call) { tenant -> guarded { json(HttpStatusCode.OK, saveSection(access, tenant, permissions, sectionId, request)) } }
            }
            answer(call)
        }

        // Moves a section one place: {"direction":"up"} or {"direction":"down"}. "Datos del cliente" does not move and nothing goes before it.
        post("/field-sections/{sectionId}/move") {
            val permissions = call.requirePermission(access, "clientes.fields.manage") ?: return@post
            val sectionId = uuid(call, "sectionId") ?: return@post call.respond(HttpStatusCode.BadRequest, ClientesErrorResponse("INVALID_SECTION", tr("Seccion invalida.")))
            val request = call.receive<MoveCustomerFieldSectionRequest>()
            val answer = withContext(Dispatchers.IO) {
                tenantReply(access, call) { tenant ->
                    guarded {
                        val sections = ClientesFieldSections.all(tenant)
                        if (sections.none { it.id == sectionId }) return@guarded failure(HttpStatusCode.NotFound, "SECTION_NOT_FOUND", tr("Esa seccion ya no existe."))
                        val up = request.direction.equals("up", ignoreCase = true)
                        if (!up && !request.direction.equals("down", ignoreCase = true)) return@guarded failure(HttpStatusCode.BadRequest, "INVALID_DIRECTION", tr("Direccion invalida."))
                        val author = ClientesActivity.author(tenant, permissions, access)
                        if (!ClientesFieldSections.move(tenant, sections, sectionId, up, author.actor)) {
                            return@guarded failure(HttpStatusCode.Conflict, "SECTION_CANNOT_MOVE", tr("Esa seccion no se puede mover ahi (Datos del cliente va siempre primero)."))
                        }
                        json(HttpStatusCode.OK, CustomerFieldSectionsResponse(sectionsFor(access, tenant, permissions.companyCode)))
                    }
                }
            }
            answer(call)
        }

        // Deleting a section moves its fields to "Datos del cliente"; the system section cannot be deleted.
        delete("/field-sections/{sectionId}") {
            val permissions = call.requirePermission(access, "clientes.fields.manage") ?: return@delete
            val sectionId = uuid(call, "sectionId") ?: return@delete call.respond(HttpStatusCode.BadRequest, ClientesErrorResponse("INVALID_SECTION", tr("Seccion invalida.")))
            val answer = withContext(Dispatchers.IO) {
                tenantReply(access, call) { tenant ->
                    guarded {
                        val author = ClientesActivity.author(tenant, permissions, access)
                        if (!ClientesFieldSections.delete(tenant, sectionId, author.actor)) return@guarded failure(HttpStatusCode.NotFound, "SECTION_NOT_FOUND", tr("Esa seccion ya no existe."))
                        noContent()
                    }
                }
            }
            answer(call)
        }
    }

    private fun sectionsFor(access: ModuleAccessService, tenant: Connection, companyCode: String, notice: Map<UUID, String> = emptyMap()): List<CustomerFieldSectionResponse> {
        val env = ClientesFieldTexts.env(access, tenant, companyCode)
        val sections = ClientesFieldSections.all(tenant)
        val viewer = ClientesFieldTexts.Viewer(emptyList(), sections, env.language, env.base, env.auto)
        return ClientesFields.sectionResponses(tenant, sections, viewer, notice)
    }

    private fun saveSection(access: ModuleAccessService, tenant: Connection, permissions: com.ideasdeveloper.bms.server.modules.ModulePermissions, id: UUID?, request: SaveCustomerFieldSectionRequest): CustomerFieldSectionResponse {
        val env = ClientesFieldTexts.env(access, tenant, permissions.companyCode)
        val existing = ClientesFieldSections.all(tenant)
        val input = ClientesFieldSections.parse(request, existing, id, env)
        val author = ClientesActivity.author(tenant, permissions, access)
        val saved = ClientesFieldSections.save(tenant, id, input, existing, author.actor)
        val notice = if (input.untranslated) ClientesFieldTexts.untranslatedNote() else ""
        return sectionsFor(access, tenant, permissions.companyCode, mapOf(saved.id to notice)).first { it.id == saved.id.toString() }
    }
}
