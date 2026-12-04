package com.ideasdeveloper.bms.app.features.modules.ui

import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.theme.AppColors
import com.ideasdeveloper.bms.app.core.layout.AdaptiveGrid
import com.ideasdeveloper.bms.app.core.layout.AdaptiveLayout
import com.ideasdeveloper.bms.app.core.layout.HorizontalScrollArea
import com.ideasdeveloper.bms.app.core.ui.CopyableCode
import com.ideasdeveloper.bms.app.core.ui.DateFieldPicker
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.zIndex
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ideasdeveloper.bms.app.features.shell.ui.toComposeColor
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import com.ideasdeveloper.bms.ui.UiFileRef
import com.ideasdeveloper.bms.ui.UiFieldValues
import com.ideasdeveloper.bms.app.features.modules.data.ModuleException
import com.ideasdeveloper.bms.app.core.platform.rememberFilePicker
import com.ideasdeveloper.bms.app.core.platform.PickedFile
import androidx.compose.runtime.rememberCoroutineScope
import com.ideasdeveloper.bms.ui.UiAction
import com.ideasdeveloper.bms.ui.UiBadge
import com.ideasdeveloper.bms.ui.UiBarChart
import com.ideasdeveloper.bms.ui.UiBoard
import com.ideasdeveloper.bms.ui.UiBoardAction
import com.ideasdeveloper.bms.ui.UiSuggestion
import com.ideasdeveloper.bms.ui.UiBoardCard
import com.ideasdeveloper.bms.ui.UiBoardColumn
import com.ideasdeveloper.bms.ui.UiButton
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiColumn
import com.ideasdeveloper.bms.ui.UiRequest
import com.ideasdeveloper.bms.ui.UiDivider
import com.ideasdeveloper.bms.ui.UiField
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiGrid
import com.ideasdeveloper.bms.ui.UiImage
import com.ideasdeveloper.bms.ui.UiList
import com.ideasdeveloper.bms.ui.UiMetric
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiRow
import com.ideasdeveloper.bms.ui.UiSpacer
import com.ideasdeveloper.bms.ui.UiStatus
import com.ideasdeveloper.bms.ui.UiSuggest
import com.ideasdeveloper.bms.ui.UiSuggestions
import com.ideasdeveloper.bms.ui.UiTable
import com.ideasdeveloper.bms.ui.UiText
import com.ideasdeveloper.bms.ui.UiTextStyle
import com.ideasdeveloper.bms.ui.UiTimeline
import com.ideasdeveloper.bms.ui.UiTone
import com.ideasdeveloper.bms.ui.UiUnknownAction
import kotlinx.coroutines.delay

/**
 * Estado del arrastre de una tarjeta del tablero. Las coordenadas de columnas y tarjetas viven en mapas
 * no observables (solo se leen al iniciar o terminar el arrastre); lo observable es `dragging`, `pointer`
 * y `dragOffset`, que cambian durante el gesto.
 */
@Stable
private class BoardDragState {
    val columns = mutableMapOf<String, LayoutCoordinates>()
    val cards = mutableMapOf<String, LayoutCoordinates>()
    var dragging by mutableStateOf<String?>(null)
    var pointer by mutableStateOf(Offset.Zero)
    var dragOffset by mutableStateOf(Offset.Zero)

    // Only the horizontal position counts: a column is as tall as its cards, and dropping below
    // the last card of a short column must still land in it.
    fun columnAt(position: Offset): String? = columns.entries.firstOrNull { (_, coordinates) ->
        coordinates.isAttached && coordinates.boundsInRoot().let { position.x >= it.left && position.x < it.right }
    }?.key

    fun dropTarget(): String? = columnAt(pointer + dragOffset)

    fun start(cardId: String, origin: Offset, downPosition: Offset, startPosition: Offset) {
        dragging = cardId
        pointer = origin + downPosition
        dragOffset = startPosition - downPosition
    }

    fun stop() {
        dragging = null
        dragOffset = Offset.Zero
    }
}

// Tablero kanban: columnas con desplazamiento horizontal. Una tarjeta se arrastra a otra columna
// (con el raton directamente; en pantallas tactiles tras mantenerla presionada, para no chocar con
// el desplazamiento) o se mueve con su menu "Mover a". Con acciones, tambien se seleccionan tarjetas
// para aplicarlas en bloque.
@Composable
internal fun ModuleBoard(node: UiBoard, context: ModuleRenderContext) {
    val colors = context.colors
    if (node.columns.isEmpty()) {
        Text(node.emptyText, color = colors.muted, fontSize = 13.sp)
        return
    }
    val drag = remember { BoardDragState() }
    // La columna de destino se deriva de los estados del arrastre: este composable solo recompone al
    // cambiar de columna, no en cada frame del gesto.
    val target by remember(drag) { derivedStateOf { drag.dragging?.let { drag.dropTarget() } } }
    val dragging = drag.dragging
    // Columna que contiene la tarjeta arrastrada; se calcula una vez por cambio de arrastre.
    val draggedColumnId = remember(node, dragging) {
        dragging?.let { id -> node.columns.firstOrNull { column -> column.cards.any { it.id == id } }?.id }
    }
    val onMove = remember(node.move, context.onAction) {
        { cardId: String, columnId: String ->
            node.move?.let { move -> context.onAction(move.copy(params = move.params + mapOf("card" to cardId, "column" to columnId))) }
            Unit
        }
    }
    val canMove = node.move != null && !context.busy

    // Seleccion: mapa observable por id de tarjeta; cada tarjeta lee solo si ella esta marcada (derivedStateOf),
    // asi marcar una no redibuja las demas. Sobrevive a "Ver mas" porque vive aqui y no en la columna.
    var selecting by remember { mutableStateOf(false) }
    val selection = remember { mutableStateMapOf<String, Boolean>() }
    // Ids del tablero: se recalculan solo cuando llega un tablero nuevo, y la poda depende de este conjunto.
    val cardIds = remember(node) { node.columns.flatMapTo(HashSet()) { column -> column.cards.map { it.id } } }
    LaunchedEffect(cardIds) {
        // Las tarjetas que ya no estan en el tablero salen de la seleccion.
        selection.keys.retainAll(cardIds)
    }
    // Accion con confirmacion en espera; la seleccion se conserva hasta que de verdad se ejecute.
    var pendingRun by remember { mutableStateOf<PendingBoardRun?>(null) }
    val onRun = remember(context.onAction, selection) {
        { action: UiBoardAction, ids: List<String>, value: String?, bulk: Boolean ->
            if (ids.isNotEmpty()) {
                val request = boardRunRequest(action, ids, value)
                if (request.confirm != null) {
                    pendingRun = PendingBoardRun(request, bulk)
                } else {
                    // Solo la accion sobre la seleccion sale del modo seleccion; la de una tarjeta no la toca.
                    if (bulk) {
                        selection.clear()
                        selecting = false
                    }
                    context.onAction(request)
                }
            }
        }
    }
    BoardConfirmDialog(pendingRun, onDismiss = { pendingRun = null }) { pending ->
        pendingRun = null
        if (pending.bulk) {
            selection.clear()
            selecting = false
        }
        context.onAction(pending.request.copy(confirm = null))
    }
    val hasActions = node.actions.isNotEmpty()

    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        // Barra fija sobre el area desplazable: siempre visible aunque el tablero se desplace de lado.
        if (hasActions) {
            if (selecting) {
                BoardSelectionBar(node.actions, selection, colors, !context.busy, onRun) {
                    selection.clear()
                    selecting = false
                }
            } else {
                TextButton(onClick = { selecting = true }, enabled = !context.busy) {
                    Text(tr("Seleccionar"), color = colors.accentText, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        // Las columnas mantienen su ancho (columnWidth) y el tablero se desplaza con barra visible en escritorio y web.
        HorizontalScrollArea { Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(bottom = 4.dp),
        ) {
            node.columns.forEach { column ->
                val hostsDragged = draggedColumnId == column.id
                BoardColumn(
                    node = node,
                    column = column,
                    drag = drag,
                    highlighted = target == column.id && !hostsDragged,
                    hostsDragged = hostsDragged,
                    draggedCardId = if (hostsDragged) dragging else null,
                    canMove = canMove,
                    onMove = onMove,
                    selecting = selecting,
                    selection = selection,
                    onRun = onRun,
                    context = context,
                )
            }
        } }
    }
}

// Accion de tablero que espera confirmacion; bulk indica si se aplica a la seleccion o a una sola tarjeta.
internal class PendingBoardRun(val request: UiRequest, val bulk: Boolean)

// Peticion de una accion en lote: los parametros de la accion mas "cards" (ids separados por coma) y, si hay, "value".
internal fun boardRunRequest(action: UiBoardAction, ids: List<String>, value: String?): UiRequest =
    action.request.copy(
        params = action.request.params + mapOf("cards" to ids.joinToString(",")) + (value?.let { mapOf("value" to it) } ?: emptyMap()),
    )

// Pregunta de confirmacion de una accion en lote; sin accion en espera no dibuja nada.
@Composable
internal fun BoardConfirmDialog(pending: PendingBoardRun?, onDismiss: () -> Unit, onConfirm: (PendingBoardRun) -> Unit) {
    if (pending == null) return
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(pending.request.confirm.orEmpty()) },
        confirmButton = { TextButton(onClick = { onConfirm(pending) }) { Text(tr("Continuar")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancelar")) } },
    )
}

// Barra del modo seleccion: contador, acciones (con submenu si traen opciones) y "Cancelar".
@Composable
internal fun BoardSelectionBar(
    actions: List<UiBoardAction>,
    selection: SnapshotStateMap<String, Boolean>,
    colors: ModuleColors,
    enabled: Boolean,
    onRun: (UiBoardAction, List<String>, String?, Boolean) -> Unit,
    onCancel: () -> Unit,
) {
    // Solo esta barra lee el tamano de la seleccion.
    val count = selection.size
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surfaceAlt, RoundedCornerShape(12.dp))
            .border(1.dp, colors.border, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(
            if (count == 1) tr("1 seleccionado") else tr("{0} seleccionados", count),
            color = colors.text, fontSize = 14.sp, fontWeight = FontWeight.Bold,
        )
        actions.forEach { action ->
            BoardActionButton(action, colors, enabled && count > 0) { value -> onRun(action, selection.keys.toList(), value, true) }
        }
        TextButton(onClick = onCancel) { Text(tr("Cancelar"), color = colors.muted) }
    }
}

// Boton de una accion: sin opciones la ejecuta; con opciones abre un menu con ellas.
@Composable
internal fun BoardActionButton(action: UiBoardAction, colors: ModuleColors, enabled: Boolean, onRun: (String?) -> Unit) {
    val color = if (action.tone == UiTone.Danger) colors.danger else colors.accentText
    val options = action.options
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(
            onClick = { if (options.isNullOrEmpty()) onRun(null) else open = true },
            enabled = enabled,
        ) {
            Text(if (options.isNullOrEmpty()) action.label else "${action.label} ▾", color = if (enabled) color else colors.muted, fontWeight = FontWeight.SemiBold)
        }
        if (!options.isNullOrEmpty()) {
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                options.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option.label) },
                        onClick = {
                            open = false
                            onRun(option.value)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun BoardColumn(
    node: UiBoard,
    column: UiBoardColumn,
    drag: BoardDragState,
    highlighted: Boolean,
    hostsDragged: Boolean,
    draggedCardId: String?,
    canMove: Boolean,
    onMove: (String, String) -> Unit,
    selecting: Boolean,
    selection: SnapshotStateMap<String, Boolean>,
    onRun: (UiBoardAction, List<String>, String?, Boolean) -> Unit,
    context: ModuleRenderContext,
) {
    val colors = context.colors
    var shown by remember(column.id) { mutableIntStateOf(PageSize) }
    DisposableEffect(drag, column.id) { onDispose { drag.columns.remove(column.id) } }
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .width(node.columnWidth.dp)
            .zIndex(if (hostsDragged) 1f else 0f)
            .onGloballyPositioned { drag.columns[column.id] = it }
            .background(if (highlighted) colors.accent.copy(alpha = 0.14f) else colors.surfaceAlt, RoundedCornerShape(16.dp))
            .border(1.dp, if (highlighted) colors.accent else colors.border, RoundedCornerShape(16.dp))
            .padding(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(10.dp).background(colors.tone(column.tone), CircleShape))
            Text(column.title, color = colors.text, fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Text(column.cards.size.toString(), color = colors.muted, fontSize = 12.sp)
        }
        if (column.caption.isNotBlank()) Text(column.caption, color = colors.muted, fontSize = 12.sp)
        if (column.cards.isEmpty()) Text(tr("Sin elementos."), color = colors.muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 8.dp))
        if (selecting && column.cards.isNotEmpty()) {
            // Solo las tarjetas ya cargadas (las que muestra "Ver mas") entran en "Seleccionar todos".
            val loaded = column.cards.take(shown)
            val allSelected by remember(selection, loaded) { derivedStateOf { loaded.all { selection.containsKey(it.id) } } }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().clickable(enabled = !context.busy) {
                    if (allSelected) loaded.forEach { selection.remove(it.id) } else loaded.forEach { selection[it.id] = true }
                },
            ) {
                Checkbox(
                    checked = allSelected,
                    onCheckedChange = null,
                    colors = CheckboxDefaults.colors(checkedColor = colors.accent, uncheckedColor = colors.muted, checkmarkColor = colors.onAccent),
                )
                Text(tr("Seleccionar todos"), color = colors.text, fontSize = 12.sp)
            }
        }
        column.cards.take(shown).forEach { card ->
            key(card.id) {
                BoardCard(
                    card = card,
                    column = column,
                    columns = node.columns,
                    actions = node.actions,
                    drag = drag,
                    isDragged = draggedCardId == card.id,
                    canMove = canMove,
                    onMove = onMove,
                    selecting = selecting,
                    selection = selection,
                    onRun = onRun,
                    context = context,
                )
            }
        }
        if (column.cards.size > shown) ShowMoreButton(column.cards.size - shown, colors) { shown += PageSize }
        column.footer?.let { ModuleButton(it, context) }
    }
}

@Composable
private fun BoardCard(
    card: UiBoardCard,
    column: UiBoardColumn,
    columns: List<UiBoardColumn>,
    actions: List<UiBoardAction>,
    drag: BoardDragState,
    isDragged: Boolean,
    canMove: Boolean,
    onMove: (String, String) -> Unit,
    selecting: Boolean,
    selection: SnapshotStateMap<String, Boolean>,
    onRun: (UiBoardAction, List<String>, String?, Boolean) -> Unit,
    context: ModuleRenderContext,
) {
    val colors = context.colors
    var menu by remember(card.id) { mutableStateOf(false) }
    // Accion con opciones elegida en el menu: muestra sus opciones como submenu.
    var submenu by remember(card.id) { mutableStateOf<UiBoardAction?>(null) }
    val currentOnMove by rememberUpdatedState(onMove)
    // Solo cambia cuando esta tarjeta se marca o desmarca; las demas no se redibujan.
    val selected by remember(selection, card.id) { derivedStateOf { selection.containsKey(card.id) } }
    // El arrastre se desactiva mientras se selecciona.
    val dragEnabled = canMove && !selecting
    DisposableEffect(drag, card.id) { onDispose { drag.cards.remove(card.id) } }
    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .fillMaxWidth()
            // Solo las tarjetas movibles guardan su posicion; es un holder no observable.
            .then(if (dragEnabled) Modifier.onGloballyPositioned { drag.cards[card.id] = it } else Modifier)
            .graphicsLayer {
                if (isDragged) {
                    translationX = drag.dragOffset.x
                    translationY = drag.dragOffset.y
                    shadowElevation = 12f
                }
            }
            .background(if (selected) colors.accent.copy(alpha = 0.12f) else colors.surface, RoundedCornerShape(12.dp))
            .border(1.dp, if (isDragged || selected) colors.accent else colors.border, RoundedCornerShape(12.dp))
            .then(
                if (selecting) {
                    // En modo seleccion tocar la tarjeta la marca en vez de abrirla.
                    Modifier.clickable(enabled = !context.busy) {
                        if (selection.containsKey(card.id)) selection.remove(card.id) else selection[card.id] = true
                    }
                } else {
                    card.action?.let { action -> Modifier.clickable(enabled = !context.busy) { context.onAction(action) } } ?: Modifier
                }
            )
            // After clickable so the drag sees the pointer first and its consumed events
            // cancel the click (opening the card) and the board scroll.
            .then(
                if (dragEnabled) Modifier.pointerInput(card.id, column.id, drag) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val start = if (down.type == PointerType.Mouse) {
                            awaitTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                        } else {
                            awaitLongPressOrCancellation(down.id)
                        } ?: return@awaitEachGesture
                        val origin = drag.cards[card.id]?.takeIf { it.isAttached }?.positionInRoot() ?: Offset.Zero
                        drag.start(card.id, origin, down.position, start.position)
                        var dropped: String? = null
                        try {
                            val completed = drag(start.id) { change ->
                                drag.dragOffset += change.positionChange()
                                change.consume()
                            }
                            if (completed) {
                                // The release must not also open the card.
                                currentEvent.changes.forEach { it.consume() }
                                dropped = drag.dropTarget()
                            }
                        } finally {
                            drag.stop()
                        }
                        dropped?.takeIf { it != column.id }?.let { currentOnMove(card.id, it) }
                    }
                } else Modifier
            )
            .padding(10.dp),
    ) {
        if (selecting) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = selected,
                    onCheckedChange = null,
                    colors = CheckboxDefaults.colors(checkedColor = colors.accent, uncheckedColor = colors.muted, checkmarkColor = colors.onAccent),
                )
                Text(card.title, color = colors.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            }
        } else {
            Text(card.title, color = colors.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
        if (card.subtitle.isNotBlank()) Text(card.subtitle, color = colors.muted, fontSize = 12.sp, maxLines = 2)
        card.details.forEach { Text(it, color = colors.muted, fontSize = 12.sp) }
        ModuleBadges(card.badges, colors)
        val canPickColumn = canMove && columns.size > 1
        if (!selecting && (canPickColumn || actions.isNotEmpty())) {
            Box {
                Text(
                    when {
                        canPickColumn && actions.isNotEmpty() -> tr("Mover / Acciones")
                        canPickColumn -> tr("Mover a...")
                        else -> tr("Acciones")
                    },
                    color = colors.accentText,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable { submenu = null; menu = true }.padding(vertical = 2.dp),
                )
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false; submenu = null }) {
                    val chosen = submenu
                    if (chosen != null) {
                        DropdownMenuItem(text = { Text("‹ ${chosen.label}", fontWeight = FontWeight.SemiBold) }, onClick = { submenu = null })
                        chosen.options.orEmpty().forEach { option ->
                            DropdownMenuItem(
                                text = { Text(option.label) },
                                onClick = {
                                    menu = false
                                    submenu = null
                                    onRun(chosen, listOf(card.id), option.value, false)
                                },
                            )
                        }
                    } else {
                        if (canPickColumn) columns.filter { it.id != column.id }.forEach { other ->
                            DropdownMenuItem(
                                text = { Text(other.title) },
                                onClick = {
                                    menu = false
                                    onMove(card.id, other.id)
                                },
                            )
                        }
                        if (canPickColumn && actions.isNotEmpty()) HorizontalDivider(color = colors.border)
                        actions.forEach { action ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        if (action.options.isNullOrEmpty()) action.label else "${action.label} ›",
                                        color = if (action.tone == UiTone.Danger) colors.danger else Color.Unspecified,
                                    )
                                },
                                enabled = !context.busy,
                                onClick = {
                                    if (action.options.isNullOrEmpty()) {
                                        menu = false
                                        onRun(action, listOf(card.id), null, false)
                                    } else {
                                        submenu = action
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
