package com.ideasdeveloper.bms.modules.clientes

import com.ideasdeveloper.bms.server.modules.CustomerSql
import com.ideasdeveloper.bms.server.modules.McpSchema
import com.ideasdeveloper.bms.server.modules.ModuleMcp
import com.ideasdeveloper.bms.server.modules.McpPreviewRow
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.McpToolCall
import com.ideasdeveloper.bms.server.modules.McpToolException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import java.util.UUID

/** Agent tools of Clientes; the same permissions and validations as the customer routes. */
object ClientesMcpTools {
    private const val Columns =
        "id, display_name, primary_email, primary_phone, status, customer_type, customer_code, email_status, flexible_attributes::text AS flexible_attributes"

    private val customerArguments = mapOf(
        "displayName" to McpSchema.string("Nombre."),
        "primaryEmail" to McpSchema.string("Correo.", format = "email"),
        "primaryPhone" to McpSchema.string("Telefono con codigo de pais, ej. +50760000000."),
        "dynamicFields" to buildJsonObject {
            put("type", "object")
            put("description", "Campos personalizados por clave (list_customer_fields); los enviados se combinan con los actuales.")
        },
    )

    // What this module tells agents about itself (see ModuleMcp).
    val mcp: ModuleMcp
        get() = ModuleMcp(Instructions, tools)

    private const val Instructions =
        "Clientes es la base de contactos de la empresa; otros modulos (CRM, hotspot) usan estos mismos clientes. " +
            "Busca antes de crear: no hay dos clientes con el mismo correo. Cada cliente tiene un codigo " +
            "(customerCode) que tambien lo identifica. Los campos personalizados se envian en dynamicFields por su clave (list_customer_fields). " +
            "Archivar no borra al cliente: deja de aparecer en listas y busquedas; restore_customer lo restaura. Borrar un campo personalizado lo oculta pero conserva los valores. " +
            "emailStatus: vacio, unverified (aun no confirmo el codigo enviado) o verified; search_customers lo filtra con emailState; cambiar el correo lo borra. " +
            "get_customer_history reune lo que paso con el cliente en los modulos (cambios, leads, reservas, WiFi). " +
            "Las empresas del mismo dueno se pueden vincular: se comparten TODOS sus clientes y los de mismo correo " +
            "Y mismo nombre se fusionan solos (queda el mas antiguo). Con el mismo correo y otro nombre NO se fusionan: quedan " +
            "'por revisar' (reasonCode name_differs) hasta decidir fusionar (merge_manually) o separar (separate_merge). " +
            "Antes de archivar, borrar un campo, enlazar o desenlazar cuentas (unlink_user_account), vincular, desvincular o fusionar empresas, fusionar o separar clientes (merge_manually, separate_merge), confirma con el usuario y no lo encadenes sin que la pida."

    val tools = listOf(
        McpTool(
            name = "search_customers",
            title = "Buscar clientes",
            description = "Busca por el inicio del nombre, correo o telefono, o por el codigo completo. Sin texto, los mas recientes. " +
                "Con texto, por nombre; si hay mas, trae nextCursor: envialo en after.",
            permission = "clientes.view",
            readOnly = true,
            inputSchema = McpSchema.obj(
                mapOf(
                    "query" to McpSchema.string("Inicio del nombre, correo o telefono, o codigo completo."),
                    "limit" to McpSchema.integer("Maximo de resultados.", 1, 100),
                    "after" to McpSchema.string("nextCursor de la respuesta anterior."),
                    "emailState" to McpSchema.string("Estado del correo: verified, unverified o unknown (sin estado)."),
                ),
            ),
        ) { call -> search(call) },
        McpTool(
            name = "get_customer",
            title = "Ver cliente",
            description = "Ficha completa de un cliente por id o customerCode, con sus roles (Cliente, y Usuario si tiene cuenta enlazada).",
            permission = "clientes.view",
            readOnly = true,
            inputSchema = McpSchema.obj(
                mapOf(
                    "id" to McpSchema.uuid("Id del cliente."),
                    "customerCode" to McpSchema.string("Si no se tiene el id."),
                ),
            ),
        ) { call -> customer(call) },
        McpTool(
            name = "get_customer_history",
            title = "Historial del cliente",
            description = "Historial del cliente, el mas reciente primero: quien lo creo, edito o archivo y que cambio, y lo que registran los otros modulos (leads y reservas del CRM, WiFi del hotspot...). Incluye archivados.",
            permission = "clientes.view",
            readOnly = true,
            inputSchema = McpSchema.obj(
                mapOf(
                    "id" to McpSchema.uuid("Id del cliente."),
                    "limit" to McpSchema.integer("Maximo de eventos.", 1, 200),
                ),
                required = listOf("id"),
            ),
        ) { call -> history(call) },
        McpTool(
            name = "list_customer_fields",
            title = "Campos personalizados de clientes",
            description = "Lista los campos personalizados de clientes: clave, tipo y si son obligatorios.",
            permission = "clientes.view",
            readOnly = true,
        ) { call -> Json.encodeToJsonElement(CustomerFieldsResponse(ClientesServerModule.loadFields(call.tenant))) },
        McpTool(
            name = "create_customer",
            title = "Crear cliente",
            description = "Crea un cliente; no admite un correo que ya use otro.",
            permission = "clientes.create",
            inputSchema = McpSchema.obj(customerArguments, required = listOf("displayName")),
        ) { call -> create(call) },
        McpTool(
            name = "update_customer",
            title = "Editar cliente",
            description = "Modifica un cliente; solo lo enviado.",
            permission = "clientes.edit",
            inputSchema = McpSchema.obj(customerArguments + ("id" to McpSchema.uuid("Id del cliente.")), required = listOf("id")),
        ) { call -> update(call) },
        McpTool(
            name = "archive_customer",
            title = "Archivar cliente",
            description = "Archiva un cliente; conserva sus datos e historial.",
            permission = "clientes.delete",
            inputSchema = McpSchema.obj(mapOf("id" to McpSchema.uuid("Id del cliente.")), required = listOf("id")),
        ) { call -> archive(call) },
        McpTool(
            name = "create_customer_field",
            title = "Crear campo personalizado de clientes",
            description = "Agrega un campo personalizado a la ficha de todos los clientes. Revisa antes list_customer_fields.",
            permission = "clientes.fields.manage",
            inputSchema = McpSchema.obj(
                mapOf(
                    "fieldKey" to McpSchema.string("Unica, [a-z][a-z0-9_]*, hasta 63; ej. fecha_nacimiento."),
                    "label" to McpSchema.string("Nombre visible."),
                    "fieldType" to McpSchema.string("Tipo.", ClientesModule.fieldTypes.sorted()),
                    "required" to McpSchema.boolean("Obligatorio al crear o editar clientes."),
                    "displayOrder" to McpSchema.integer("Orden; menor va antes.", 0, 10_000),
                    "sectionId" to McpSchema.uuid("Seccion (sections de list_customer_fields); sin ella, Datos del cliente."),
                ),
                required = listOf("fieldKey", "label", "fieldType"),
            ),
        ) { call -> createField(call) },
        McpTool(
            name = "restore_customer",
            title = "Restaurar cliente",
            description = "Restaura un cliente archivado en la empresa donde se creo; vuelve a las empresas vinculadas. No se puede si otro cliente activo usa su correo.",
            permission = "clientes.delete",
            inputSchema = McpSchema.obj(mapOf("id" to McpSchema.uuid("Id del cliente archivado.")), required = listOf("id")),
        ) { call -> restore(call) },
        McpTool(
            name = "delete_customer_field",
            title = "Borrar campo personalizado de clientes",
            description = "Borra un campo personalizado: sale de la ficha y los formularios; los valores guardados se conservan.",
            permission = "clientes.fields.manage",
            preview = { call -> fieldPreview(call) },
            inputSchema = McpSchema.obj(mapOf("id" to McpSchema.uuid("Id del campo.")), required = listOf("id")),
        ) { call -> deleteField(call) },
        McpTool(
            name = "link_user_account",
            title = "Enlazar cuenta de usuario a un cliente",
            description = "Enlaza una cuenta de usuario (userId o su correo) con la ficha de cliente de MISMO correo; sin ficha, la crea con el nombre y correo de la cuenta. " +
                "Nunca enlaza a una ficha con otro correo. No da permisos a la cuenta. El correo de la cuenta no se verifica: confirma con el usuario que es de esa persona.",
            permission = ClientesAccounts.LinkPermission,
            inputSchema = McpSchema.obj(
                mapOf(
                    "userId" to McpSchema.uuid("Id de la cuenta de usuario."),
                    "email" to McpSchema.string("Correo de la cuenta, si no hay userId.", format = "email"),
                ),
            ),
            handler = { call -> linkUserAccount(call) },
        ),
        McpTool(
            name = "unlink_user_account",
            title = "Desenlazar cuenta de usuario de un cliente",
            description = "Quita el enlace entre una cuenta y su ficha de cliente (por userId o customerId); no borra ninguna.",
            permission = ClientesAccounts.LinkPermission,
            inputSchema = McpSchema.obj(
                mapOf(
                    "userId" to McpSchema.uuid("Id de la cuenta de usuario."),
                    "customerId" to McpSchema.uuid("Id del cliente."),
                ),
            ),
            handler = { call -> unlinkUserAccount(call) },
        ),
        McpTool(
            name = "get_company_links",
            title = "Empresas vinculadas",
            description = "Muestra las empresas vinculadas para compartir clientes, las vinculables, el avance de la copia y cuantas fusiones estan por revisar.",
            permission = "clientes.share",
            readOnly = true,
            handler = ownerOnly { call -> companyLinks(call) },
        ),
        McpTool(
            name = "link_company",
            title = "Vincular empresa",
            description = "Vincula otra empresa del mismo dueno: se comparten TODOS los clientes de ambas. La copia se hace en segundo plano.",
            permission = "clientes.share",
            inputSchema = McpSchema.obj(mapOf("companyCode" to McpSchema.string("Codigo de la empresa (get_company_links).")), required = listOf("companyCode")),
            handler = ownerOnly { call -> link(call) },
        ),
        McpTool(
            name = "unlink_company",
            title = "Desvincular empresa",
            description = "Desvincula una empresa del grupo: deja de ver los clientes de las demas y las demas los suyos. No borra clientes.",
            permission = "clientes.share",
            inputSchema = McpSchema.obj(mapOf("companyCode" to McpSchema.string("Codigo de la empresa.")), required = listOf("companyCode")),
            handler = ownerOnly { call -> unlink(call) },
        ),
        McpTool(
            name = "list_merge_reviews",
            title = "Fusiones por revisar",
            description = "Lista las fusiones de clientes duplicados (mismo correo) por revisar o ya hechas, con reason y reasonCode (name_differs = mismo correo y nombre distinto, accounts, code, incomplete, copy, edit). " +
                "Las name_differs esperan decision: merge_manually o separate_merge.",
            permission = "clientes.share",
            readOnly = true,
            inputSchema = McpSchema.obj(mapOf("limit" to McpSchema.integer("Maximo.", 1, 200))),
            handler = ownerOnly { call -> mergeReviews(call) },
        ),
        McpTool(
            name = "separate_merge",
            title = "Separar clientes fusionados",
            description = "Deshace una fusion: el cliente fusionado vuelve a estar activo con sus registros y no se vuelven a fusionar solos. Los campos completados en el que quedo no se deshacen.",
            permission = "clientes.share",
            inputSchema = McpSchema.obj(
                mapOf(
                    "companyCode" to McpSchema.string("Empresa de la fusion (list_merge_reviews)."),
                    "mergeId" to McpSchema.uuid("Id de la fusion (list_merge_reviews)."),
                ),
                required = listOf("companyCode", "mergeId"),
            ),
            handler = ownerOnly { call -> separate(call) },
        ),
        McpTool(
            name = "merge_manually",
            title = "Fusionar clientes por decision del dueno",
            description = "Fusiona dos clientes por revisar (mismo correo, nombre distinto): el mas antiguo se queda, el otro se archiva y sus referencias e historial pasan al que queda. No completa campos. Se deshace con separate_merge. Muestra al usuario los dos nombres.",
            permission = "clientes.share",
            inputSchema = McpSchema.obj(
                mapOf(
                    "companyCode" to McpSchema.string("Empresa de la decision (list_merge_reviews)."),
                    "mergeId" to McpSchema.uuid("Id de la decision (list_merge_reviews)."),
                ),
                required = listOf("companyCode", "mergeId"),
            ),
            handler = ownerOnly { call -> mergeManually(call) },
        ),
    )

    private fun search(call: McpToolCall): JsonElement {
        val query = call.string("query", 100)
        val limit = call.int("limit", 20, 1..100)
        val after = call.string("after", 400)
        val cursor = after.takeIf { it.isNotEmpty() }?.let { CustomerQuery.decodeCursor(it) ?: throw McpToolException("El cursor 'after' no es valido: usa el nextCursor de la respuesta anterior.") }
        // Sin texto ni cursor: los mas recientes. Con texto (prefijo de nombre o correo, codigo exacto) o cursor: por nombre, paginado.
        val emailState = call.string("emailState", 20)
        if (emailState.isNotEmpty() && emailState !in CustomerQuery.EmailStates) throw McpToolException("emailState debe ser verified, unverified o unknown.")
        if (query.isBlank() && cursor == null && emailState.isEmpty()) return Json.encodeToJsonElement(CustomersResponse(recent(call, limit)))
        return Json.encodeToJsonElement(CustomerQuery.page(call.tenant, query, cursor, limit, emailState))
    }

    private fun recent(call: McpToolCall, limit: Int): List<CustomerResponse> = call.tenant.prepareStatement(
        "SELECT $Columns FROM customers WHERE status <> 'archived' AND ${CustomerSql.Visible} ORDER BY created_at DESC, id LIMIT ?"
    ).use { statement ->
        statement.setInt(1, limit)
        statement.executeQuery().use { rows -> buildList { while (rows.next()) add(ClientesServerModule.rowCustomer(rows)) } }
    }

    private fun customer(call: McpToolCall): JsonElement {
        val id = call.uuid("id")
        val code = call.string("customerCode", 64)
        if (id == null && code.isEmpty()) throw McpToolException("Envia el id o el codigo del cliente.")
        val found = find(call, id, code) ?: throw McpToolException("Cliente no encontrado.")
        // Reading a customer through the assistant counts as opening it: what was never evaluated is queued ahead of the rest (never fails the reading).
        customerId(found)?.let { cid ->
            runCatching { call.access.textTranslation.records.opened(call.tenant, ClientesTextSpecs.Customer, listOf(ClientesTextSpecs.stateOf(call.tenant, cid, found.dynamicFields))) }
        }
        val link = customerId(found)?.let { cid -> if (ClientesAccounts.supported(call.tenant)) ClientesAccounts.linkOf(call.tenant, cid) else null }
        val showAccount = ClientesAccounts.canSeeAccount(call.permissions)
        // The account (name, email) is shown only to who may link accounts; everyone else just sees the role "Usuario".
        val account = link?.account?.takeIf { showAccount }
        return JsonObject(
            Json.encodeToJsonElement(found).jsonObject +
                ("roles" to JsonArray(ClientesAccounts.roles(link, showAccount).map { JsonPrimitive(it) })) +
                (if (account != null) mapOf("userAccount" to buildJsonObject { put("id", account.id.toString()); put("name", account.name); put("email", account.email) }) else emptyMap()),
        )
    }

    private fun customerId(customer: CustomerResponse): UUID? = runCatching { UUID.fromString(customer.id) }.getOrNull()

    private fun accountFrom(call: McpToolCall): ClientesAccounts.Account? {
        val userId = call.uuid("userId")
        val email = call.string("email", 200)
        if (userId == null && email.isEmpty()) throw McpToolException("Envia userId o email de la cuenta.")
        return if (userId != null) ClientesAccounts.accountById(call.tenant, userId) else ClientesAccounts.accountByEmail(call.tenant, email)
    }

    private fun linkUserAccount(call: McpToolCall): JsonElement {
        if (!ClientesAccounts.canLink(call.permissions)) throw McpToolException("No tienes permiso para enlazar cuentas de usuario a clientes.")
        val account = accountFrom(call) ?: throw McpToolException("No hay una cuenta activa con ese id o correo (o el correo esta en varias cuentas: usa el userId).")
        val result = try {
            ClientesAccounts.linkAccount(call.access, call.tenant, call.permissions.companyCode, call.permissions, account.id, author(call))
        } catch (failure: ClientesSharingException) {
            throw McpToolException(failure.message.orEmpty())
        }
        return buildJsonObject {
            put("customerId", result.customerId.toString())
            put("created", result.created)
            put("result", result.message)
        }
    }

    private fun unlinkUserAccount(call: McpToolCall): JsonElement {
        if (!ClientesAccounts.canLink(call.permissions)) throw McpToolException("No tienes permiso para enlazar cuentas de usuario a clientes.")
        val customerId = call.uuid("customerId") ?: run {
            val userId = call.uuid("userId") ?: throw McpToolException("Envia userId o customerId.")
            call.tenant.prepareStatement("SELECT customer_id FROM customer_accounts WHERE account_kind = ? AND account_id = ?").use { query ->
                query.setString(1, ClientesAccounts.UserKind)
                query.setObject(2, userId)
                query.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null }
            } ?: throw McpToolException("Esa cuenta no esta enlazada a ningun cliente.")
        }
        if (!ClientesSharing.visible(call.tenant, customerId)) throw McpToolException("Cliente no encontrado.")
        val message = try {
            ClientesAccounts.unlink(call.tenant, customerId, call.permissions, author(call))
        } catch (failure: ClientesSharingException) {
            throw McpToolException(failure.message.orEmpty())
        }
        return buildJsonObject { put("result", message) }
    }

    private fun create(call: McpToolCall): JsonElement {
        val request = CreateCustomerRequest(
            displayName = call.requiredString("displayName", 200),
            primaryEmail = call.string("primaryEmail", 200),
            primaryPhone = call.string("primaryPhone", 50),
            dynamicFields = call.arguments["dynamicFields"] as? JsonObject ?: JsonObject(emptyMap()),
        )
        ClientesServerModule.validateCustomerRequest(call.tenant, request)?.let { throw McpToolException(it.message) }
        if (ClientesServerModule.emailExists(call.tenant, request.primaryEmail, null)) throw McpToolException("Ya existe un cliente con ese correo.")
        val id = UUID.randomUUID()
        val author = author(call)
        ClientesServerModule.createCustomerLogged(call.tenant, id, request, author)
        ClientesServerModule.shareNew(call.access, call.tenant, call.permissions.companyCode, id, author.actor)
        // Sharing may have merged the new customer into an older one with the same email: it is then archived.
        val created = find(call, id, "")
        if (created != null) return Json.encodeToJsonElement(created)
        val into = ClientesServerModule.mergedInto(call.tenant, id) ?: "un cliente existente con el mismo correo"
        return buildJsonObject {
            put("id", id.toString())
            put("merged", true)
            put("result", "El cliente se fusiono con $into porque tiene el mismo correo; queda el mas antiguo. Busca ese cliente para seguir.")
        }
    }

    private fun update(call: McpToolCall): JsonElement {
        val id = call.requiredUuid("id")
        val current = find(call, id, "") ?: throw McpToolException("Cliente no encontrado.")
        val dynamic = call.arguments["dynamicFields"] as? JsonObject
        val request = CreateCustomerRequest(
            displayName = if (call.has("displayName")) call.requiredString("displayName", 200) else current.displayName,
            primaryEmail = if (call.has("primaryEmail")) call.string("primaryEmail", 200) else current.primaryEmail,
            primaryPhone = if (call.has("primaryPhone")) call.string("primaryPhone", 50) else current.primaryPhone,
            dynamicFields = if (dynamic != null) JsonObject(current.dynamicFields + dynamic) else current.dynamicFields,
        )
        ClientesServerModule.validateCustomerRequest(call.tenant, request)?.let { throw McpToolException(it.message) }
        if (ClientesServerModule.emailExists(call.tenant, request.primaryEmail, id)) throw McpToolException("Ya existe otro cliente con ese correo.")
        // Un cambio de correo no puede chocar con un cliente de las empresas vinculadas (aunque aqui no se vea).
        ClientesServerModule.emailChangeConflict(call.access, call.tenant, call.permissions.companyCode, id, current.primaryEmail, request.primaryEmail, call.permissions.businessOwner)
            ?.let { throw McpToolException(it) }
        val author = author(call)
        if (!ClientesServerModule.updateCustomerLogged(call.tenant, id, current, request, author)) throw McpToolException("Cliente no encontrado.")
        val failed = ClientesServerModule.propagateLogged(call.access, call.tenant, call.permissions.companyCode, id, author.actor)
        return withWarning(Json.encodeToJsonElement(find(call, id, "")!!), failed)
    }

    // Adds a warning to the result when the change did not reach every linked company (the next sync fixes it).
    private fun withWarning(result: JsonElement, failed: List<String>): JsonElement {
        if (failed.isEmpty() || result !is JsonObject) return result
        return JsonObject(result + ("warning" to JsonPrimitive("El cambio no llego todavia a: ${failed.joinToString()}. Se corrige solo en el siguiente minuto.")))
    }

    private fun archive(call: McpToolCall): JsonElement {
        val id = call.requiredUuid("id")
        requireOrigin(call, id, "archiva")
        val author = author(call)
        if (!ClientesServerModule.archiveLogged(call.tenant, id, author)) throw McpToolException("Cliente no encontrado o ya archivado.")
        val failed = ClientesServerModule.propagateLogged(call.access, call.tenant, call.permissions.companyCode, id, author.actor)
        return withWarning(
            buildJsonObject {
                put("id", id.toString())
                put("result", "Cliente archivado.")
            },
            failed,
        )
    }

    private fun author(call: McpToolCall) = ClientesActivity.author(call.tenant, call.permissions, call.access, call.agentName)

    private fun history(call: McpToolCall): JsonElement {
        val id = call.requiredUuid("id")
        if (!ClientesSharing.visible(call.tenant, id)) throw McpToolException("Cliente no encontrado.")
        return Json.encodeToJsonElement(CustomerHistoryResponse(call.access.customerHistory(call.tenant, call.permissions, id, call.int("limit", 50, 1..200))))
    }

    private fun createField(call: McpToolCall): JsonElement {
        val request = CreateCustomerFieldRequest(
            fieldKey = call.requiredString("fieldKey", 63),
            label = call.requiredString("label", 200),
            fieldType = call.requiredString("fieldType", 40),
            required = call.boolean("required"),
            displayOrder = call.int("displayOrder", 0, 0..10_000),
            sectionId = call.arguments["sectionId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
        )
        if (!ClientesServerModule.validField(request)) {
            throw McpToolException("Campo no valido: la clave debe cumplir [a-z][a-z0-9_]* y el tipo ser uno de ${ClientesModule.fieldTypes.sorted().joinToString()}.")
        }
        if (ClientesServerModule.loadFields(call.tenant).any { it.fieldKey == request.fieldKey.trim() }) {
            throw McpToolException("Ya existe un campo con la clave '${request.fieldKey.trim()}'.")
        }
        val field = try {
            ClientesServerModule.createFieldLogged(call.tenant, request, author(call))
        } catch (failure: ClientesFieldException) {
            throw McpToolException(failure.message.orEmpty())
        }
        return Json.encodeToJsonElement(field)
    }

    private fun fieldPreview(call: McpToolCall): List<McpPreviewRow> {
        val id = call.requiredUuid("id")
        val (label, key) = call.tenant.prepareStatement("SELECT label, field_key FROM customer_field_definitions WHERE id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) to rows.getString(2) else null }
        } ?: throw McpToolException("Campo no encontrado.")
        return listOf(McpPreviewRow("Campo que se borra", label), McpPreviewRow("Clave", key))
    }

    private fun deleteField(call: McpToolCall): JsonElement {
        val field = ClientesServerModule.deleteFieldLogged(call.tenant, call.requiredUuid("id"), author(call)) ?: throw McpToolException("Campo no encontrado.")
        return buildJsonObject {
            put("id", field.id)
            put("result", "Campo borrado.")
        }
    }

    private fun restore(call: McpToolCall): JsonElement {
        val id = call.requiredUuid("id")
        requireOrigin(call, id, "restaura")
        val author = author(call)
        when (ClientesServerModule.restoreLogged(call.tenant, id, author)) {
            ClientesServerModule.RestoreResult.NotFound -> throw McpToolException("Cliente no encontrado o no esta archivado.")
            ClientesServerModule.RestoreResult.EmailTaken -> throw McpToolException("Otro cliente activo ya usa el correo de este cliente.")
            ClientesServerModule.RestoreResult.Restored -> Unit
        }
        val failed = ClientesServerModule.propagateLogged(call.access, call.tenant, call.permissions.companyCode, id, author.actor)
        return withWarning(Json.encodeToJsonElement(find(call, id, "")!!), failed)
    }

    // Archiving and restoring belong to the company where the customer was created: a hidden copy does not exist for this company.
    private fun requireOrigin(call: McpToolCall, id: UUID, verb: String) {
        if (!ClientesSharing.visible(call.tenant, id)) throw McpToolException("Cliente no encontrado.")
        if (!ClientesSharing.isOrigin(call.tenant, id)) throw McpToolException("Este cliente se $verb desde la empresa donde se creo.")
    }

    // Linking changes what every company of the group sees: only the business owner, whatever permission the agent holds.
    fun requireBusinessOwner(permissions: com.ideasdeveloper.bms.server.modules.ModulePermissions) {
        if (!permissions.businessOwner) throw McpToolException("Solo el business owner puede administrar las empresas vinculadas.")
    }

    // Wraps a linking tool so the business owner check runs before anything else, for every tool of the group.
    private fun ownerOnly(handler: (McpToolCall) -> JsonElement): (McpToolCall) -> JsonElement = { call ->
        requireBusinessOwner(call.permissions)
        handler(call)
    }

    private fun company(company: com.ideasdeveloper.bms.server.modules.GroupCompany): JsonObject = buildJsonObject {
        put("code", company.code)
        put("name", company.name)
    }

    private fun companyLinks(call: McpToolCall): JsonElement {
        val status = ClientesLinking.status(call.access, call.permissions.companyCode)
        return buildJsonObject {
            put("linked", JsonArray(status.linked.map(::company)))
            put("candidates", JsonArray(status.candidates.map(::company)))
            put("reviewCount", status.reviewCount)
            put(
                "jobs",
                buildJsonArray {
                    status.jobs.forEach { job ->
                        add(
                            buildJsonObject {
                                put("from", job.from.name)
                                put("to", job.to.name)
                                put("status", job.status)
                                put("copied", job.copied)
                                put("merged", job.merged)
                                put("review", job.review)
                                put("total", job.total)
                                put("error", job.error)
                            }
                        )
                    }
                },
            )
        }
    }

    private fun link(call: McpToolCall): JsonElement {
        return linkResult(call) { target -> ClientesLinking.link(call.access, call.tenant, call.permissions.companyCode, target, author(call)) }
    }

    private fun unlink(call: McpToolCall): JsonElement {
        return linkResult(call) { target -> ClientesLinking.unlink(call.access, call.tenant, call.permissions.companyCode, target, author(call)) }
    }

    // Runs a link operation on the company the agent named, turning the module's messages into tool errors.
    private fun linkResult(call: McpToolCall, action: (String) -> String): JsonElement {
        val message = try {
            action(call.requiredString("companyCode", 63))
        } catch (failure: ClientesSharingException) {
            throw McpToolException(failure.message.orEmpty())
        } catch (failure: com.ideasdeveloper.bms.server.modules.CompanyLinkException) {
            throw McpToolException(failure.message.orEmpty())
        }
        return buildJsonObject { put("result", message) }
    }

    private fun mergeReviews(call: McpToolCall): JsonElement {
        val items = ClientesLinking.reviews(call.access, call.permissions.companyCode, call.int("limit", 50, 1..200))
        return buildJsonObject {
            put(
                "merges",
                buildJsonArray {
                    items.forEach { item ->
                        add(
                            buildJsonObject {
                                put("id", item.id.toString())
                                put("companyCode", item.company.code)
                                put("company", item.company.name)
                                put("status", item.status)
                                put("reason", item.reason)
                                put("reasonCode", item.reasonCode)
                                put("email", item.email)
                                put("keptId", item.keptId.toString())
                                put("keptName", item.keptName)
                                put("keptCompany", item.keptCompany)
                                put("mergedId", item.mergedId.toString())
                                put("mergedName", item.mergedName)
                                put("at", item.at.toString())
                            }
                        )
                    }
                },
            )
        }
    }

    private fun separate(call: McpToolCall): JsonElement {
        val message = try {
            ClientesLinking.separate(call.access, call.permissions.companyCode, call.requiredString("companyCode", 63), call.requiredUuid("mergeId"), author(call), call.tenant)
        } catch (failure: ClientesSharingException) {
            throw McpToolException(failure.message.orEmpty())
        }
        return buildJsonObject { put("result", message) }
    }

    private fun mergeManually(call: McpToolCall): JsonElement {
        val message = try {
            ClientesLinking.mergeManually(call.access, call.permissions.companyCode, call.requiredString("companyCode", 63), call.requiredUuid("mergeId"), author(call), call.tenant)
        } catch (failure: ClientesSharingException) {
            throw McpToolException(failure.message.orEmpty())
        }
        return buildJsonObject { put("result", message) }
    }

    private fun find(call: McpToolCall, id: UUID?, code: String): CustomerResponse? =
        call.tenant.prepareStatement(
            "SELECT $Columns FROM customers WHERE status <> 'archived' AND ${CustomerSql.Visible} AND ${if (id != null) "id = ?" else "customer_code = ?"}"
        ).use { query ->
            if (id != null) query.setObject(1, id) else query.setString(1, code)
            query.executeQuery().use { rows -> if (rows.next()) ClientesServerModule.rowCustomer(rows) else null }
        }
}
