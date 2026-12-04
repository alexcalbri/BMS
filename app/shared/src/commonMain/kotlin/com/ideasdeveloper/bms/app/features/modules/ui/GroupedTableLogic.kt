package com.ideasdeveloper.bms.app.features.modules.ui

import com.ideasdeveloper.bms.ui.UiColumnKind
import com.ideasdeveloper.bms.ui.UiCellEdit
import com.ideasdeveloper.bms.ui.UiDataCell
import com.ideasdeveloper.bms.ui.UiDataColumn
import com.ideasdeveloper.bms.ui.UiDataGroup
import com.ideasdeveloper.bms.ui.UiDataRow
import com.ideasdeveloper.bms.ui.UiRequest
import com.ideasdeveloper.bms.ui.UiStatusOption

// Logica pura de la tabla agrupada (sin Compose): paginacion local, seleccion, edicion de estados y anchos.

// Franja de color del grupo a la izquierda y columna de casillas, en dp.
internal const val GroupStripDp = 6
internal const val SelectColumnDp = 48

// Que hace "Ver mas" de un grupo.
internal sealed interface MoreStep {
    // Muestra localmente hasta [shown] filas ya recibidas.
    data class Local(val shown: Int) : MoreStep

    // Se acabaron las filas recibidas: ejecuta group.more.
    data object Remote : MoreStep

    data object None : MoreStep
}

// Filas visibles de un grupo: [shown] (o la primera pagina si aun no se ha pedido mas) sin pasar de las recibidas.
internal fun visibleRows(group: UiDataGroup, shown: Int?, pageSize: Int): Int =
    (shown ?: pageSize.coerceAtLeast(1)).coerceIn(0, group.rows.size)

// Total que se muestra junto al titulo del grupo.
internal fun groupTotal(group: UiDataGroup): Int = maxOf(group.total ?: group.rows.size, group.rows.size)

// Primero las filas ya recibidas, de pageSize en pageSize; cuando se acaban y el grupo tiene "more", esa accion.
internal fun moreStep(group: UiDataGroup, visible: Int, pageSize: Int): MoreStep = when {
    visible < group.rows.size -> MoreStep.Local((visible + pageSize.coerceAtLeast(1)).coerceAtMost(group.rows.size))
    group.more != null && groupTotal(group) > group.rows.size -> MoreStep.Remote
    else -> MoreStep.None
}

// Filas que aun no se ven (las no recibidas tambien cuentan): lo que dice el boton "Ver mas".
internal fun remainingRows(group: UiDataGroup, visible: Int): Int = (groupTotal(group) - visible).coerceAtLeast(0)

// Ids de las filas visibles que admiten seleccion.
internal fun selectableIds(group: UiDataGroup, visible: Int): List<String> =
    group.rows.asSequence().take(visible).filter { it.selectable }.map { it.id }.toList()

internal enum class GroupSelection { None, Some, All }

internal fun groupSelection(ids: List<String>, isSelected: (String) -> Boolean): GroupSelection {
    if (ids.isEmpty()) return GroupSelection.None
    val count = ids.count(isSelected)
    return when (count) {
        0 -> GroupSelection.None
        ids.size -> GroupSelection.All
        else -> GroupSelection.Some
    }
}

// Casilla del grupo: si estan todas las visibles las quita; si no, las marca todas.
internal fun toggleGroupSelection(ids: List<String>, selection: MutableMap<String, Boolean>) {
    if (groupSelection(ids) { selection.containsKey(it) } == GroupSelection.All) ids.forEach { selection.remove(it) }
    else ids.forEach { selection[it] = true }
}

// Ids de todas las filas de la tabla (para podar la seleccion cuando llega una pantalla nueva).
internal fun allRowIds(groups: List<UiDataGroup>): Set<String> =
    groups.flatMapTo(HashSet()) { group -> group.rows.map { it.id } }

// Opciones del menu de una celda de estado: las de la celda si trae, y si no las de la columna.
internal fun statusOptions(column: UiDataColumn, cell: UiDataCell): List<UiStatusOption> =
    cell.options ?: column.edit?.options.orEmpty()

// Una celda de estado se edita si su columna declara "edit", la celda no esta bloqueada y hay opciones que elegir.
internal fun isStatusEditable(column: UiDataColumn, cell: UiDataCell?): Boolean =
    cell != null && column.kind == UiColumnKind.Status && column.edit != null && cell.editable && statusOptions(column, cell).isNotEmpty()

// Peticion de cambiar el estado: la del servidor mas la fila y el valor en los parametros que ella declara.
internal fun statusEditRequest(edit: UiCellEdit, row: UiDataRow, option: UiStatusOption): UiRequest =
    edit.request.copy(params = edit.request.params + mapOf(edit.rowParam to row.id, edit.valueParam to option.value))

// Anchos en dp de las columnas. Declarados por el servidor, salvo en pantallas estrechas, donde la primera columna
// (la que se queda fija) no pasa de la mitad de lo que queda tras las casillas para dejar sitio al resto.
internal fun columnWidths(columns: List<UiDataColumn>, viewportDp: Int, selectable: Boolean): List<Int> {
    val widths = columns.map { it.width.coerceAtLeast(56) }.toMutableList()
    if (widths.isNotEmpty() && viewportDp < NarrowViewportDp) {
        val room = viewportDp - GroupStripDp - (if (selectable) SelectColumnDp else 0)
        widths[0] = minOf(widths[0], maxOf(MinFirstColumnDp, room / 2))
    }
    return widths
}

internal const val NarrowViewportDp = 600
internal const val MinFirstColumnDp = 120

// Ancho total de la tabla: franja + casillas + columnas.
internal fun tableWidth(widths: List<Int>, selectable: Boolean): Int =
    GroupStripDp + (if (selectable) SelectColumnDp else 0) + widths.sum()
