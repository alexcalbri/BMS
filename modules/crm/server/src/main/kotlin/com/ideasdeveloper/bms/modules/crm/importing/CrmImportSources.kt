package com.ideasdeveloper.bms.modules.crm.importing

import com.ideasdeveloper.bms.modules.crm.providers.CrmLegacyIds
import com.ideasdeveloper.bms.modules.crm.providers.CrmProviderGuard
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.McpToolException
import com.ideasdeveloper.bms.server.storage.ModuleFiles
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiTone
import kotlinx.serialization.json.JsonObjectBuilder
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensions
import com.ideasdeveloper.bms.modules.crm.api.CrmFieldType
import com.ideasdeveloper.bms.modules.crm.api.CrmImportSource
import com.ideasdeveloper.bms.modules.crm.api.CrmImportSourceResult
import com.ideasdeveloper.bms.modules.crm.CrmImport
import com.ideasdeveloper.bms.modules.crm.CrmModuleExtensions
import com.ideasdeveloper.bms.modules.crm.CrmScreenProviders

/**
 * Registro de las fuentes externas; el unico lugar del pipeline que las enumera. Las fuentes las traen las extensiones
 * instaladas (las que implementan [CrmImportSource]): sin la extension, la fuente no existe y sus jobs esperan.
 *
 * Interno del CRM: ninguna extension lo usa en su codigo (solo reciben los ganchos de crm.api). Sigue siendo publico porque las pruebas se
 * compilan en otro modulo de Kotlin y un `internal` las dejaria sin acceso.
 */
object CrmImportSources {
    /** Fuentes de los jobs que corre el runner generico (crm_import_jobs.source); cualquier otro valor es de una fuente externa. */
    private val genericSources = setOf("file")

    val all: List<CrmImportSource> get() = CrmModuleExtensions.importSources()

    fun of(source: String): CrmImportSource? = all.firstOrNull { it.id == source }

    fun label(source: String): String? = of(source)?.label

    fun fieldType(source: String, columnType: String?): Pair<CrmFieldType, Boolean> =
        of(source)?.fieldType(columnType) ?: (CrmFieldType.Text to false)

    // Una fuente que falla al dar sus herramientas (p. ej. NoSuchMethodError) se omite sola; las de las demas siguen.
    // Una fuente que tambien es proveedor de pantallas da por el mismo camino las de la zona de Integraciones (los nombres de
    // CrmLegacyIds.integrationToolOrder): esas las coloca CrmScreenProviders donde siempre estuvieron, y aqui se omiten.
    val mcpTools: List<McpTool>
        get() = all.flatMap { source ->
            CrmProviderGuard.call(source.extensionId.orEmpty(), "importMcpTools", emptyList()) {
                source.mcpTools.filter { it.name !in CrmLegacyIds.integrationToolOrder }.map { guarded(source.extensionId, it) }
            }
        }

    /** La herramienta responde "La extension X no esta activa" si la extension de su fuente no esta activa en la empresa. */
    // Every property of the tool travels with it (outbound, preview, the field labels and the accepted legacy arguments too: the confirmation card of the assistant depends on them).
    fun guarded(extensionId: String?, tool: McpTool): McpTool = if (extensionId == null) tool else McpTool(
        name = tool.name, title = tool.title, description = tool.description, permission = tool.permission, inputSchema = tool.inputSchema,
        readOnly = tool.readOnly, destructive = tool.destructive, outbound = tool.outbound,
        preview = tool.preview?.let { preview ->
            { call ->
                CrmExtensions.inactive(call.tenant, extensionId)?.let { throw McpToolException(it) }
                preview(call)
            }
        },
    ) { call ->
        CrmExtensions.inactive(call.tenant, extensionId)?.let { throw McpToolException(it) }
        tool.handler(call)
    }.withFieldLabels(tool.fieldLabels).withAcceptedArguments(*tool.acceptedArguments.toTypedArray())

    fun readQueued(tenant: Connection) = all.forEach { it.readQueued(tenant) }

    /** La accion de la pantalla de importar que reconoce alguna fuente, o null si ninguna la reconoce. */
    fun action(tenant: Connection, op: String, values: Map<String, String>, userId: UUID?, actor: com.ideasdeveloper.bms.server.activity.ActivityActor = com.ideasdeveloper.bms.server.activity.ActivityActor.system()): CrmImportSourceResult? =
        all.firstNotNullOfOrNull { it.action(tenant, op, values, userId, actor) }

    /**
     * Ejecucion del job de importacion: primero el runner generico (jobs sin fuente externa) y despues el de cada fuente
     * con lo que quede del cupo de filas y del tiempo. [files] es el almacen del modulo, para las fuentes que bajan archivos.
     */
    fun runPending(tenant: Connection, limit: Int, today: LocalDate, files: ModuleFiles?, budget: Duration = Duration.ofSeconds(50)): Int {
        val started = Instant.now()
        var done = CrmImport.runPending(tenant, limit, today, budget, accept = { it.source in genericSources })
        for (source in all) {
            val remaining = budget.minus(Duration.between(started, Instant.now()))
            if (done >= limit || remaining.isNegative || remaining.isZero) break
            done += source.runPending(tenant, limit - done, today, files, remaining)
        }
        return done
    }
}
