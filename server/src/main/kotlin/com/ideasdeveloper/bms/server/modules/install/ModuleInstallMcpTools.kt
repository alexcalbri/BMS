package com.ideasdeveloper.bms.server.modules.install

import com.ideasdeveloper.bms.server.admins.ServerToolGate
import com.ideasdeveloper.bms.server.admins.AuditActor
import com.ideasdeveloper.bms.server.company.api.ServerModuleResponse
import com.ideasdeveloper.bms.server.company.application.CompanyProvisioningException
import com.ideasdeveloper.bms.server.company.application.CompanyProvisioningService
import com.ideasdeveloper.bms.server.modules.McpPreviewRow
import com.ideasdeveloper.bms.server.modules.McpSchema
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.McpToolCall
import com.ideasdeveloper.bms.server.modules.McpToolException
import kotlinx.serialization.json.Json

/**
 * Installing and updating a module of the catalog as server tools (Core 0.28.1), with the route's policy
 * (server.modules.install): the same [CompanyProvisioningService.installServerModule] with its version and signature checks.
 * Never authorize-unsigned: a package without a valid signature installs only if the owner authorized it in the app.
 * The card fixes the version it shows (Core 0.28.2): the run refuses when the catalog now offers another one.
 */
class ModuleInstallMcpTools internal constructor(private val gate: ServerToolGate, private val catalog: Catalog) {
    constructor(gate: ServerToolGate, provisioning: () -> CompanyProvisioningService) : this(
        gate,
        object : Catalog {
            override fun cached(moduleId: String) = provisioning().cachedServerModule(moduleId)
            override fun fresh(moduleId: String) = provisioning().listServerModules().firstOrNull { it.moduleId == moduleId }
            override fun install(moduleId: String, actor: AuditActor, appVersion: String?) = provisioning().installServerModule(moduleId, actor, appVersion)
        },
    )

    /** The catalog as the tools see it: the last read (no request), a new read, and the install itself. */
    internal interface Catalog {
        fun cached(moduleId: String): ServerModuleResponse?
        fun fresh(moduleId: String): ServerModuleResponse?
        fun install(moduleId: String, actor: AuditActor, appVersion: String?): ServerModuleResponse
    }

    companion object {
        private const val Permission = "server_owner"
        private val json = Json { encodeDefaults = true }

        // The version of the app that made the request (X-App-Version), for the module's minimum app version like the route
        // (Core 0.28.2): set by the in-app assistant around the call ([withAppVersion]); the agents do not get these tools.
        private val appVersion = ThreadLocal<String?>()

        fun <T> withAppVersion(version: String?, block: () -> T): T {
            val before = appVersion.get()
            appVersion.set(version?.trim()?.take(32)?.takeIf { it.isNotEmpty() })
            try {
                return block()
            } finally {
                appVersion.set(before)
            }
        }

        const val Instructions =
            "Modulos del catalogo: servidor_install_module instala uno nuevo y servidor_update_module lo pasa a la ultima version del catalogo " +
                "(servidor_list_modules dice cuales). Se compila, se instala y el servidor se reinicia; un paquete sin firma solo lo autoriza el dueno desde la app."
    }

    private fun row(label: String, value: String) = McpPreviewRow(label, value)

    // [cached]: the card's preview, from the last catalog read (no request, nothing registered; Core 0.28.2). The run reads it again.
    private fun module(call: McpToolCall, cached: Boolean = false): ServerModuleResponse {
        val id = call.requiredString("module_id", 63)
        val found = if (cached) catalog.cached(id) else catalog.fresh(id)
        return found ?: throw McpToolException(
            if (cached) "Modulo no encontrado en la ultima lectura del catalogo: $id (servidor_list_modules lo vuelve a leer)." else "Modulo no encontrado en el catalogo: $id.",
        )
    }

    // The version a card names: the catalog's latest, or the loaded one when the catalog does not say.
    private fun shown(module: ServerModuleResponse) = module.latestVersion ?: module.version

    private fun check(module: ServerModuleResponse, update: Boolean) {
        if (update && !module.installed) throw McpToolException("${module.displayName} no esta instalado: usa servidor_install_module.")
        if (update && !module.updateAvailable) throw McpToolException("${module.displayName} ya tiene la ultima version del catalogo.")
        if (!update && module.installed) throw McpToolException("${module.displayName} ya esta instalado: usa servidor_update_module si hay version nueva.")
        module.installBlockedReason?.let { throw McpToolException(it) }
    }

    private fun tool(name: String, title: String, description: String, update: Boolean) = McpTool(
        name = name, title = title, description = description, permission = Permission, destructive = true,
        inputSchema = McpSchema.obj(mapOf("module_id" to McpSchema.string("Id del modulo (servidor_list_modules).")), required = listOf("module_id")),
        preview = { call ->
            gate.actor(call, name)
            val module = module(call, cached = true)
            check(module, update)
            listOfNotNull(
                row("Modulo", "${module.displayName} (${module.moduleId})"),
                row("Version", if (update) "${module.version} -> ${module.latestVersion ?: "?"}" else shown(module)),
                module.warning?.let { row("Aviso", it) },
                row("Qué pasa", "Se descarga y compila el paquete del catalogo, se comprueba su firma y el servidor se reinicia para cargarlo; la app se desconecta unos minutos."),
            )
        },
    ) { call ->
        val actor = gate.actor(call, name)
        // The version the card showed: the last catalog read, taken before the new read replaces it.
        val card = catalog.cached(call.requiredString("module_id", 63))?.let(::shown)
        val module = module(call)
        check(module, update)
        if (card != null && card != shown(module)) {
            throw McpToolException("El catalogo cambio desde la tarjeta: ${module.displayName} ahora ofrece la version ${shown(module)} (la tarjeta decia $card). Revisa la tarjeta de nuevo.")
        }
        val answer = try {
            catalog.install(module.moduleId, actor.audit, appVersion.get())
        } catch (failure: CompanyProvisioningException) {
            throw McpToolException(failure.message.orEmpty())
        }
        json.encodeToJsonElement(ServerModuleResponse.serializer(), answer)
    }

    val tools: List<McpTool> = listOf(
        tool("install_module", "Instalar modulo", "Instala un modulo opcional del catalogo configurado.", update = false),
        tool("update_module", "Actualizar modulo", "Actualiza un modulo instalado a la ultima version del catalogo.", update = true),
    )
}
