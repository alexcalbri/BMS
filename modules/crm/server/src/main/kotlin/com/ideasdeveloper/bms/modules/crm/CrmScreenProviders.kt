package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.modules.crm.providers.CrmProviderGuard
import com.ideasdeveloper.bms.modules.crm.providers.CrmLegacyIds
import com.ideasdeveloper.bms.server.i18n.localizedFor
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiText
import com.ideasdeveloper.bms.ui.UiTone
import java.sql.Connection
import com.ideasdeveloper.bms.modules.crm.mcp.CrmAutomationMcpTools
import com.ideasdeveloper.bms.modules.crm.mcp.CrmMcpTools
import com.ideasdeveloper.bms.modules.crm.mcp.CrmSettingsMcpTools
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionSection
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensions
import com.ideasdeveloper.bms.modules.crm.api.CrmImportSource
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmScreenProvider
import com.ideasdeveloper.bms.modules.crm.importing.CrmImportSources

/** Acceso del CRM a los proveedores de pantallas de las extensiones instaladas.
 *
 * Interno del CRM: ninguna extension lo usa en su codigo (solo reciben los ganchos de crm.api). Sigue siendo publico porque las pruebas se
 * compilan en otro modulo de Kotlin y un `internal` las dejaria sin acceso.
 */
object CrmScreenProviders {
    private val log = org.slf4j.LoggerFactory.getLogger("CrmScreenProviders")

    /** Los proveedores de pantallas de las extensiones enlazadas. */
    val all: List<CrmScreenProvider> get() = CrmModuleExtensions.screenProviders()

    /** Lo validado de una lista de proveedores; se construye una vez por cada `link(...)` y no cambia despues. */
    private class Snapshot(val source: List<CrmScreenProvider>) {
        val byId: Map<String, Pair<CrmScreenProvider, CrmExtensionSection>>
        val sectionsOf: Map<CrmScreenProvider, List<CrmExtensionSection>>

        // Ids antiguos que abren una seccion: solo los de CrmLegacyIds que el proveedor dueno de la seccion declara.
        val aliases: Map<String, String>

        // El dueno de un nombre "<id>_...": la extension enlazada de id MAS LARGO que es su prefijo ("inmobiliaria_monday_x" es de
        // inmobiliaria_monday, no de inmobiliaria). Asi un id que es prefijo de otro no toma ni secciones ni herramientas ajenas.
        private val extensionIds = source.map { it.extensionId }.toSet()
        fun ownerOf(name: String): String? = extensionIds.filter { name.startsWith("${it}_") }.maxByOrNull { it.length }

        init {
            val ids = LinkedHashMap<String, Pair<CrmScreenProvider, CrmExtensionSection>>()
            // Un proveedor cuyo codigo no enlaza con este CRM (LinkageError) o que falla al dar sus secciones no aporta ninguna; los demas siguen.
            val declared = source.associateWith { provider -> CrmProviderGuard.call(provider.extensionId, "sections", emptyList()) { provider.sections } }
            for (provider in source) {
                for (section in declared.getValue(provider)) {
                    if (CrmScreens.isOwnScreen(section.id) || ownerOf(section.id) != provider.extensionId) continue
                    ids.putIfAbsent(section.id, provider to section)
                }
            }
            byId = ids
            sectionsOf = source.associateWith { provider -> declared.getValue(provider).filter { ids[it.id]?.first === provider } }
            val legacy = LinkedHashMap<String, String>()
            for (provider in source) {
                val wanted = CrmProviderGuard.call(provider.extensionId, "screenAliases", emptyMap()) { provider.screenAliases }
                for ((old, target) in wanted) {
                    if (CrmLegacyIds.screenAliases[old] == target && ids[target]?.first === provider && !CrmScreens.isOwnScreen(old)) legacy.putIfAbsent(old, target)
                }
            }
            aliases = legacy
        }

        // Las herramientas MCP se leen al primer uso: las propias del CRM ya estan listas y asi no hay recursion al construirlo.
        val mcpTools: List<McpTool> by lazy {
            val own = (
                CrmMcpTools.tools + CrmSettingsMcpTools.tools + CrmAutomationMcpTools.tools +
                    CrmIntegrationMcpTools.tools + CrmImportMcpTools.tools + CrmImportSources.mcpTools
                ).map { it.name }.toSet()
            source.flatMap { provider ->
                // Un proveedor que tambien es fuente de importacion devuelve las mismas herramientas por los dos caminos:
                // las de la fuente ya estan registradas (con su guarda de extension activa) y aqui se omiten sin aviso.
                // Un proveedor que falla (p. ej. NoSuchMethodError por haberse compilado contra otra version del CRM) se omite solo a el.
                CrmProviderGuard.call(provider.extensionId, "mcpTools", emptyList()) {
                    provider.mcpTools.filter { tool -> tool.name !in sourceToolNames(provider) }.filter { tool ->
                        val valid = (tool.name in CrmLegacyIds.toolNames[provider.extensionId].orEmpty() || ownerOf(tool.name) == provider.extensionId) && tool.name !in own
                        if (!valid) log.warn("Herramienta MCP ignorada de la extension {}: nombre sin prefijo o repetido.", provider.extensionId)
                        valid
                    }
                }
            }.distinctBy { it.name }
        }
    }

    /** Nombres de las herramientas que el MISMO objeto ya aporta como fuente de importacion (no las de la zona de Integraciones: esas las da este camino). */
    fun sourceToolNames(provider: CrmScreenProvider): Set<String> =
        (provider as? CrmImportSource)?.mcpTools?.map { it.name }?.filter { it !in CrmLegacyIds.integrationToolOrder }?.toSet().orEmpty()

    @Volatile
    private var snapshot = Snapshot(emptyList())

    // Se recalcula cuando cambia la lista enlazada (la referencia cambia con cada link).
    private fun current(): Snapshot {
        val source = CrmModuleExtensions.screenProviders()
        val cached = snapshot
        if (cached.source === source) return cached
        return Snapshot(source).also { snapshot = it }
    }

    /** La seccion a la que lleva el id antiguo [id] ("rooms" -> "cloudbeds_rooms"), o null si ningun proveedor lo atiende. */
    fun aliasTarget(id: String): String? = current().aliases[id]

    /** La seccion [id] y su proveedor; se ignoran los ids que chocan con pantallas del CRM o no llevan el prefijo de la extension. */
    fun section(id: String): Pair<CrmScreenProvider, CrmExtensionSection>? = current().byId[id]

    fun enabled(tenant: Connection, provider: CrmScreenProvider): Boolean = CrmExtensions.isEnabled(tenant, provider.extensionId)

    /** Los proveedores activos en la empresa; evalua cada uno una sola vez (para el menu y la ficha del lead). */
    fun active(tenant: Connection): List<CrmScreenProvider> = all.filter { enabled(tenant, it) }

    /**
     * Herramientas MCP de los proveedores: solo las que empiezan por "<extensionId>_" y no chocan con los nombres
     * de las herramientas del propio CRM (se leen sin las de proveedores, para no caer en recursion).
     */
    val mcpTools: List<McpTool> get() = current().mcpTools

    /** Las herramientas de [mcpTools] con un nombre de siempre de la zona de Integraciones: el CRM las coloca donde estaban (CrmLegacyIds.integrationToolOrder). */
    val integrationMcpTools: List<McpTool> get() = mcpTools.filter { it.name in CrmLegacyIds.integrationToolOrder }

    /** El resto de las herramientas de los proveedores, al final de las del CRM. */
    val otherMcpTools: List<McpTool> get() = mcpTools.filter { it.name !in CrmLegacyIds.integrationToolOrder }

    /** Secciones validas de los proveedores (con el prefijo y sin chocar con pantallas del CRM). */
    fun sections(provider: CrmScreenProvider): List<CrmExtensionSection> = current().sectionsOf[provider].orEmpty()

    /** Paneles de la ficha del lead de los proveedores activos; un fallo deja un aviso corto y no se propaga. */
    fun leadPanels(context: CrmScreens.Context, lead: CrmLead): List<UiNode> = active(context.tenant).flatMap { provider ->
        CrmProviderGuard.callOr(
            provider.extensionId, "leadPanel",
            { listOf<UiNode>(UiText(tr("No se pudo mostrar el bloque de {0}.", CrmExtensions.displayName(provider.extensionId)), tone = UiTone.Warning)) },
        ) { localizedFor(provider, provider.leadPanel(context, lead)) }
    }
}
