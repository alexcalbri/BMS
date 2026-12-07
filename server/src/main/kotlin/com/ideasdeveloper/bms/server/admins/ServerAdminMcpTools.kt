package com.ideasdeveloper.bms.server.admins

import com.ideasdeveloper.bms.ServerAdminResponse
import com.ideasdeveloper.bms.server.auth.application.AccountException
import com.ideasdeveloper.bms.server.company.api.requireOwnerInScope
import com.ideasdeveloper.bms.server.company.application.CompanyProvisioningException
import com.ideasdeveloper.bms.server.company.application.CompanyProvisioningService
import com.ideasdeveloper.bms.server.modules.McpPreviewRow
import com.ideasdeveloper.bms.server.modules.McpSchema
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.McpToolCall
import com.ideasdeveloper.bms.server.modules.McpToolException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.SecureRandom

/**
 * The server's tools on its administrators and on passwords (Core 0.28.1), for the owner's agent and the in-app assistant:
 * the same [ServerAdminService] calls as the routes, as the person who asked ([ServerToolGate]; managing administrators is
 * for the owner only). No tool takes or returns a password or a code: a new administrator gets a random password nobody
 * sees, and a reset sends the usual code to the person's own email ("Olvidaste tu contraseña").
 */
class ServerAdminMcpTools(
    private val gate: ServerToolGate,
    private val admins: () -> ServerAdminService,
    private val provisioning: () -> CompanyProvisioningService,
    // AccountService.requestPasswordReset(username, companyCode): emails a code to the account's own address.
    private val sendReset: (username: String, companyCode: String?) -> Unit,
) {
    companion object {
        // Not a module permission: the server's tools are granted by Core (UserModuleAccess, ServerToolPolicies).
        private const val Permission = "server_owner"
        private val random = SecureRandom()

        const val Instructions =
            "Administradores del servidor (solo el dueno): servidor_list_admins, servidor_create_admin y los cambios de permisos, alcance y " +
                "estado. Las contrasenas nunca pasan por aqui: un administrador nuevo recibe una contrasena aleatoria que nadie ve y la " +
                "pone con \"Olvidaste tu contrasena\" (servidor_send_admin_password_reset le envia el codigo a su correo) o el dueno se la " +
                "pone desde la app."

        /** An administrator as the tools answer: never a password nor its hash. */
        fun adminJson(admin: ServerAdminResponse): JsonObject = buildJsonObject {
            put("id", admin.id)
            put("login", admin.login)
            put("displayName", admin.displayName)
            put("email", admin.email)
            put("active", admin.active)
            put("changeAtNextSignIn", admin.mustChangePassword)
            put("permissions", JsonArray(admin.permissions.map(::JsonPrimitive)))
            put("allCompanies", admin.allCompanies)
            put("companies", JsonArray(admin.companies.map(::JsonPrimitive)))
            admin.twoFactorEnabled?.let { put("twoFactorEnabled", it) }
        }

        private fun randomPassword(): String {
            val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
            return (1..40).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
        }
    }

    private fun <T> refusals(block: () -> T): T = try {
        block()
    } catch (failure: ServerAdminException) {
        throw McpToolException(failure.message.orEmpty())
    } catch (failure: ServerPermissionException) {
        throw McpToolException(failure.message.orEmpty())
    } catch (failure: CompanyProvisioningException) {
        throw McpToolException(failure.message.orEmpty())
    } catch (failure: AccountException) {
        throw McpToolException(failure.message.orEmpty())
    }

    private fun row(label: String, value: String) = McpPreviewRow(label, value)

    private fun admin(call: McpToolCall, by: ServerActor): ServerAdminResponse = refusals { admins().get(by, call.requiredString("id", 64)) }

    private fun adminLabel(admin: ServerAdminResponse) = "${admin.displayName.ifBlank { admin.login }} (${admin.login}, ${admin.email.ifBlank { "sin correo" }})"

    private fun permissionLabels(ids: List<String>): String = ids.joinToString(", ") { id ->
        val permission = ServerPermission.of(id) ?: throw McpToolException("Permiso desconocido: $id.")
        val info = permission.info()
        if (permission.highRisk) "${info.title} ($id, riesgo alto)" else "${info.title} ($id)"
    }.ifEmpty { "Ninguno" }

    private fun scopeLabel(allCompanies: Boolean, companies: List<String>) =
        if (allCompanies) "Todas las empresas" else companies.joinToString(", ").ifEmpty { "Ninguna empresa" }

    private val id = "id" to McpSchema.uuid("Id del administrador (servidor_list_admins).")
    private val permissions = "permissions" to ServerToolGate.stringList("Ids de los permisos del servidor (p. ej. server.companies.view).")
    private val allCompanies = "all_companies" to McpSchema.boolean("true: todas las empresas, tambien las que se creen despues.")
    private val companies = "companies" to ServerToolGate.stringList("Codigos de las empresas de su alcance (sin all_companies).")

    val tools: List<McpTool> = listOf(
        McpTool(
            name = "list_admins", title = "Listar administradores",
            description = "Administradores del servidor con sus permisos, su alcance y si estan activos. Solo el dueno.",
            permission = Permission, readOnly = true,
        ) { call ->
            val by = gate.actor(call, "list_admins")
            refusals { JsonArray(admins().list(by).map(::adminJson)) } as JsonElement
        },
        McpTool(
            name = "get_admin", title = "Ver administrador",
            description = "Un administrador del servidor: permisos, alcance, estado y si debe cambiar su contrasena. Solo el dueno.",
            permission = Permission, readOnly = true,
            inputSchema = McpSchema.obj(mapOf(id), required = listOf("id")),
        ) { call -> adminJson(admin(call, gate.actor(call, "get_admin"))) },
        McpTool(
            name = "create_admin", title = "Crear administrador",
            description = "Crea un administrador del servidor con nombre, correo, permisos y alcance. Su contrasena es aleatoria y nadie la ve: " +
                "la pone con \"Olvidaste tu contrasena\" (el codigo llega a su correo) o el dueno se la pone desde la app. No pidas contrasenas.",
            permission = Permission,
            inputSchema = McpSchema.obj(
                mapOf(
                    "login" to McpSchema.string("Usuario: minusculas, numeros o guion bajo, iniciando con letra."),
                    "display_name" to McpSchema.string("Nombre completo."),
                    "email" to McpSchema.string("Correo; recibe el codigo para poner su contrasena."),
                    permissions, allCompanies, companies,
                ),
                required = listOf("login", "display_name", "email"),
            ),
            preview = { call ->
                gate.actor(call, "create_admin")
                val ids = ServerToolGate.strings(call, "permissions").orEmpty()
                listOf(
                    row("Administrador que se crea", "${call.requiredString("display_name", 120)} (${call.requiredString("login", 63)})"),
                    row("Correo", call.requiredString("email", 254)),
                    row("Permisos", permissionLabels(ids)),
                    row("Alcance", scopeLabel(call.boolean("all_companies"), ServerToolGate.strings(call, "companies").orEmpty())),
                    row("Qué pasa", "Se crea su cuenta con una contrasena aleatoria que nadie conoce; la pone con el codigo que llega a ese correo. Quien controle ese correo controla la cuenta."),
                )
            },
        ) { call ->
            val by = gate.actor(call, "create_admin")
            adminJson(
                refusals {
                    admins().create(
                        by, call.requiredString("login", 63), call.requiredString("display_name", 120), call.requiredString("email", 254),
                        randomPassword(), ServerToolGate.strings(call, "permissions").orEmpty(), call.boolean("all_companies"),
                        ServerToolGate.strings(call, "companies").orEmpty(),
                    )
                },
            )
        },
        McpTool(
            name = "set_admin_permissions", title = "Cambiar permisos de administrador",
            description = "Reemplaza los permisos de un administrador por la lista enviada. Solo el dueno.",
            permission = Permission,
            inputSchema = McpSchema.obj(mapOf(id, permissions), required = listOf("id", "permissions")),
            preview = { call ->
                val current = admin(call, gate.actor(call, "set_admin_permissions"))
                listOf(
                    row("Administrador", adminLabel(current)),
                    row("Permisos ahora", permissionLabels(current.permissions)),
                    row("Permisos nuevos", permissionLabels(ServerToolGate.strings(call, "permissions").orEmpty())),
                )
            },
        ) { call ->
            val by = gate.actor(call, "set_admin_permissions")
            val target = call.requiredString("id", 64)
            adminJson(refusals { admins().setPermissions(by, target, ServerToolGate.strings(call, "permissions").orEmpty(), null, null) })
        },
        McpTool(
            name = "set_admin_companies", title = "Cambiar alcance de administrador",
            description = "Cambia las empresas en las que actua un administrador: todas (all_companies) o la lista enviada. Solo el dueno.",
            permission = Permission,
            inputSchema = McpSchema.obj(mapOf(id, allCompanies, companies), required = listOf("id")),
            preview = { call ->
                val current = admin(call, gate.actor(call, "set_admin_companies"))
                listOf(
                    row("Administrador", adminLabel(current)),
                    row("Alcance ahora", scopeLabel(current.allCompanies, current.companies)),
                    row("Alcance nuevo", scopeLabel(call.boolean("all_companies"), ServerToolGate.strings(call, "companies").orEmpty())),
                )
            },
        ) { call ->
            val by = gate.actor(call, "set_admin_companies")
            val current = admin(call, by)
            adminJson(
                refusals {
                    admins().update(by, current.id, current.displayName, current.email, call.boolean("all_companies"), ServerToolGate.strings(call, "companies").orEmpty())
                },
            )
        },
        McpTool(
            name = "set_admin_status", title = "Activar o desactivar administrador",
            description = "Desactiva un administrador (se cierran sus sesiones y las cuentas del espacio que creo) o lo reactiva. Solo el dueno.",
            permission = Permission,
            inputSchema = McpSchema.obj(mapOf(id, "active" to McpSchema.boolean("true para activar, false para desactivar.")), required = listOf("id", "active")),
            preview = { call ->
                val current = admin(call, gate.actor(call, "set_admin_status"))
                listOf(
                    row("Administrador", adminLabel(current)),
                    row("Estado ahora", if (current.active) "Activo" else "Desactivado"),
                    row(
                        "Qué pasa",
                        if (call.boolean("active")) "Se reactiva: puede volver a entrar con su contrasena. Las cuentas del espacio del servidor que creo no vuelven solas."
                        else "Se desactiva: se cierran sus sesiones ahora y se desactivan las cuentas del espacio del servidor que creo.",
                    ),
                )
            },
        ) { call ->
            val by = gate.actor(call, "set_admin_status")
            val target = call.requiredString("id", 64)
            adminJson(refusals { admins().setActive(by, target, call.boolean("active")) })
        },
        McpTool(
            name = "require_admin_password_change", title = "Exigir cambio de contrasena",
            description = "El administrador debe cambiar su contrasena al volver a entrar (con la actual, que no cambia); sus sesiones se cierran ahora. " +
                "No pone ni muestra ninguna contrasena. Solo el dueno.",
            // Destructive (Core 0.28.2): it ends the administrator's sessions now and locks them out until they change it.
            permission = Permission, destructive = true,
            inputSchema = McpSchema.obj(mapOf(id), required = listOf("id")),
            preview = { call ->
                val current = admin(call, gate.actor(call, "require_admin_password_change"))
                listOf(
                    row("Administrador", adminLabel(current)),
                    row("Qué pasa", "Se cierran sus sesiones y al volver a entrar debe poner una contrasena nueva. Nadie ve ninguna contrasena."),
                )
            },
        ) { call ->
            val by = gate.actor(call, "require_admin_password_change")
            val target = call.requiredString("id", 64)
            adminJson(refusals { admins().requirePasswordChange(by, target) })
        },
        McpTool(
            name = "send_admin_password_reset", title = "Enviar codigo para cambiar contrasena",
            description = "Envia al correo del administrador el codigo para poner una contrasena nueva (\"Olvidaste tu contrasena\"). " +
                "El codigo nunca pasa por aqui. Solo el dueno.",
            permission = Permission, outbound = true,
            inputSchema = McpSchema.obj(mapOf(id), required = listOf("id")),
            preview = { call ->
                val current = admin(call, gate.actor(call, "send_admin_password_reset"))
                listOf(
                    row("Administrador", adminLabel(current)),
                    row("Qué pasa", "Se envia un codigo a ${current.email.ifBlank { "su correo" }}; con el pone una contrasena nueva. Nadie mas ve el codigo."),
                )
            },
        ) { call ->
            val by = gate.actor(call, "send_admin_password_reset")
            val target = call.requiredString("id", 64)
            refusals { admins().sendPasswordReset(by, target) { login -> sendReset(login, null) } }
            buildJsonObject { put("sent", true); put("note", "Si el administrador tiene correo, le llega un codigo que vence en 15 minutos.") }
        },
        McpTool(
            name = "send_business_owner_password_reset", title = "Enviar codigo al business owner",
            description = "Envia al correo del business owner de una empresa el codigo para poner una contrasena nueva (\"Olvidaste tu contrasena\"). " +
                "El codigo nunca pasa por aqui.",
            permission = Permission, outbound = true,
            inputSchema = McpSchema.obj(mapOf("code" to McpSchema.string("Codigo de la empresa.")), required = listOf("code")),
            preview = { call ->
                val by = gate.actor(call, "send_business_owner_password_reset")
                val code = call.requiredString("code", 63)
                val owner = refusals {
                    requireOwnerInScope(by, provisioning(), code)
                    provisioning().businessOwner(code)
                }
                listOf(
                    row("Empresa", code),
                    row("Business owner", "${owner.displayName.ifBlank { owner.username }} (${owner.username})"),
                    row("Qué pasa", "Se envia un codigo a ${owner.email.ifBlank { "su correo" }}; con el pone una contrasena nueva. Nadie mas ve el codigo."),
                )
            },
        ) { call ->
            val by = gate.actor(call, "send_business_owner_password_reset")
            val code = call.requiredString("code", 63)
            refusals {
                requireOwnerInScope(by, provisioning(), code)
                if (provisioning().companyBrief(code)?.isActive != true) throw McpToolException("Empresa no encontrada o desactivada: $code.")
                val owner = provisioning().businessOwner(code)
                sendReset(owner.username, code)
                provisioning().recordAudit(by.audit, "company.owner_password_reset_sent", code, null, buildJsonObject { put("username", owner.username) }.toString())
            }
            buildJsonObject { put("sent", true); put("note", "Si el business owner tiene correo, le llega un codigo que vence en 15 minutos.") }
        },
    )
}
