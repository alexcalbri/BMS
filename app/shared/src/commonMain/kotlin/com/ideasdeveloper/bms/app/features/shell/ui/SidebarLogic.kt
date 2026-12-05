package com.ideasdeveloper.bms.app.features.shell.ui

import com.ideasdeveloper.bms.ui.UiSidebarNode
import com.ideasdeveloper.bms.ui.UiSidebarNodeType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

// Logica pura de la barra lateral (sin Compose): arbol, plegado y empresa a la que hay que cambiar.

private val KnownTypes = setOf(UiSidebarNodeType.OwnerGroup, UiSidebarNodeType.Company, UiSidebarNodeType.Module, UiSidebarNodeType.Function)
private val FoldingTypes = setOf(UiSidebarNodeType.OwnerGroup, UiSidebarNodeType.Company, UiSidebarNodeType.Module)

// Un tipo de nodo desconocido se ignora con todos sus hijos (puede venir de un servidor mas nuevo).
internal fun sanitizeSidebar(nodes: List<UiSidebarNode>): List<UiSidebarNode> =
    nodes.filter { it.type in KnownTypes }.map { it.copy(children = sanitizeSidebar(it.children)) }

// Todos los nodos del arbol, padres antes que hijos.
internal fun flattenSidebar(nodes: List<UiSidebarNode>): List<UiSidebarNode> =
    nodes.flatMap { listOf(it) + flattenSidebar(it.children) }

internal fun findSidebarNode(nodes: List<UiSidebarNode>, id: String): UiSidebarNode? = flattenSidebar(nodes).firstOrNull { it.id == id }

// Grupo, empresa y modulo siempre se pliegan; una funcion solo si tiene submenu.
internal fun isFoldable(node: UiSidebarNode): Boolean = node.type in FoldingTypes || node.children.isNotEmpty()

// Una empresa cuyos modulos aun no se han pedido (loaded = false) se pide al desplegarla.
internal fun needsLoading(node: UiSidebarNode): Boolean = node.type == UiSidebarNodeType.Company && node.loaded == false

// Estado inicial de la PRIMERA vez: todo plegado, salvo con una sola empresa y un solo modulo, que va desplegado.
internal fun defaultExpandedIds(nodes: List<UiSidebarNode>): Set<String> {
    val all = flattenSidebar(nodes)
    val groups = all.count { it.type == UiSidebarNodeType.OwnerGroup }
    val companies = all.count { it.type == UiSidebarNodeType.Company }
    val modules = all.count { it.type == UiSidebarNodeType.Module }
    if (modules != 1 || companies > 1 || groups > 1) return emptySet()
    return all.filter { it.type in FoldingTypes }.mapTo(HashSet()) { it.id }
}

// Pone los modulos recien pedidos bajo la empresa [companyNodeId] y la marca como cargada.
internal fun withCompanyModules(nodes: List<UiSidebarNode>, companyNodeId: String, modules: List<UiSidebarNode>): List<UiSidebarNode> =
    nodes.map { node ->
        if (node.id == companyNodeId) node.copy(children = modules, loaded = true)
        else node.copy(children = withCompanyModules(node.children, companyNodeId, modules))
    }

// Quita un nodo; un grupo de empresas que se queda sin hijos tambien se quita.
internal fun withoutSidebarNode(nodes: List<UiSidebarNode>, id: String): List<UiSidebarNode> =
    nodes.filter { it.id != id }
        .map { it.copy(children = withoutSidebarNode(it.children, id)) }
        .filter { !(it.type == UiSidebarNodeType.OwnerGroup && it.children.isEmpty()) }

// Nombre de la empresa de un nodo: el de su nodo "company" si esta en el arbol.
internal fun companyLabel(nodes: List<UiSidebarNode>, code: String): String? =
    flattenSidebar(nodes).firstOrNull { it.type == UiSidebarNodeType.Company && it.companyCode == code }?.label

// Adonde cambiar antes de abrir una funcion.
internal sealed interface SwitchStep {
    // La sesion ya esta en la empresa de la funcion.
    data object None : SwitchStep

    // Volver al servidor (su espacio de trabajo).
    data object Server : SwitchStep

    data class Company(val code: String) : SwitchStep
}

/**
 * Cambio de empresa que exige una funcion. Manda `switchToCompany`; si falta, la empresa del nodo cuando no es la de la
 * sesion (el arbol puede ser de antes de un cambio de empresa). El espacio del servidor no es una empresa a la que se
 * entre: con una sesion de servidor ya esta en el, y desde una empresa se vuelve con el cambio al servidor.
 */
internal fun switchStepFor(node: UiSidebarNode, sessionCompany: String?, workspaceCompany: String?): SwitchStep =
    switchStepFor(node.switchToCompany, node.companyCode, sessionCompany, workspaceCompany)

// Lo mismo para cualquier destino con `switchToCompany` y, si falta, la empresa a la que pertenece (las tarjetas de resumen tambien).
internal fun switchStepFor(switchToCompany: String?, companyCode: String?, sessionCompany: String?, workspaceCompany: String?): SwitchStep {
    val target = switchToCompany ?: companyCode?.takeIf { sessionCompany != null && it != sessionCompany }
    return when {
        target == null || target == sessionCompany -> SwitchStep.None
        target == workspaceCompany && sessionCompany == null -> SwitchStep.None
        target == workspaceCompany -> SwitchStep.Server
        else -> SwitchStep.Company(target)
    }
}

// Lo plegado se guarda como la lista de ids desplegados.
internal fun encodeFold(ids: Set<String>): String = JsonArray(ids.sorted().map { JsonPrimitive(it) }).toString()

// Null si no hay nada guardado (primera vez) o no se entiende.
internal fun decodeFold(text: String?): Set<String>? {
    if (text.isNullOrBlank()) return null
    return runCatching { Json.parseToJsonElement(text).jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }.toSet() }.getOrNull()
}
