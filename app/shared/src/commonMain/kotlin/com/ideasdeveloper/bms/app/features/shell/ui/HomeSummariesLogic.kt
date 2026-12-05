package com.ideasdeveloper.bms.app.features.shell.ui

import com.ideasdeveloper.bms.app.features.shell.data.SidebarQuery
import com.ideasdeveloper.bms.ui.UiAction
import com.ideasdeveloper.bms.ui.UiHomeSummaries
import com.ideasdeveloper.bms.ui.UiSummaryCompany
import com.ideasdeveloper.bms.ui.UiSummaryDefinition
import com.ideasdeveloper.bms.ui.UiSummaryItem

// Logica pura de los resumenes de la vista principal (sin Compose): que pasa al pulsar una tarjeta, agrupar el catalogo y editar la eleccion.

// Tope de resumenes que la app deja elegir (el servidor puede rechazar antes con 422 si los ids no caben).
internal const val MaxSummaries = 20

// Lo que hace la pulsacion de una tarjeta.
internal sealed interface SummaryClick {
    // Sin destino (nada que abrir).
    data object None : SummaryClick

    // Una empresa: abre el modulo con la accion, cambiando antes de empresa si hace falta.
    data class Open(val moduleId: String, val action: UiAction?, val switchToCompany: String?) : SummaryClick

    // «Todas»: muestra el desglose por empresa.
    data class Breakdown(val item: UiSummaryItem) : SummaryClick
}

internal fun summaryClick(item: UiSummaryItem): SummaryClick {
    val companies = item.companies
    if (companies != null) return if (companies.isEmpty()) SummaryClick.None else SummaryClick.Breakdown(item)
    if (item.action == null) return SummaryClick.None
    return SummaryClick.Open(item.moduleId, item.action, item.switchToCompany)
}

// Lo que se pide segun el selector de la barra lateral (nulo = la empresa de la sesion).
internal fun summariesQuery(chosen: SidebarQuery?): SidebarQuery = chosen ?: SidebarQuery.Default

// Con «Todas» el valor es una suma y puede ser parcial.
internal fun showsPartialNotice(summaries: UiHomeSummaries): Boolean =
    summaries.partial == true && summaries.items.any { it.companies != null }

// Una fila por empresa del desglose, por nombre.
internal fun breakdownRows(item: UiSummaryItem): List<UiSummaryCompany> =
    item.companies.orEmpty().sortedBy { it.companyName.lowercase() }

// Los elementos que se dibujan: solo los que tienen un id elegido y valor, en el orden elegido por la persona.
internal fun orderedItems(summaries: UiHomeSummaries): List<UiSummaryItem> {
    val byId = summaries.items.associateBy { it.id }
    val ordered = summaries.chosen.mapNotNull { byId[it] }
    // Si el servidor mando items sin `chosen` (no deberia) se respeta el orden de items.
    return if (ordered.isEmpty()) summaries.items else ordered
}

// El catalogo agrupado por modulo, en el orden en que llega (el servidor ya lo da ordenado por modulo).
internal class SummaryModuleGroup(val moduleId: String, val moduleName: String, val definitions: List<UiSummaryDefinition>)

internal fun catalogByModule(catalog: List<UiSummaryDefinition>): List<SummaryModuleGroup> {
    val order = LinkedHashMap<String, MutableList<UiSummaryDefinition>>()
    catalog.forEach { order.getOrPut(it.moduleId) { mutableListOf() }.add(it) }
    return order.map { (moduleId, definitions) -> SummaryModuleGroup(moduleId, definitions.first().moduleName, definitions) }
}

// Ids con los que arranca el editor: los elegidos que siguen en el catalogo.
internal fun editableIds(summaries: UiHomeSummaries): List<String> {
    val known = summaries.catalog.mapTo(HashSet()) { it.id }
    return summaries.chosen.filter { it in known }.distinct()
}

// Los predeterminados del catalogo, en su orden.
internal fun defaultSummaryIds(catalog: List<UiSummaryDefinition>): List<String> = catalog.filter { it.default }.map { it.id }

// Marca o desmarca [id]: se anade al final; nulo si ya no caben [max].
internal fun toggledSummary(ids: List<String>, id: String, max: Int = MaxSummaries): List<String>? =
    if (id in ids) ids - id else if (ids.size >= max) null else ids + id

// Etiqueta de un id para la lista ordenable.
internal fun summaryLabel(catalog: List<UiSummaryDefinition>, id: String): String =
    catalog.firstOrNull { it.id == id }?.let { "${it.label} · ${it.moduleName}" } ?: id

// Texto del valor: sin separadores (cada idioma los pone distinto); un numero entero.
internal fun summaryValueText(value: Long): String = value.toString()

// Estado de la pantalla: vacio cuando no hay nada que dibujar.
internal fun summariesEmpty(summaries: UiHomeSummaries): Boolean = orderedItems(summaries).isEmpty()
