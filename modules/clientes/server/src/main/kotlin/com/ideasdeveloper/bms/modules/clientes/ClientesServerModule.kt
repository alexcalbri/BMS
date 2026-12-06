package com.ideasdeveloper.bms.modules.clientes

import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.activity.ActivityChanges
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.CustomerHistoryEntry
import com.ideasdeveloper.bms.server.modules.CustomerSql
import com.ideasdeveloper.bms.server.modules.CustomerTimeline
import com.ideasdeveloper.bms.server.modules.CustomerHistoryWriter
import com.ideasdeveloper.bms.server.modules.CustomerChangeListener
import com.ideasdeveloper.bms.server.modules.CustomerNotesReader
import com.ideasdeveloper.bms.server.modules.ModuleActionDefinition
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.modules.requireModuleAccess
import io.ktor.server.application.ApplicationCall
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.ModuleDefinition
import com.ideasdeveloper.bms.server.modules.ModuleJob
import com.ideasdeveloper.bms.server.modules.ModuleMcp
import com.ideasdeveloper.bms.server.modules.SettingsTable
import com.ideasdeveloper.bms.server.modules.ModuleFieldDefinition
import com.ideasdeveloper.bms.server.modules.ModulePermissionDefinition
import com.ideasdeveloper.bms.server.modules.ModuleViewDefinition
import com.ideasdeveloper.bms.server.modules.ServerModule
import com.ideasdeveloper.bms.server.modules.ServerModuleProvider
import com.ideasdeveloper.bms.server.modules.requireModulePermission
import com.ideasdeveloper.bms.server.texts.RecordTextForm
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.time.Duration
import java.util.UUID

object ClientesServerModule : ServerModule {
    private val log = LoggerFactory.getLogger(ClientesServerModule::class.java)

    override val migrationPaths = listOf(
        "modules/clientes/migrations/V001__create_customers.sql",
        "modules/clientes/migrations/V002__require_customer_contact_fields.sql",
        "modules/clientes/migrations/V003__add_customer_type.sql",
        "modules/clientes/migrations/V004__add_customer_code.sql",
        "modules/clientes/migrations/V005__optional_customer_contact_fields.sql",
        "modules/clientes/migrations/V006__create_customer_activity.sql",
        "modules/clientes/migrations/V007__customer_profile_sharing.sql",
        "modules/clientes/migrations/V008__company_links_and_merges.sql",
        "modules/clientes/migrations/V009__customer_accounts.sql",
        "modules/clientes/migrations/V010__link_origins_and_review_codes.sql",
        "modules/clientes/migrations/V011__customer_search_indexes.sql",
        "modules/clientes/migrations/V012__email_verification.sql",
        "modules/clientes/migrations/V013__field_translations.sql",
        "modules/clientes/migrations/V014__field_sections.sql",
        "modules/clientes/migrations/V015__text_records.sql",
    )

    override val runtimeTables = listOf("customer_activity", "customer_notes", "customer_history", "customer_link_jobs", "customer_merges", "customer_accounts", "customer_link_origins")

    // Copies the company's customers to the companies linked with it, in the background.
    override val jobs: List<ModuleJob>
        get() = listOf(ClientesLinking.job)

    // The free text of customers, notes and manual history entries (TRADUCCION_FASES_FINALES.md F-D): the one job `text-intake` of the Core evaluates their queue.
    override val textSpecs get() = ClientesTextSpecs.all

    // A duplicated company starts with the same custom customer fields and their sections, without customers (sections first: fields point to them).
    override val duplicatedSettings = listOf(SettingsTable("customer_field_sections"), SettingsTable("customer_field_definitions"))

    override val definition = ModuleDefinition(
        id = ClientesModule.id,
        displayName = ClientesModule.displayName,
        description = "Gestiona la identidad compartida de clientes.",
        version = "0.17.0",
        minCoreVersion = "0.26.0",
        locked = true,
        permissions = listOf(
            ModulePermissionDefinition("clientes.view", "Ver clientes", "Permite consultar la lista y ficha de clientes."),
            ModulePermissionDefinition("clientes.create", "Crear clientes", "Permite crear clientes."),
            ModulePermissionDefinition("clientes.edit", "Editar clientes", "Permite modificar clientes existentes."),
            ModulePermissionDefinition("clientes.delete", "Eliminar clientes", "Permite eliminar o desactivar clientes."),
            ModulePermissionDefinition("clientes.fields.manage", "Administrar campos de clientes", "Permite crear, editar, desactivar o eliminar campos dinamicos de clientes."),
            ModulePermissionDefinition(ClientesAccounts.LinkPermission, "Enlazar cuentas de usuario a clientes", "Permite enlazar o desenlazar la cuenta de usuario de esta empresa con la ficha de un cliente con el mismo correo. El enlace no da permisos."),
            ModulePermissionDefinition("clientes.share", "Compartir clientes entre empresas", "Habilita las herramientas de agente de empresas vinculadas; vincular y desvincular siempre lo hace el business owner, y los clientes se comparten solos entre las empresas vinculadas."),
        ),
        views = listOf(
            ModuleViewDefinition(
                id = "customers",
                title = "Clientes",
                route = "/modules/clientes/customers",
                kind = "list_create_edit_delete",
                fields = listOf(
                    ModuleFieldDefinition("displayName", "Nombre", "text", required = true),
                    ModuleFieldDefinition("primaryEmail", "Correo", "email"),
                    ModuleFieldDefinition("primaryPhone", "Telefono", "phone"),
                    ModuleFieldDefinition("customerType", "Tipo", "text", readOnly = true),
                    ModuleFieldDefinition("customerCode", "Codigo de cliente", "text", readOnly = true, help = "Se genera automaticamente y no se repite."),
                ),
                actions = listOf(
                    ModuleActionDefinition("list", "Listar clientes", "/modules/clientes/customers", "GET", "clientes.view"),
                    ModuleActionDefinition("create", "Crear cliente", "/modules/clientes/customers", "POST", "clientes.create"),
                    ModuleActionDefinition("edit", "Editar cliente", "/modules/clientes/customers/{id}", "PUT", "clientes.edit"),
                    ModuleActionDefinition("delete", "Eliminar cliente", "/modules/clientes/customers/{id}", "DELETE", "clientes.delete"),
                    ModuleActionDefinition("restore", "Restaurar cliente", "/modules/clientes/customers/{id}/restore", "POST", "clientes.delete"),
                    ModuleActionDefinition("fields", "Administrar campos", "/modules/clientes/fields", "POST", "clientes.fields.manage"),
                    ModuleActionDefinition("editField", "Editar campo", "/modules/clientes/fields/{id}", "PUT", "clientes.fields.manage"),
                    ModuleActionDefinition("deleteField", "Borrar campo", "/modules/clientes/fields/{id}", "DELETE", "clientes.fields.manage"),
                    ModuleActionDefinition("createFieldSection", "Crear seccion de campos", "/modules/clientes/field-sections", "POST", "clientes.fields.manage"),
                    ModuleActionDefinition("editFieldSection", "Editar seccion de campos", "/modules/clientes/field-sections/{id}", "PUT", "clientes.fields.manage"),
                    ModuleActionDefinition("moveFieldSection", "Mover seccion de campos", "/modules/clientes/field-sections/{id}/move", "POST", "clientes.fields.manage"),
                    ModuleActionDefinition("deleteFieldSection", "Borrar seccion de campos", "/modules/clientes/field-sections/{id}", "DELETE", "clientes.fields.manage"),
                ),
            )
        ),
    )

    override val mcp: ModuleMcp
        get() = ClientesMcpTools.mcp

    override val customerTimeline: CustomerTimeline
        get() = ClientesActivity.timeline

    // Events other modules write in a customer's history (a sale converted in the CRM...).
    override val customerHistoryWriter: CustomerHistoryWriter
        get() = ClientesProfile.writer

    // The customer's notes, shown by other modules where the customer is attended (the CRM lead).
    override val customerNotesReader: CustomerNotesReader
        get() = CustomerNotesReader { access, tenant, customerId, limit -> ClientesProfile.notesFor(access, tenant, customerId, limit) }

    // A customer changed by another module (the CRM editing a lead's contact) reaches every copy.
    override val customerChangeListener: CustomerChangeListener
        get() = CustomerChangeListener { access, tenant, customerId ->
            if (!ClientesSharing.supportsSharing(tenant)) return@CustomerChangeListener
            val company = access.companyOf(tenant) ?: return@CustomerChangeListener
            ClientesSharing.propagate(access, tenant, company.code, customerId, ActivityActor.system())
        }

    override fun routes(route: Route, access: ModuleAccessService) {
        // The customer's profile with its notes and the history of each company (server-driven).
        ClientesProfile.routes(route, access)
        // Linked companies, duplicates to review and the company's log (server-driven, business owner).
        ClientesLinkScreens.routes(route, access)
        route.route("/modules/clientes") {
            // Custom fields and their sections (ClientesFieldRoutes).
            ClientesFieldRoutes.install(this, access)

            get("/customers") {
                if (!call.requireModulePermission(access, ClientesModule.id, "clientes.view")) return@get
                // Sin parametros: la primera pagina. q busca por prefijo de nombre o correo, telefono o codigo exacto; after es el cursor.
                val query = call.request.queryParameters["q"].orEmpty()
                val rawCursor = call.request.queryParameters["after"]?.takeIf { it.isNotBlank() }
                val cursor = rawCursor?.let { CustomerQuery.decodeCursor(it) }
                if (rawCursor != null && cursor == null) {
                    return@get call.respond(HttpStatusCode.BadRequest, ClientesErrorResponse("INVALID_CURSOR", tr("El cursor de paginacion no es valido.")))
                }
                val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: CustomerQuery.PageSize).coerceIn(1, CustomerQuery.PageSize)
                // emailState: verified | unverified | unknown (only the customers in that state of their email).
                val emailState = call.request.queryParameters["emailState"].orEmpty()
                val answer = withContext(Dispatchers.IO) {
                    tenantReply(access, call) { tenant ->
                        // Long texts in the language of the reader, from the cache (never the provider).
                        json(HttpStatusCode.OK, ClientesCustomerTexts.annotate(access.textTranslation.records, tenant, CustomerQuery.page(tenant, query, cursor, limit, emailState)))
                    }
                }
                answer(call)
            }

            post("/customers") {
                val permissions = call.requirePermission(access, "clientes.create") ?: return@post
                val request = call.receive<CreateCustomerRequest>()
                val answer = withContext(Dispatchers.IO) {
                    tenantReply(access, call) { tenant ->
                        validateCustomerRequest(tenant, request)?.let { return@tenantReply json(HttpStatusCode.BadRequest, it) }
                        if (emailExists(tenant, request.primaryEmail.trim(), null)) {
                            return@tenantReply failure(HttpStatusCode.Conflict, "CUSTOMER_DUPLICATE_EMAIL", tr("Ya existe un cliente con ese correo."))
                        }
                        val customerId = UUID.randomUUID()
                        val author = ClientesActivity.author(tenant, permissions, access)
                        createCustomerLogged(tenant, customerId, request, author)
                        shareNew(access, tenant, permissions.companyCode, customerId, author.actor)
                        // The real state: sharing may have merged the new customer into an older one (it is then archived).
                        json(HttpStatusCode.Created, customerAnyStatus(tenant, customerId) ?: request.toResponse(customerId, "active", customerCode(tenant, customerId)))
                    }
                }
                answer(call)
            }

            put("/customers/{customerId}") {
                val permissions = call.requirePermission(access, "clientes.edit") ?: return@put
                val customerId = call.parameters["customerId"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                    ?: return@put call.respond(HttpStatusCode.BadRequest, ClientesErrorResponse("INVALID_CUSTOMER", tr("Cliente invalido.")))
                val sent = call.receive<CreateCustomerRequest>()
                val answer = withContext(Dispatchers.IO) {
                    tenantReply(access, call) { tenant ->
                        validateCustomerRequest(tenant, sent)?.let { return@tenantReply json(HttpStatusCode.BadRequest, it) }
                        val before = activeCustomer(tenant, customerId)?.takeIf { ClientesSharing.visible(tenant, customerId) }
                            ?: return@tenantReply failure(HttpStatusCode.NotFound, "CUSTOMER_NOT_FOUND", tr("Cliente no encontrado."))
                        // The long texts that came back as the form drew them (translated or in the original) stay as saved; the ones the person changed are theirs.
                        val texts = ClientesCustomerTexts.resolve(access.textTranslation.records, permissions.companyCode, tenant, customerId, before, sent)
                        val request = texts.request
                        if (emailExists(tenant, request.primaryEmail.trim(), customerId)) {
                            return@tenantReply failure(HttpStatusCode.Conflict, "CUSTOMER_DUPLICATE_EMAIL", tr("Ya existe otro cliente con ese correo."))
                        }
                        // Un cambio de correo no puede chocar con un cliente de las empresas vinculadas (aunque aqui no se vea).
                        emailChangeConflict(access, tenant, permissions.companyCode, customerId, before.primaryEmail, request.primaryEmail, permissions.businessOwner)?.let {
                            return@tenantReply failure(HttpStatusCode.Conflict, "CUSTOMER_DUPLICATE_EMAIL", it)
                        }
                        val author = ClientesActivity.author(tenant, permissions, access)
                        val updated = updateCustomerLogged(tenant, customerId, before, request, author, texts.reset)
                        if (!updated) return@tenantReply failure(HttpStatusCode.NotFound, "CUSTOMER_NOT_FOUND", tr("Cliente no encontrado."))
                        // One record for the companies it is shared with: the edit reaches every copy.
                        propagateLogged(access, tenant, permissions.companyCode, customerId, author.actor)
                        json(HttpStatusCode.OK, request.toResponse(customerId, "active", customerCode(tenant, customerId)))
                    }
                }
                answer(call)
            }

            delete("/customers/{customerId}") {
                val permissions = call.requirePermission(access, "clientes.delete") ?: return@delete
                val customerId = call.parameters["customerId"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                    ?: return@delete call.respond(HttpStatusCode.BadRequest, ClientesErrorResponse("INVALID_CUSTOMER", tr("Cliente invalido.")))
                val answer = withContext(Dispatchers.IO) {
                    tenantReply(access, call) { tenant ->
                        originCheck(tenant, customerId, restore = false)?.let { return@tenantReply it }
                        val author = ClientesActivity.author(tenant, permissions, access)
                        if (!archiveLogged(tenant, customerId, author)) return@tenantReply failure(HttpStatusCode.NotFound, "CUSTOMER_NOT_FOUND", tr("Cliente no encontrado."))
                        propagateLogged(access, tenant, permissions.companyCode, customerId, author.actor)
                        noContent()
                    }
                }
                answer(call)
            }

            post("/customers/{customerId}/restore") {
                val permissions = call.requirePermission(access, "clientes.delete") ?: return@post
                val customerId = call.parameters["customerId"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                    ?: return@post call.respond(HttpStatusCode.BadRequest, ClientesErrorResponse("INVALID_CUSTOMER", tr("Cliente invalido.")))
                val answer = withContext(Dispatchers.IO) {
                    tenantReply(access, call) { tenant ->
                        // Only the company where the customer was created restores it; the copies follow.
                        originCheck(tenant, customerId, restore = true)?.let { return@tenantReply it }
                        val author = ClientesActivity.author(tenant, permissions, access)
                        when (restoreLogged(tenant, customerId, author)) {
                            RestoreResult.NotFound -> return@tenantReply failure(HttpStatusCode.NotFound, "CUSTOMER_NOT_FOUND", tr("Cliente no encontrado o no esta archivado."))
                            RestoreResult.EmailTaken -> return@tenantReply failure(HttpStatusCode.Conflict, "CUSTOMER_DUPLICATE_EMAIL", tr("Otro cliente activo ya usa el correo de este cliente."))
                            RestoreResult.Restored -> Unit
                        }
                        propagateLogged(access, tenant, permissions.companyCode, customerId, author.actor)
                        json(HttpStatusCode.OK, activeCustomer(tenant, customerId)!!)
                    }
                }
                answer(call)
            }

            // The customer's history from Clientes and every installed module the user may see.
            get("/customers/{customerId}/history") {
                val permissions = call.requirePermission(access, "clientes.view") ?: return@get
                val customerId = call.parameters["customerId"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                    ?: return@get call.respond(HttpStatusCode.BadRequest, ClientesErrorResponse("INVALID_CUSTOMER", tr("Cliente invalido.")))
                val answer = withContext(Dispatchers.IO) {
                    tenantReply(access, call) { tenant ->
                        if (!ClientesSharing.visible(tenant, customerId)) return@tenantReply failure(HttpStatusCode.NotFound, "CUSTOMER_NOT_FOUND", tr("Cliente no encontrado."))
                        json(HttpStatusCode.OK, CustomerHistoryResponse(access.customerHistory(tenant, permissions, customerId)))
                    }
                }
                answer(call)
            }
        }
    }

    // Blocking database work never runs in Ktor's coroutines: routes build their answer on an IO thread and send it afterwards.
    internal inline fun <reified T : Any> json(status: HttpStatusCode, body: T): ClientesReply = { respond(status, body) }

    internal fun noContent(): ClientesReply = { respond(HttpStatusCode.NoContent) }

    internal fun failure(status: HttpStatusCode, code: String, message: String): ClientesReply = { respond(status, ClientesErrorResponse(code, message)) }

    // Opens the user's company database, runs [block] and closes it; answers 403 when it cannot be opened.
    internal fun tenantReply(access: ModuleAccessService, call: ApplicationCall, block: (Connection) -> ClientesReply): ClientesReply {
        val connection = access.tenantConnection(call) ?: return failure(HttpStatusCode.Forbidden, "TENANT_UNAVAILABLE", tr("No se pudo abrir la empresa."))
        return connection.use(block)
    }

    /**
     * Archiving and restoring belong to the company where the customer was created. Null when this company is the
     * origin; 404 when the customer is not visible here (a hidden copy does not exist for this company); 409 for a copy.
     * Checked before writing anything.
     */
    private fun originCheck(tenant: Connection, customerId: UUID, restore: Boolean): ClientesReply? = when {
        !ClientesSharing.visible(tenant, customerId) -> failure(HttpStatusCode.NotFound, "CUSTOMER_NOT_FOUND", tr("Cliente no encontrado."))
        !ClientesSharing.isOrigin(tenant, customerId) -> failure(
            HttpStatusCode.Conflict, "CUSTOMER_NOT_ORIGIN",
            if (restore) tr("Este cliente se restaura desde la empresa donde se creo.") else tr("Este cliente se archiva desde la empresa donde se creo."),
        )
        else -> null
    }

    /** Copies the change to the linked companies; the ones that could not be updated are logged and returned. */
    internal fun propagateLogged(access: ModuleAccessService, tenant: Connection, companyCode: String, customerId: UUID, actor: ActivityActor): List<String> =
        ClientesSharing.propagate(access, tenant, companyCode, customerId, actor).also { failed ->
            if (failed.isNotEmpty()) log.warn("Customer {} not updated in the linked companies {}", customerId, failed.joinToString())
        }

    // The customer's row whatever its status (a merged duplicate is archived), or null when it does not exist.
    internal fun customerAnyStatus(tenant: Connection, id: UUID): CustomerResponse? = tenant.prepareStatement(
        "SELECT id, display_name, primary_email, primary_phone, status, customer_type, customer_code, email_status, flexible_attributes::text AS flexible_attributes FROM customers WHERE id = ?"
    ).use { query ->
        query.setObject(1, id)
        query.executeQuery().use { rows -> if (rows.next()) rowCustomer(rows) else null }
    }

    /** What a new customer was merged into, when sharing found the same email in a linked company: "name (company)"; null if not merged. */
    internal fun mergedInto(tenant: Connection, id: UUID): String? = tenant.prepareStatement(
        "SELECT kept_name, kept_company_code FROM customer_merges WHERE merged_id = ? AND status = 'merged' ORDER BY created_at DESC LIMIT 1"
    ).use { query ->
        query.setObject(1, id)
        query.executeQuery().use { rows -> if (rows.next()) "${rows.getString(1)} (${rows.getString(2)})" else null }
    }

    // The user's permissions in Clientes when they hold [permissionId]; otherwise answers 401/403 and returns null.
    internal suspend fun ApplicationCall.requirePermission(access: ModuleAccessService, permissionId: String): ModulePermissions? {
        val permissions = requireModuleAccess(access, ClientesModule.id) ?: return null
        if (!permissions.has(permissionId)) {
            respond(HttpStatusCode.Forbidden, ClientesErrorResponse("missing_permission", tr("No tienes permiso para usar esta funcion.")))
            return null
        }
        return permissions
    }

    internal fun activeCustomer(tenant: Connection, id: UUID): CustomerResponse? = tenant.prepareStatement(
        "SELECT id, display_name, primary_email, primary_phone, status, customer_type, customer_code, email_status, flexible_attributes::text AS flexible_attributes FROM customers WHERE id = ? AND status <> 'archived'"
    ).use { query ->
        query.setObject(1, id)
        query.executeQuery().use { rows -> if (rows.next()) rowCustomer(rows) else null }
    }

    // Archived customers keep their history.
    internal fun customerExists(tenant: Connection, id: UUID): Boolean =
        tenant.prepareStatement("SELECT 1 FROM customers WHERE id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { it.next() }
        }

    // Records what changed in an edit (customer history and activity log); an edit that changed nothing is not recorded.
    internal fun recordUpdate(tenant: Connection, id: UUID, before: CustomerResponse, request: CreateCustomerRequest, author: ClientesAuthor) {
        val labels = loadFields(tenant).associate { it.fieldKey to it.label }
        ClientesActivity.changes(before, request, labels, ClientesTextSpecs.textareaKeys(tenant).toSet())?.let { ClientesActivity.record(tenant, id, "updated", it, author) }
        ClientesLog.customerUpdated(tenant, author.actor, id, before, request, labels)
    }

    // The write, its history row and its activity-log row in one transaction (routes and agent tools share them).
    internal fun createCustomerLogged(tenant: Connection, id: UUID, request: CreateCustomerRequest, author: ClientesAuthor) = ClientesLog.atomically(tenant) {
        upsertCustomer(tenant, id, request, insert = true)
        ClientesActivity.record(tenant, id, "created", "", author)
        ClientesLog.customerCreated(tenant, author.actor, id, request, loadFields(tenant).associate { it.fieldKey to it.label })
    }

    /** False when the customer does not exist (or is archived): nothing is written then. */
    internal fun updateCustomerLogged(
        tenant: Connection, id: UUID, before: CustomerResponse, request: CreateCustomerRequest, author: ClientesAuthor, resetOriginals: Set<String> = emptySet(),
    ): Boolean = ClientesLog.atomically(tenant) {
        if (!upsertCustomer(tenant, id, request, insert = false)) return@atomically false
        RecordTextForm.reset(tenant, ClientesTextSpecs.Customer, id, resetOriginals)
        recordUpdate(tenant, id, before, request, author)
        true
    }

    internal fun archiveLogged(tenant: Connection, id: UUID, author: ClientesAuthor): Boolean = ClientesLog.atomically(tenant) {
        if (!archiveCustomer(tenant, id)) return@atomically false
        ClientesActivity.record(tenant, id, "archived", "", author)
        ClientesLog.customerStatus(tenant, author.actor, id, ActivityActions.Archived) { "Archivo el cliente $it." }
        true
    }

    internal fun restoreLogged(tenant: Connection, id: UUID, author: ClientesAuthor): RestoreResult = ClientesLog.atomically(tenant) {
        val result = restoreCustomer(tenant, id)
        if (result == RestoreResult.Restored) {
            ClientesActivity.record(tenant, id, "restored", "", author)
            ClientesLog.customerStatus(tenant, author.actor, id, ActivityActions.Restored) { "Restauro el cliente $it." }
        }
        result
    }

    /**
     * Creates a custom field for an agent (the MCP tool): its texts are NOT what the staff wrote in the field editor, so they are saved as base text
     * and never go to the translator (see [ClientesFields.create], `writtenByStaff`); [env] is accepted for the callers that have one.
     */
    internal fun createFieldLogged(tenant: Connection, request: CreateCustomerFieldRequest, author: ClientesAuthor, env: ClientesFieldTexts.Env? = null): CustomerFieldResponse =
        ClientesFields.create(tenant, request, env, author)

    internal fun deleteFieldLogged(tenant: Connection, fieldId: UUID, author: ClientesAuthor): CustomerFieldResponse? = ClientesLog.atomically(tenant) {
        val deleted = deleteField(tenant, fieldId) ?: return@atomically null
        ClientesActivity.recordCompany(tenant, "field_deleted", fieldDeletedBody(deleted), author)
        ClientesLog.record(
            tenant, author.actor, ClientesLog.Field, deleted.id, deleted.label, ActivityActions.SettingsChanged,
            "Borro el campo personalizado ${deleted.label} de clientes (los valores de los clientes se conservan).",
            ActivityChanges.deleted(ClientesLog.fieldValues(deleted), ClientesLog.FieldLabels),
        )
        deleted
    }

    /** Whether the key and type of the request are valid; a blank key is valid (it is made from the label). */
    internal fun validField(request: CreateCustomerFieldRequest): Boolean =
        (request.fieldKey.isBlank() || ClientesFields.validKey(request.fieldKey)) && request.label.isNotBlank() && request.fieldType.trim() in ClientesModule.fieldTypes

    /** Deactivates a custom field (its values stay in the customers). Null when it does not exist or is already inactive. */
    internal fun deleteField(tenant: Connection, fieldId: UUID): CustomerFieldResponse? {
        val deleted = tenant.prepareStatement("UPDATE customer_field_definitions SET is_active = FALSE WHERE id = ? AND is_active = TRUE").use { update ->
            update.setObject(1, fieldId)
            update.executeUpdate() == 1
        }
        if (!deleted) return null
        val sections = ClientesFieldSections.all(tenant)
        return ClientesFields.byId(tenant, fieldId)?.let { ClientesFields.response(it, sections).copy(active = false) }
    }

    internal fun fieldCreatedBody(field: CustomerFieldResponse): String =
        "Campo ${field.label} (${field.fieldKey}), tipo ${field.fieldType}${if (field.required) ", obligatorio" else ""}"

    internal fun fieldDeletedBody(field: CustomerFieldResponse): String = "Campo ${field.label} (${field.fieldKey})"

    enum class RestoreResult { Restored, NotFound, EmailTaken }

    // Brings an archived customer back; not when another active customer already uses its email (they would be duplicates).
    internal fun restoreCustomer(tenant: Connection, customerId: UUID): RestoreResult {
        val email = tenant.prepareStatement("SELECT primary_email FROM customers WHERE id = ? AND status = 'archived'").use { query ->
            query.setObject(1, customerId)
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        } ?: return RestoreResult.NotFound
        if (emailExists(tenant, email, customerId)) return RestoreResult.EmailTaken
        val restored = tenant.prepareStatement("UPDATE customers SET status = 'active', updated_at = CURRENT_TIMESTAMP WHERE id = ? AND status = 'archived'").use { update ->
            update.setObject(1, customerId)
            update.executeUpdate() == 1
        }
        return if (restored) RestoreResult.Restored else RestoreResult.NotFound
    }

    // After creating a customer: copies it to the linked companies at once. Never fails the creation; the background job copies it anyway.
    internal fun shareNew(access: ModuleAccessService, tenant: Connection, companyCode: String, customerId: UUID, actor: ActivityActor) {
        try {
            ClientesLinking.shareNew(access, tenant, companyCode, customerId, actor)
        } catch (failure: Exception) {
            log.warn("New customer {} not copied to the linked companies yet: {}", customerId, ClientesLinking.describe(failure))
        }
    }

    // Customers are archived, never deleted. False when the customer does not exist or is already archived.
    internal fun archiveCustomer(tenant: Connection, customerId: UUID): Boolean =
        tenant.prepareStatement("UPDATE customers SET status = 'archived', updated_at = CURRENT_TIMESTAMP WHERE id = ? AND status <> 'archived'").use { update ->
            update.setObject(1, customerId)
            update.executeUpdate() == 1
        }

    internal fun validateCustomerRequest(connection: Connection, request: CreateCustomerRequest): ClientesErrorResponse? {
        // Email and phone are optional since V005; only the name is required.
        if (request.displayName.isBlank()) {
            return ClientesErrorResponse("CUSTOMER_REQUIRED_FIELDS", tr("El nombre es obligatorio."))
        }
        val fields = loadFields(connection).filter { it.required && it.active }
        val missing = fields.firstOrNull { field -> request.dynamicFields[field.fieldKey] == null }
        return missing?.let { ClientesErrorResponse("CUSTOMER_DYNAMIC_FIELD_REQUIRED", tr("El campo {0} es obligatorio.", it.label)) }
    }

    /** The active custom fields in the base language (Spanish), section by section; what the logs, the validation and the agents read. */
    internal fun loadFields(connection: Connection): List<CustomerFieldResponse> = ClientesFields.responses(connection)

    // Una copia oculta (de una empresa ya desvinculada) no bloquea un correo: solo cuentan los clientes visibles.
    internal const val EmailExistsSql =
        "SELECT 1 FROM customers WHERE lower(primary_email) = lower(?) AND status <> 'archived' AND ${CustomerSql.Visible} AND (CAST(? AS uuid) IS NULL OR id <> ?)"

    /** Si el correo cambio de verdad (sin mayusculas ni espacios): solo entonces se consultan las demas empresas. */
    internal fun emailChanged(before: String, after: String): Boolean = !before.trim().equals(after.trim(), ignoreCase = true)

    /** Mensaje de conflicto si cambiar el correo choca con un cliente de las empresas vinculadas; null si no hay choque. */
    internal fun emailChangeConflict(access: ModuleAccessService, tenant: Connection, companyCode: String, customerId: UUID, before: String, after: String, owner: Boolean): String? =
        if (after.isBlank() || !emailChanged(before, after)) null else ClientesSharing.emailChangeConflict(access, tenant, companyCode, customerId, after.trim(), owner)

    // Customers without email never collide with each other.
    internal fun emailExists(connection: Connection, email: String, excluding: UUID?): Boolean = email.isNotBlank() && connection.prepareStatement(
        EmailExistsSql
    ).use { query ->
        query.setString(1, email)
        query.setObject(2, excluding)
        query.setObject(3, excluding)
        query.executeQuery().use { it.next() }
    }

    internal fun upsertCustomer(connection: Connection, id: UUID, request: CreateCustomerRequest, insert: Boolean): Boolean {
        val sql = if (insert) {
            "INSERT INTO customers (id, display_name, primary_email, primary_phone, status, flexible_attributes) VALUES (?, ?, ?, ?, 'active', CAST(? AS jsonb))"
        } else {
            "UPDATE customers SET display_name = ?, primary_email = ?, primary_phone = ?, flexible_attributes = CAST(? AS jsonb), status = 'active', updated_at = CURRENT_TIMESTAMP WHERE id = ? AND status <> 'archived'"
        }
        connection.prepareStatement(sql).use { statement ->
            if (insert) {
                statement.setObject(1, id); statement.setString(2, request.displayName.trim()); statement.setString(3, request.primaryEmail.trim()); statement.setString(4, request.primaryPhone.trim()); statement.setString(5, request.dynamicFields.toString())
            } else {
                statement.setString(1, request.displayName.trim()); statement.setString(2, request.primaryEmail.trim()); statement.setString(3, request.primaryPhone.trim()); statement.setString(4, request.dynamicFields.toString()); statement.setObject(5, id)
            }
            return statement.executeUpdate() == 1
        }
    }

    // The database generates the code on insert (customers_generate_code) and it never changes.
    internal fun customerCode(connection: Connection, id: UUID): String = connection.prepareStatement(
        "SELECT customer_code FROM customers WHERE id = ?"
    ).use { query ->
        query.setObject(1, id)
        query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else "" }
    }

    internal fun rowCustomer(rows: java.sql.ResultSet): CustomerResponse = CustomerResponse(
        id = rows.getObject("id", UUID::class.java).toString(),
        displayName = rows.getString("display_name"),
        primaryEmail = rows.getString("primary_email"),
        primaryPhone = rows.getString("primary_phone"),
        status = rows.getString("status"),
        customerType = rows.getString("customer_type"),
        customerCode = rows.getString("customer_code"),
        emailStatus = rows.getString("email_status").orEmpty(),
        dynamicFields = Json.parseToJsonElement(rows.getString("flexible_attributes")).jsonObject,
    )

    private fun CreateCustomerRequest.toResponse(id: UUID, status: String, customerCode: String): CustomerResponse =
        CustomerResponse(id.toString(), displayName.trim(), primaryEmail.trim(), primaryPhone.trim(), status, dynamicFields, customerCode = customerCode)
}

@Serializable
data class CreateCustomerRequest(
    val displayName: String,
    val primaryEmail: String,
    val primaryPhone: String,
    val dynamicFields: JsonObject = JsonObject(emptyMap()),
    // What the form was drawn with, as the page gave it (CustomerResponse.textParams: "orig0", "tran0"); absent: the texts are saved as sent.
    val textParams: Map<String, String> = emptyMap(),
)

@Serializable
data class CreateCustomerFieldRequest(
    // Blank: made from the label (Spanish). Never changes afterwards.
    val fieldKey: String = "",
    // What the person wrote, in the language of their interface (the server translates it to Spanish, the base language).
    val label: String,
    val fieldType: String,
    val controlType: String = "",
    val required: Boolean = false,
    val displayOrder: Int = 0,
    // Absent or blank: "Datos del cliente".
    val sectionId: String? = null,
    // The name in other languages, by code ("es", "en"); absent: none written.
    val labelTranslations: Map<String, String>? = null,
    // Options of a select / multi_select field, one per entry in the language of the person; the other languages line by line.
    val options: List<String> = emptyList(),
    val optionsByLanguage: Map<String, List<String>> = emptyMap(),
)

/** Changes of a field: what is null stays as it is. The key and the type never change. */
@Serializable
data class UpdateCustomerFieldRequest(
    val label: String? = null,
    val labelTranslations: Map<String, String>? = null,
    val required: Boolean? = null,
    val displayOrder: Int? = null,
    val sectionId: String? = null,
    val options: List<String>? = null,
    val optionsByLanguage: Map<String, List<String>> = emptyMap(),
)

/**
 * A custom field. [label] and [optionLabels] are in the language of who reads (manual translation, else the automatic one, else the base
 * text); [baseLabel], [options] (the values customers store, in Spanish), [labelTranslations] and [optionTranslations] are for the editor.
 * [sectionId] and [section] say where it goes; [notice] is filled after a save when a name could not be translated to the base language.
 */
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
    val optionTranslations: Map<String, Map<String, String>> = emptyMap(),
    val notice: String = "",
)

/** [sections] come in order ("Datos del cliente" first); [fields] come section by section. */
@Serializable
data class CustomerFieldsResponse(val fields: List<CustomerFieldResponse>, val sections: List<CustomerFieldSectionResponse> = emptyList())

@Serializable
data class CustomerResponse(val id: String, val displayName: String, val primaryEmail: String, val primaryPhone: String, val status: String, val dynamicFields: JsonObject = JsonObject(emptyMap()), val customerType: String = "general", val customerCode: String = "", val emailStatus: String = "",
    // Only in the page of customers: for each textarea field of [dynamicFields] (the saved Spanish) that this reader sees in another form, what they see; and
    // what the form sends back as `textParams` when it saves (the Core's orig0 / tran0).
    val textShown: Map<String, CustomerTextShown> = emptyMap(), val textParams: Map<String, String> = emptyMap())

@Serializable
data class CustomersResponse(val customers: List<CustomerResponse>, val nextCursor: String? = null)

@Serializable
data class CustomerHistoryResponse(val entries: List<CustomerHistoryEntry>)

@Serializable
data class ClientesErrorResponse(val code: String, val message: String)

/** Lista y busqueda de clientes con paginacion por cursor (lower(display_name), id); la migracion V011 crea los indices. */
object CustomerQuery {
    const val PageSize = 200

    class Cursor(val sortName: String, val id: UUID)

    /** Condicion SQL y sus parametros en orden (cadenas y UUID, para setObject). */
    class Filter(val where: String, val params: List<Any>)

    // El cursor lleva el id (36 caracteres fijos), un separador y el nombre en minusculas tal como lo calcula PostgreSQL.
    fun encodeCursor(sortName: String, id: UUID): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("$id|$sortName".toByteArray(Charsets.UTF_8))

    fun decodeCursor(text: String): Cursor? = runCatching {
        val raw = String(java.util.Base64.getUrlDecoder().decode(text), Charsets.UTF_8)
        if (raw.length < 37 || raw[36] != '|') null else Cursor(raw.substring(37), UUID.fromString(raw.substring(0, 36)))
    }.getOrNull()

    fun escapeLike(text: String): String = text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    /** Condicion de la pagina: visibles y no archivados, busqueda [q] (prefijo de nombre, correo o telefono; codigo exacto) y cursor. */
    fun filter(q: String, cursor: Cursor?, emailState: String = ""): Filter {
        val parts = mutableListOf("status <> 'archived'", CustomerSql.Visible)
        val params = mutableListOf<Any>()
        emailStateCondition(emailState)?.let { parts += it }
        val term = q.trim().take(100)
        if (term.isNotEmpty()) {
            parts += "(lower(display_name) LIKE ? OR lower(primary_email) LIKE ? OR customer_code = ? OR primary_phone LIKE ?)"
            params += escapeLike(term.lowercase()) + "%"
            params += escapeLike(term.lowercase()) + "%"
            params += term.uppercase()
            params += escapeLike(term) + "%"
        }
        if (cursor != null) {
            parts += "(lower(display_name), id) > (?, ?)"
            params += cursor.sortName
            params += cursor.id
        }
        return Filter(parts.joinToString(" AND "), params)
    }

    /** SQL de una pagina ordenada por nombre y id; pide una fila de mas para saber si hay otra pagina. */
    fun pageSql(filter: Filter): String =
        """
        SELECT id, display_name, primary_email, primary_phone, status, customer_type, customer_code, email_status,
            flexible_attributes::text AS flexible_attributes, lower(display_name) AS sort_name
        FROM customers
        WHERE ${filter.where}
        ORDER BY lower(display_name), id
        LIMIT ?
        """.trimIndent()

    /** The values of the email state filter: "verified", "unverified" (waiting for the code) or "unknown" (no state); anything else is no filter. */
    val EmailStates = setOf("verified", "unverified", "unknown")

    fun emailStateCondition(emailState: String): String? = when (emailState) {
        "verified" -> "email_status = 'verified'"
        "unverified" -> "email_status = 'unverified'"
        "unknown" -> "email_status IS NULL"
        else -> null
    }

    fun page(tenant: Connection, q: String, cursor: Cursor?, limit: Int, emailState: String = ""): CustomersResponse {
        val filter = filter(q, cursor, emailState)
        val rows = tenant.prepareStatement(pageSql(filter)).use { query ->
            filter.params.forEachIndexed { index, value -> query.setObject(index + 1, value) }
            query.setInt(filter.params.size + 1, limit + 1)
            query.executeQuery().use { result ->
                buildList { while (result.next()) add(ClientesServerModule.rowCustomer(result) to result.getString("sort_name")) }
            }
        }
        val shown = rows.take(limit)
        val next = if (rows.size > limit) shown.last().let { (customer, sortName) -> encodeCursor(sortName, UUID.fromString(customer.id)) } else null
        return CustomersResponse(shown.map { it.first }, next)
    }
}

// What a route answers, built on an IO thread and sent afterwards.
internal typealias ClientesReply = suspend ApplicationCall.() -> Unit

class ClientesServerModuleProvider : ServerModuleProvider { override fun create(): ServerModule = ClientesServerModule }
