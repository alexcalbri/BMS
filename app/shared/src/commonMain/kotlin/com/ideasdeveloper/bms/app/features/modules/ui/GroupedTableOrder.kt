package com.ideasdeveloper.bms.app.features.modules.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.session.SessionStore
import com.ideasdeveloper.bms.app.features.viewas.viewAsReadOnly
import androidx.compose.runtime.collectAsState
import com.ideasdeveloper.bms.ui.UiDataColumn
import com.ideasdeveloper.bms.ui.UiGroupedTable
import kotlinx.coroutines.launch

// Un elemento de las listas ordenables: su clave (clave de columna o id de grupo) y el texto que se ve.
internal data class OrderItem(val key: String, val label: String)

// Intercambia el elemento [index] con su vecino (-1 sube, +1 baja); fuera de los extremos no hace nada.
internal fun <T> List<T>.moved(index: Int, delta: Int): List<T> = movedTo(index, index + delta)

// Saca el elemento de [from] y lo pone en [to] (arrastrar y soltar); fuera de la lista no hace nada.
internal fun <T> List<T>.movedTo(from: Int, to: Int): List<T> {
    if (from !in indices || to !in indices || from == to) return this
    return toMutableList().also { it.add(to, it.removeAt(from)) }
}

/**
 * Control «Ordenar» de una tabla agrupada con `prefsId`: abre el dialogo donde la persona elige el orden de las columnas
 * (menos la fija, que no se mueve) y de los grupos. Guarda preferencias (PUT): durante «ver como» (solo lectura) no se muestra.
 */
@Composable
internal fun TableOrderButton(table: UiGroupedTable, pinned: UiDataColumn?, context: ModuleRenderContext) {
    val session by SessionStore.session.collectAsState()
    if (viewAsReadOnly(session)) return
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }, enabled = !context.busy) {
        Text(tr("Ordenar"), color = context.colors.accentText, fontWeight = FontWeight.SemiBold)
    }
    if (open) TableOrderDialog(table, pinned, context) { open = false }
}

@Composable
private fun TableOrderDialog(table: UiGroupedTable, pinned: UiDataColumn?, context: ModuleRenderContext, onClose: () -> Unit) {
    val prefsId = table.prefsId ?: return
    val colors = context.colors
    val scope = rememberCoroutineScope()
    var columns by remember { mutableStateOf(table.columns.filter { it !== pinned }.map { OrderItem(it.key, it.label) }) }
    var groups by remember { mutableStateOf(table.groups.map { OrderItem(it.id, it.title) }) }
    // Restablecer: al guardar se mandan listas vacias y el servidor vuelve al orden por defecto.
    var reset by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }

    fun save() {
        saving = true
        failure = null
        scope.launch {
            val message = context.saveTablePrefs(
                prefsId,
                if (reset) emptyList() else columns.map { it.key },
                if (reset) emptyList() else groups.map { it.key },
            )
            saving = false
            if (message == null) onClose() else failure = message
        }
    }

    AlertDialog(
        onDismissRequest = { if (!saving) onClose() },
        title = { Text(tr("Ordenar la tabla")) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    tr("La primera columna no se mueve. El orden de las columnas es su prioridad: en pantallas estrechas se ocultan las últimas."),
                    color = colors.muted,
                    fontSize = 13.sp,
                )
                OrderList(tr("Columnas"), columns, !saving, onMove = { from, to -> columns = columns.movedTo(from, to); reset = false })
                OrderList(tr("Grupos"), groups, !saving, onMove = { from, to -> groups = groups.movedTo(from, to); reset = false })
                if (reset) Text(tr("Al guardar se usará el orden por defecto."), color = colors.accentText, fontSize = 13.sp)
                TextButton(onClick = { reset = true }, enabled = !saving && !reset) { Text(tr("Restablecer"), color = colors.accentText) }
                failure?.let { Text(it, color = colors.danger, fontSize = 13.sp) }
            }
        },
        confirmButton = { TextButton(onClick = { save() }, enabled = !saving) { Text(tr("Guardar")) } },
        dismissButton = { TextButton(onClick = onClose, enabled = !saving) { Text(tr("Cancelar")) } },
    )
}

// Alto fijo de cada fila: con el, el arrastre sabe cuantas filas ha recorrido el puntero.
private const val OrderRowDp = 44

/**
 * Lista ordenable. Cada fila se puede mover con los botones subir/bajar (teclado y lectores de pantalla) o arrastrando su asa
 * (raton y tactil; el gesto va solo en el asa para no chocar con el scroll del dialogo). [onMove] recibe de donde a donde.
 */
@Composable
internal fun OrderList(title: String, items: List<OrderItem>, enabled: Boolean, onMove: (from: Int, to: Int) -> Unit) {
    if (items.isEmpty()) return
    val rowPx = with(LocalDensity.current) { OrderRowDp.dp.toPx() }
    var dragging by remember { mutableIntStateOf(-1) }
    var dragY by remember { mutableFloatStateOf(0f) }
    val dragColor = MaterialTheme.colorScheme.surfaceVariant
    Column {
        Text(title, fontWeight = FontWeight.SemiBold)
        items.forEachIndexed { index, item ->
            val lifted = dragging == index
            // Fila arrastrada: sigue al puntero por encima de las demas, entre 0 y la ultima fila.
            val shift = if (lifted) dragY.coerceIn(-index * rowPx, (items.lastIndex - index) * rowPx) else 0f
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(OrderRowDp.dp)
                    .zIndex(if (lifted) 1f else 0f)
                    .offset { IntOffset(0, shift.roundToInt()) }
                    .then(if (lifted) Modifier.background(dragColor) else Modifier),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Asa: decorativa para los lectores de pantalla (los botones hacen lo mismo).
                Box(
                    modifier = Modifier
                        .size(OrderRowDp.dp)
                        .clearAndSetSemantics {}
                        .pointerInput(index, items.size, enabled) {
                            if (!enabled) return@pointerInput
                            detectDragGestures(
                                onDragStart = {
                                    dragging = index
                                    dragY = 0f
                                },
                                onDrag = { change, amount ->
                                    change.consume()
                                    dragY += amount.y
                                },
                                onDragEnd = {
                                    val target = (index + (dragY / rowPx).roundToInt()).coerceIn(0, items.lastIndex)
                                    dragging = -1
                                    dragY = 0f
                                    if (target != index) onMove(index, target)
                                },
                                onDragCancel = {
                                    dragging = -1
                                    dragY = 0f
                                },
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("⋮⋮", fontSize = 16.sp, color = LocalContentColor.current.copy(alpha = if (enabled) 0.7f else 0.38f))
                }
                Text(item.label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                MoveButton("▴", tr("Subir {0}", item.label), enabled && index > 0) { onMove(index, index - 1) }
                MoveButton("▾", tr("Bajar {0}", item.label), enabled && index < items.lastIndex) { onMove(index, index + 1) }
            }
            HorizontalDivider()
        }
    }
}

// Boton de 44dp para subir o bajar un elemento; el glifo es decorativo y la descripcion dice a quien afecta.
@Composable
private fun MoveButton(glyph: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        val content = LocalContentColor.current
        Text(glyph, fontSize = 18.sp, modifier = Modifier.clearAndSetSemantics {}, color = if (enabled) content else content.copy(alpha = 0.38f))
    }
}
