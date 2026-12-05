package com.ideasdeveloper.bms.app.features.modules.ui

import com.ideasdeveloper.bms.ui.UiBoard
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiField
import com.ideasdeveloper.bms.ui.UiFieldValues
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiGroupedTable
import com.ideasdeveloper.bms.ui.UiList
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiTable

// Logica pura (sin Compose) de los filtros plegables de las listas: que bloques se pliegan, su resumen y como se recuerda el estado.
// Solo usa lo que el servidor ya manda (una tarjeta sin titulo con un formulario, delante de una tabla/tablero/lista): no hay cambio de contrato.

private fun isListNode(node: UiNode): Boolean = node is UiGroupedTable || node is UiTable || node is UiBoard || node is UiList

/** Tarjeta sin titulo cuyo unico contenido es un formulario con campos: el bloque de filtros de una lista. */
internal fun isFilterCard(node: UiNode): Boolean {
    if (node !is UiCard || node.title != null || node.collapsible) return false
    val form = node.children.singleOrNull() as? UiForm ?: return false
    return form.fields.isNotEmpty()
}

/** Bloques de filtros de [nodes] (tarjeta -> la lista que filtran): solo los que tienen una lista mas abajo entre sus hermanos. */
internal fun filterBlocks(nodes: List<UiNode>): Map<UiNode, UiNode> {
    val blocks = LinkedHashMap<UiNode, UiNode>()
    nodes.forEachIndexed { index, node ->
        if (!isFilterCard(node)) return@forEachIndexed
        val list = nodes.drop(index + 1).firstOrNull { isListNode(it) } ?: return@forEachIndexed
        blocks[node] = list
    }
    return blocks
}

// El formulario del bloque (isFilterCard ya lo garantizo).
internal fun filterForm(card: UiNode): UiForm? = (card as? UiCard)?.children?.singleOrNull() as? UiForm

/** Un filtro con valor: [label] del campo y [value] a mostrar (nulo en una casilla marcada, que solo se nombra). */
internal data class ActiveFilter(val label: String, val value: String?)

// Un desplegable cuya primera opcion es «Todos»/«Todas»... es el valor neutro: no filtra.
private fun isNeutral(field: UiField, value: String): Boolean = when {
    value.isBlank() -> true
    field.type == "boolean" -> value != "true"
    field.type == "dropdown" || field.type == "select" -> !field.multiple && field.options.firstOrNull() == value
    else -> false
}

/** Filtros con un valor distinto del neutro, en el orden del formulario. */
internal fun activeFilters(form: UiForm, valueOf: (key: String) -> String): List<ActiveFilter> =
    form.fields.mapNotNull { field ->
        val value = valueOf(field.key)
        if (field.type == "files" || field.type == "password" || isNeutral(field, value)) return@mapNotNull null
        when {
            field.type == "boolean" -> ActiveFilter(field.label, null)
            field.multiple -> UiFieldValues.options(value).takeIf { it.isNotEmpty() }
                ?.let { ActiveFilter(field.label, it.joinToString(", ") { option -> optionLabel(field, option) }) }
            field.options.isNotEmpty() -> ActiveFilter(field.label, optionLabel(field, value))
            else -> ActiveFilter(field.label, value.trim())
        }
    }

/** Clave con la que se recuerda el estado: por usuario y por tabla (su prefsId si lo tiene; si no, el id del formulario). */
internal fun filterFoldKey(userId: String, list: UiNode, form: UiForm): String {
    val table = (list as? UiGroupedTable)?.prefsId?.takeIf { it.isNotBlank() }
    return "filters.fold.$userId.${table ?: form.id}"
}

// Lo guardado: "1" abierto, "0" plegado; sin nada (o algo raro) manda el ancho de la pantalla.
internal fun decodeFilterOpen(stored: String?, wide: Boolean): Boolean = when (stored) {
    "1" -> true
    "0" -> false
    else -> wide
}

internal fun encodeFilterOpen(open: Boolean): String = if (open) "1" else "0"
