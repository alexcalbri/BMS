package com.ideasdeveloper.bms.app.features.modules.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.layout.HorizontalScrollArea
import com.ideasdeveloper.bms.app.core.layout.showsHorizontalScrollbar
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.core.theme.strongEnough
import com.ideasdeveloper.bms.ui.UiBoardAction
import com.ideasdeveloper.bms.ui.UiColumnKind
import com.ideasdeveloper.bms.ui.UiDataCell
import com.ideasdeveloper.bms.ui.UiDataColumn
import com.ideasdeveloper.bms.ui.UiDataGroup
import com.ideasdeveloper.bms.ui.UiDataRow
import com.ideasdeveloper.bms.ui.UiGroupedTable
import com.ideasdeveloper.bms.ui.UiPerson
import com.ideasdeveloper.bms.ui.UiTone

// Medidas de la tabla en dp: la fila mide 38 con raton y 48 en pantallas tactiles (objetivos de toque de 44 o mas).
@Immutable
private class TableMetrics(
    // Columnas que caben (la fija primero) y su ancho: la tabla ocupa todo el ancho disponible.
    val columns: List<UiDataColumn>,
    val widths: List<Int>,
    val width: Int,
    val selectable: Boolean,
    val viewport: Int,
    val touch: Boolean,
) {
    val rowHeight: Int = if (touch) 48 else 38
    val headerHeight: Int = if (touch) 40 else 34
    // El titulo de grupo y "Ver mas" se quedan en el borde visible: nunca mas anchos que la ventana.
    val pinnedWidth: Int = minOf(viewport, width)
    val startWidth: Int = GroupStripDp + (if (selectable) SelectColumnDp else 0) + (widths.firstOrNull() ?: 0)
}

/**
 * Tabla agrupada del servidor (UiGroupedTable): grupos plegables con color, columnas tipadas, clic en la fila, edicion
 * de estados con menu, seleccion y acciones en lote (las mismas piezas que el tablero). Un solo scroll horizontal para
 * toda la tabla; la primera columna, el titulo del grupo y "Ver mas" se quedan fijos al borde visible. Cada grupo
 * compone solo sus primeras pageSize filas: "Ver mas" suma las siguientes ya recibidas y despues pide al servidor.
 */
@Composable
internal fun ModuleGroupedTable(node: UiGroupedTable, context: ModuleRenderContext) {
    val colors = context.colors
    if (node.groups.isEmpty() || node.columns.isEmpty()) {
        Text(node.emptyText, color = colors.muted, fontSize = 13.sp)
        return
    }
    val selection = remember { mutableStateMapOf<String, Boolean>() }
    val rowIds = remember(node) { allRowIds(node.groups) }
    // Las filas que ya no estan en la tabla salen de la seleccion.
    LaunchedEffect(rowIds) { selection.keys.retainAll(rowIds) }
    // Plegado y filas mostradas por grupo: viven aqui para recordarse mientras la pantalla siga abierta.
    val collapsed = remember { mutableStateMapOf<String, Boolean>() }
    val shown = remember { mutableStateMapOf<String, Int>() }
    var pendingRun by remember { mutableStateOf<PendingBoardRun?>(null) }
    val onRun = remember(context.onAction, selection) {
        { action: UiBoardAction, ids: List<String>, value: String?, _: Boolean ->
            if (ids.isNotEmpty()) {
                val request = boardRunRequest(action, ids, value)
                if (request.confirm != null) {
                    pendingRun = PendingBoardRun(request, true)
                } else {
                    selection.clear()
                    context.onAction(request)
                }
            }
        }
    }
    BoardConfirmDialog(pendingRun, onDismiss = { pendingRun = null }) { pending ->
        pendingRun = null
        selection.clear()
        context.onAction(pending.request.copy(confirm = null))
    }
    val hasActions = node.actions.isNotEmpty()
    val selectable = hasActions && node.groups.any { group -> group.rows.any { it.selectable } }
    val noRows = node.groups.none { it.rows.isNotEmpty() }
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val viewport = maxWidth.value.toInt()
        val touch = !showsHorizontalScrollbar
        // Columnas que caben segun el ancho (el orden en que llegan es la prioridad) y ancho de cada una.
        val layout = remember(node.columns, viewport, selectable) { layoutColumns(node.columns, viewport, selectable) }
        val metrics = remember(layout, selectable, viewport, touch) {
            TableMetrics(layout.columns, layout.widths, maxOf(layout.width, viewport), selectable, viewport, touch)
        }
        val scroll = rememberScrollState()
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (node.prefsId != null) {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                    TableOrderButton(node, pinnedColumn(node.columns), context)
                }
            }
            if (hasActions) GroupedSelectionBar(node.actions, selection, context, onRun)
            HorizontalScrollArea(state = scroll) {
                Column(modifier = Modifier.width(metrics.width.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    node.groups.forEach { group ->
                        key(group.id) { GroupBlock(group, node, metrics, scroll, collapsed, shown, selection, context) }
                    }
                }
            }
            if (noRows) Text(node.emptyText, color = colors.muted, fontSize = 13.sp)
        }
    }
}

// La barra de acciones en lote aparece solo con algo marcado; es la que lee el tamano de la seleccion.
@Composable
private fun GroupedSelectionBar(
    actions: List<UiBoardAction>,
    selection: SnapshotStateMap<String, Boolean>,
    context: ModuleRenderContext,
    onRun: (UiBoardAction, List<String>, String?, Boolean) -> Unit,
) {
    if (selection.isEmpty()) return
    BoardSelectionBar(actions, selection, context.colors, !context.busy, onRun) { selection.clear() }
}

// Parte izquierda de una fila o cabecera: franja de color, casillas y primera columna. Se queda al borde visible
// al desplazar (el desplazamiento se lee en la fase de layout, sin recomponer).
@Composable
private fun PinnedStart(metrics: TableMetrics, scroll: ScrollState, background: Color, strip: Color, content: @Composable () -> Unit) {
    Row(
        modifier = Modifier
            .width(metrics.startWidth.dp)
            .fillMaxHeight()
            .zIndex(1f)
            .offset { IntOffset(scroll.value, 0) }
            .background(background),
    ) {
        Box(Modifier.width(GroupStripDp.dp).fillMaxHeight().background(strip))
        content()
    }
}

@Composable
private fun GroupBlock(
    group: UiDataGroup,
    table: UiGroupedTable,
    metrics: TableMetrics,
    scroll: ScrollState,
    collapsedMap: SnapshotStateMap<String, Boolean>,
    shownMap: SnapshotStateMap<String, Int>,
    selection: SnapshotStateMap<String, Boolean>,
    context: ModuleRenderContext,
) {
    val colors = context.colors
    val dark = AppTheme.colors.dark
    val isCollapsed = collapsedMap[group.id] ?: group.collapsed
    val visible = visibleRows(group, shownMap[group.id], table.pageSize)
    val fill = labelColor(group.color, dark)
    val titleColor = remember(fill, colors.surface, dark) {
        strongEnough(fill.fill, colors.surface, if (dark) Color.White else Color.Black, 4.5)
    }
    Column(modifier = Modifier.width(metrics.width.dp).background(colors.surface, RoundedCornerShape(8.dp))) {
        GroupTitle(group, metrics, scroll, isCollapsed, visible, titleColor, selection, context) {
            collapsedMap[group.id] = !isCollapsed
        }
        if (isCollapsed) return@Column
        Row(Modifier.width(metrics.width.dp).height(metrics.headerHeight.dp).background(colors.surfaceAlt)) {
            PinnedStart(metrics, scroll, colors.surfaceAlt, fill.fill) {
                if (metrics.selectable) Spacer(Modifier.width(SelectColumnDp.dp))
                metrics.columns.firstOrNull()?.let { HeaderCell(it, metrics.widths[0], colors) }
            }
            metrics.columns.forEachIndexed { index, column -> if (index > 0) HeaderCell(column, metrics.widths[index], colors) }
        }
        group.rows.take(visible).forEach { row ->
            key(row.id) { GroupedRow(row, metrics.columns, fill, metrics, scroll, selection, context) }
        }
        val step = moreStep(group, visible, table.pageSize)
        if (step != MoreStep.None) {
            Box(Modifier.width(metrics.pinnedWidth.dp).offset { IntOffset(scroll.value, 0) }) {
                ShowMoreButton(remainingRows(group, visible), colors) {
                    when (step) {
                        is MoreStep.Local -> shownMap[group.id] = step.shown
                        MoreStep.Remote -> if (!context.busy) group.more?.let { context.onAction(it) }
                        MoreStep.None -> Unit
                    }
                }
            }
        }
    }
}

// Titulo del grupo: casilla (selecciona las filas visibles), flecha, titulo con el color del grupo, total y acciones.
@Composable
private fun GroupTitle(
    group: UiDataGroup,
    metrics: TableMetrics,
    scroll: ScrollState,
    collapsed: Boolean,
    visible: Int,
    titleColor: Color,
    selection: SnapshotStateMap<String, Boolean>,
    context: ModuleRenderContext,
    onToggle: () -> Unit,
) {
    val colors = context.colors
    val height = metrics.rowHeight.dp
    Row(
        modifier = Modifier
            .width(metrics.pinnedWidth.dp)
            .heightIn(min = height)
            .offset { IntOffset(scroll.value, 0) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(Modifier.width(GroupStripDp.dp))
        if (metrics.selectable) {
            val ids = remember(group.rows, visible) { selectableIds(group, visible) }
            if (!collapsed && ids.isNotEmpty()) {
                val state by remember(ids, selection) { derivedStateOf { groupSelection(ids) { selection.containsKey(it) } } }
                val toggle = when (state) {
                    GroupSelection.All -> ToggleableState.On
                    GroupSelection.Some -> ToggleableState.Indeterminate
                    GroupSelection.None -> ToggleableState.Off
                }
                Box(
                    modifier = Modifier
                        .width(SelectColumnDp.dp)
                        .heightIn(min = height)
                        .triStateToggleable(
                            state = toggle,
                            enabled = !context.busy,
                            role = Role.Checkbox,
                            onClick = { toggleGroupSelection(ids, selection) },
                        )
                        .semantics { contentDescription = tr("Seleccionar grupo {0}", group.title) },
                    contentAlignment = Alignment.Center,
                ) { TriStateCheckbox(state = toggle, onClick = null, colors = checkboxColors(context)) }
            } else {
                Spacer(Modifier.width(SelectColumnDp.dp))
            }
        }
        Row(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = height)
                .clickable(
                    role = Role.Button,
                    onClickLabel = if (collapsed) tr("Abrir {0}", group.title) else tr("Cerrar {0}", group.title),
                    onClick = onToggle,
                )
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(if (collapsed) "▸" else "▾", color = titleColor, fontSize = 14.sp)
            Text(group.title, color = titleColor, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Text(groupTotal(group).toString(), color = colors.muted, fontSize = 13.sp)
        }
        if (group.actions.isNotEmpty()) {
            Row(Modifier.padding(end = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                group.actions.forEach { ModuleNode(it, context) }
            }
        }
    }
}

@Composable
private fun checkboxColors(context: ModuleRenderContext) = context.colors.let {
    CheckboxDefaults.colors(checkedColor = it.accent, uncheckedColor = it.muted, checkmarkColor = it.onAccent)
}

@Composable
private fun HeaderCell(column: UiDataColumn, width: Int, colors: ModuleColors) {
    Box(
        modifier = Modifier.width(width.dp).fillMaxHeight().padding(horizontal = 12.dp),
        contentAlignment = when (column.kind) {
            UiColumnKind.Status -> Alignment.Center
            UiColumnKind.Money -> Alignment.CenterEnd
            else -> Alignment.CenterStart
        },
    ) {
        Text(column.label, color = colors.muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun GroupedRow(
    row: UiDataRow,
    columns: List<UiDataColumn>,
    groupColor: LabelColor,
    metrics: TableMetrics,
    scroll: ScrollState,
    selection: SnapshotStateMap<String, Boolean>,
    context: ModuleRenderContext,
) {
    val colors = context.colors
    // Solo cambia cuando esta fila se marca o desmarca; las demas no se redibujan.
    val selected by remember(selection, row.id) { derivedStateOf { selection.containsKey(row.id) } }
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val background = when {
        selected -> colors.accent.copy(alpha = 0.14f).compositeOver(colors.surface)
        hovered -> colors.surfaceAlt
        else -> colors.surface
    }
    val name = columns.firstOrNull()?.let { row.cells[it.key]?.text }.orEmpty()
    val action = row.action
    Column {
        Row(
            modifier = Modifier
                .width(metrics.width.dp)
                .height(metrics.rowHeight.dp)
                .hoverable(interaction)
                .background(background)
                .then(
                    if (action != null) {
                        Modifier.clickable(
                            enabled = !context.busy,
                            role = Role.Button,
                            onClickLabel = name.takeIf { it.isNotBlank() }?.let { tr("Abrir {0}", it) },
                        ) { context.onAction(action) }
                    } else Modifier,
                ),
        ) {
            PinnedStart(metrics, scroll, background, groupColor.fill) {
                if (metrics.selectable) {
                    Box(
                        modifier = Modifier
                            .width(SelectColumnDp.dp)
                            .fillMaxHeight()
                            .then(
                                if (row.selectable) {
                                    Modifier
                                        .toggleable(
                                            value = selected,
                                            enabled = !context.busy,
                                            role = Role.Checkbox,
                                            onValueChange = { if (selection.containsKey(row.id)) selection.remove(row.id) else selection[row.id] = true },
                                        )
                                        .semantics { contentDescription = tr("Seleccionar {0}", name) }
                                } else Modifier,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (row.selectable) Checkbox(checked = selected, onCheckedChange = null, colors = checkboxColors(context))
                    }
                }
                columns.firstOrNull()?.let { DataCell(it, row.cells[it.key], row, metrics.widths[0], true, metrics.touch, context) }
            }
            columns.forEachIndexed { index, column ->
                if (index > 0) DataCell(column, row.cells[column.key], row, metrics.widths[index], false, metrics.touch, context)
            }
        }
        HorizontalDivider(color = colors.border, modifier = Modifier.width(metrics.width.dp))
    }
}

@Composable
private fun DataCell(
    column: UiDataColumn,
    cell: UiDataCell?,
    row: UiDataRow,
    width: Int,
    first: Boolean,
    touch: Boolean,
    context: ModuleRenderContext,
) {
    val colors = context.colors
    if (cell == null) {
        Spacer(Modifier.width(width.dp))
        return
    }
    when (column.kind) {
        UiColumnKind.Status -> StatusCell(column, cell, row, width, context)
        UiColumnKind.People -> PeopleCell(cell, width, context)
        else -> {
            // Fecha vencida (danger) en negrita y color de peligro; el resto, el color del tono o el del texto.
            val danger = cell.tone == UiTone.Danger
            val textColor = cell.tone?.let { colors.tone(it) } ?: colors.text
            Row(
                modifier = Modifier.width(width.dp).fillMaxHeight().padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = if (column.kind == UiColumnKind.Money) Arrangement.End else Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    cell.text,
                    color = textColor,
                    fontSize = 13.sp,
                    fontWeight = when {
                        danger -> FontWeight.Bold
                        first -> FontWeight.SemiBold
                        else -> FontWeight.Normal
                    },
                    maxLines = if (first && touch) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                cell.badges.forEach { ModuleBadge(it, colors) }
            }
        }
    }
}

// Celda de estado: bloque de color a toda la celda con el texto centrado; si se puede cambiar abre el menu de opciones.
@Composable
private fun StatusCell(column: UiDataColumn, cell: UiDataCell, row: UiDataRow, width: Int, context: ModuleRenderContext) {
    val dark = AppTheme.colors.dark
    var open by remember { mutableStateOf(false) }
    val edit = column.edit
    val editable = edit != null && isStatusEditable(column, cell)
    val label = labelColor(cell.color, dark)
    Box(
        modifier = Modifier
            .width(width.dp)
            .fillMaxHeight()
            .then(if (cell.text.isNotBlank()) Modifier.background(label.fill) else Modifier)
            .then(
                if (editable) {
                    Modifier.clickable(enabled = !context.busy, role = Role.Button, onClickLabel = tr("Cambiar {0}", column.label)) { open = true }
                } else Modifier,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (cell.text.isNotBlank()) {
            Text(
                cell.text,
                color = label.on,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
        }
        if (editable && edit != null) {
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                statusOptions(column, cell).forEach { option ->
                    DropdownMenuItem(
                        text = {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Box(Modifier.size(12.dp).background(labelColor(option.color, dark).fill, CircleShape))
                                Text(option.label)
                            }
                        },
                        onClick = {
                            open = false
                            context.onAction(statusEditRequest(edit, row, option))
                        },
                    )
                }
            }
        }
    }
}

// Avatares con iniciales (hasta 3 y "+N"); un solo elemento de accesibilidad con los nombres.
@Composable
private fun PeopleCell(cell: UiDataCell, width: Int, context: ModuleRenderContext) {
    val colors = context.colors
    val people = cell.people
    Row(
        modifier = Modifier.width(width.dp).fillMaxHeight().padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (people.isEmpty()) {
            if (cell.text.isNotBlank()) Text(cell.text, color = colors.text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            return@Row
        }
        Row(
            modifier = Modifier.clearAndSetSemantics { contentDescription = people.joinToString(", ") { it.name } },
            horizontalArrangement = Arrangement.spacedBy((-6).dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            people.take(MaxAvatars).forEach { Avatar(it, colors) }
            if (people.size > MaxAvatars) {
                Box(
                    modifier = Modifier.size(AvatarDp.dp).background(colors.surfaceAlt, CircleShape).border(1.5.dp, colors.surface, CircleShape),
                    contentAlignment = Alignment.Center,
                ) { Text("+${people.size - MaxAvatars}", color = colors.text, fontSize = 11.sp, fontWeight = FontWeight.Bold) }
            }
        }
    }
}

private const val MaxAvatars = 3
private const val AvatarDp = 28

@Composable
private fun Avatar(person: UiPerson, colors: ModuleColors) {
    val label = avatarColor(person.id, AppTheme.colors.dark)
    Box(
        modifier = Modifier.size(AvatarDp.dp).background(label.fill, CircleShape).border(1.5.dp, colors.surface, CircleShape),
        contentAlignment = Alignment.Center,
    ) { Text(person.initials, color = label.on, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1) }
}
