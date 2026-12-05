package com.ideasdeveloper.bms.app.features.modules.ui

import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.session.SessionStore
import com.ideasdeveloper.bms.app.features.viewas.viewAsBlocksAction
import androidx.compose.runtime.collectAsState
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

@Composable
internal fun ModuleCard(node: UiCard, context: ModuleRenderContext) {
    val colors = context.colors
    Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface, RoundedCornerShape(18.dp))
            .border(1.dp, colors.border, RoundedCornerShape(18.dp))
            .padding(horizontal = 18.dp, vertical = 16.dp),
    ) {
        // Acordeon: el titulo abre y cierra la tarjeta.
        val collapsible = node.collapsible && node.title != null
        var open by remember(node.title, node.expanded) { mutableStateOf(node.expanded) }
        if (node.title != null || node.actions.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                val title = node.title.orEmpty().uppercase()
                Text(
                    if (collapsible) "${if (open) "\u25BE" else "\u25B8"}  $title" else title,
                    color = colors.muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp,
                    modifier = if (collapsible) Modifier.clickable { open = !open }.padding(vertical = 4.dp) else Modifier,
                )
                if (!collapsible || open) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { node.actions.forEach { ModuleNode(it, context) } }
            }
        }
        if (!collapsible || open) node.children.forEach { ModuleNode(it, context) }
    }
}

@Composable
internal fun ModuleImage(node: UiImage, context: ModuleRenderContext) {
    val bitmap by produceState<ImageBitmap?>(null, node.url) { value = context.loadImage(node.url) }
    val loaded = bitmap
    if (loaded != null) {
        Image(
            bitmap = loaded,
            contentDescription = node.description.ifBlank { null },
            contentScale = ContentScale.Fit,
            modifier = Modifier.height(node.height.dp),
        )
    } else {
        // Reserva el espacio mientras carga o si la imagen no esta disponible.
        Box(Modifier.height(node.height.dp).width(node.height.dp).background(context.colors.surfaceAlt, RoundedCornerShape(8.dp)))
    }
}

// Texto de una opcion: su etiqueta (optionLabels, traducida por el servidor) si existe; lo que se envia
// al guardar sigue siendo siempre el valor de options.
internal fun optionLabel(field: UiField, option: String): String {
    val labels = field.optionLabels ?: return option
    val index = field.options.indexOf(option)
    return labels.getOrNull(index)?.takeIf { it.isNotBlank() } ?: option
}

@Composable
internal fun ModuleMetric(node: UiMetric, colors: ModuleColors) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(node.label.uppercase(), color = colors.muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp)
        // UiMetric no tiene clave ni indicador "copiable" (el contrato vive en core): solo los valores cuya
        // etiqueta habla de un codigo (p. ej. "Mi codigo WiFi" / "My WiFi code") llevan boton Copiar, en
        // espanol o ingles; el resto es seleccionable.
        val isCode = node.value.isNotBlank() && node.label.let {
            it.contains("codigo", ignoreCase = true) || it.contains("c\u00f3digo", ignoreCase = true) || it.contains("code", ignoreCase = true)
        }
        if (isCode) {
            CopyableCode(
                label = "",
                code = node.value,
                codeColor = colors.text,
                codeStyle = TextStyle(fontSize = 28.sp, fontWeight = FontWeight.ExtraBold),
            )
        } else {
            SelectionContainer {
                Text(node.value, color = colors.text, fontSize = 28.sp, fontWeight = FontWeight.ExtraBold)
            }
        }
        if (node.caption.isNotBlank()) Text(node.caption, color = colors.tone(node.captionTone), fontSize = 12.sp)
    }
}

@Composable
internal fun ModuleBarChart(node: UiBarChart, colors: ModuleColors) {
    val max = node.points.maxOfOrNull { it.value }?.takeIf { it > 0 } ?: 1.0
    // Reserva espacio para el valor, la etiqueta y el relleno debajo de cada barra.
    val barArea = node.height.dp - 72.dp
    // Pocas barras ocupan todo el ancho; muchas se desplazan horizontalmente.
    val fill = node.points.size <= 14
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Bottom,
        modifier = Modifier
            .fillMaxWidth()
            .height(node.height.dp)
            .background(colors.surfaceAlt, RoundedCornerShape(14.dp))
            .border(1.dp, colors.border, RoundedCornerShape(14.dp))
            .then(if (fill) Modifier else Modifier.horizontalScroll(rememberScrollState()))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        node.points.forEach { point ->
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.Bottom),
                modifier = if (fill) Modifier.weight(1f) else Modifier.width(40.dp),
            ) {
                Box(
                    Modifier
                        .widthIn(max = 48.dp)
                        .fillMaxWidth()
                        .height(maxOf(4.dp, barArea * (point.value / max).toFloat()))
                        .background(colors.accent, RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
                )
                Text(formatValue(point.value), color = colors.muted, fontSize = 11.sp)
                Text(point.label, color = colors.muted, fontSize = 11.sp, maxLines = 1)
            }
        }
    }
}

@Composable
internal fun ModuleTable(node: UiTable, colors: ModuleColors) {
    var shown by remember(node.columns) { mutableIntStateOf(PageSize) }
    if (node.rows.isEmpty()) {
        Text(node.emptyText, color = colors.muted, fontSize = 13.sp)
        return
    }
    val cellWidth = 170.dp
    HorizontalScrollArea { Column {
        Row {
            node.columns.forEach { column ->
                Text(column.label.uppercase(), color = colors.muted, fontSize = 11.sp, letterSpacing = 1.sp, modifier = Modifier.width(cellWidth).padding(8.dp))
            }
        }
        node.rows.take(shown).forEach { row ->
            HorizontalDivider(color = colors.border, modifier = Modifier.width(cellWidth * node.columns.size))
            Row {
                node.columns.forEach { column ->
                    Text(row[column.key].orEmpty(), color = colors.text, fontSize = 13.sp, modifier = Modifier.width(cellWidth).padding(8.dp))
                }
            }
        }
    } }
    if (node.rows.size > shown) ShowMoreButton(node.rows.size - shown, colors) { shown += PageSize }
}

@Composable
internal fun ModuleButton(node: UiButton, context: ModuleRenderContext) {
    // Observacion de solo lectura («ver como»): los botones que escriben no se pintan.
    val session by SessionStore.session.collectAsState()
    if (viewAsBlocksAction(session, node.action)) return
    val colors = context.colors
    val enabled = node.enabled && !context.busy && node.action !is UiUnknownAction
    when (node.style) {
        "secondary" -> OutlinedButton(
            onClick = { context.onAction(node.action) },
            enabled = enabled,
            border = BorderStroke(1.dp, if (enabled) colors.accentText else colors.border),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.accentText, disabledContentColor = colors.muted),
        ) { Text(node.label) }
        else -> Button(
            onClick = { context.onAction(node.action) },
            enabled = enabled,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (node.style == "danger") colors.danger else colors.accent,
                contentColor = colors.onAccent,
                disabledContainerColor = colors.surfaceAlt,
                disabledContentColor = colors.muted,
            ),
        ) { Text(node.label, fontWeight = FontWeight.Bold) }
    }
}


@Composable
internal fun ModuleBadge(badge: UiBadge, colors: ModuleColors) {
    val tone = colors.tone(badge.tone)
    Text(
        badge.label,
        color = colors.text,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        modifier = Modifier
            .background(tone.copy(alpha = 0.18f), RoundedCornerShape(50))
            .border(1.dp, tone.copy(alpha = 0.5f), RoundedCornerShape(50))
            .padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

@Composable
internal fun ModuleBadges(badges: List<UiBadge>, colors: ModuleColors) {
    if (badges.isEmpty()) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        badges.forEach { ModuleBadge(it, colors) }
    }
}

// Tamano de pagina de las listas largas: se muestran 50 y "Ver mas" suma otros 50.
internal const val PageSize = 50

@Composable
internal fun ShowMoreButton(remaining: Int, colors: ModuleColors, onClick: () -> Unit) {
    TextButton(onClick = onClick) { Text(tr("Ver m\u00e1s ({0} restantes)", remaining), color = colors.accentText) }
}

@Composable
internal fun ModuleList(node: UiList, context: ModuleRenderContext) {
    val colors = context.colors
    var shown by remember { mutableIntStateOf(PageSize) }
    if (node.items.isEmpty()) {
        Text(node.emptyText, color = colors.muted, fontSize = 13.sp)
        return
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        node.items.take(shown).forEachIndexed { index, item ->
            if (index > 0) HorizontalDivider(color = colors.border)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .then(item.action?.let { action -> Modifier.clickable(enabled = !context.busy) { context.onAction(action) } } ?: Modifier)
                    .padding(vertical = 10.dp, horizontal = 4.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.weight(1f)) {
                    Text(item.title, color = colors.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    if (item.subtitle.isNotBlank()) Text(item.subtitle, color = colors.muted, fontSize = 12.sp, maxLines = 2)
                    item.translation?.takeIf { it.isNotBlank() && it != item.subtitle }?.let { Text(it, color = colors.muted, fontSize = 12.sp) }
                    ModuleBadges(item.badges, colors)
                }
                if (item.trailing.isNotBlank()) Text(item.trailing, color = colors.muted, fontSize = 12.sp)
            }
        }
        if (node.items.size > shown) ShowMoreButton(node.items.size - shown, colors) { shown += PageSize }
    }
}

@Composable
internal fun ModuleTimeline(node: UiTimeline, colors: ModuleColors) {
    var shown by remember { mutableIntStateOf(PageSize) }
    if (node.entries.isEmpty()) {
        Text(node.emptyText, color = colors.muted, fontSize = 13.sp)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
        node.entries.take(shown).forEach { entry ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.padding(top = 4.dp).size(10.dp).background(colors.tone(entry.tone), CircleShape))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.weight(1f)) {
                    Text(entry.title, color = colors.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    if (entry.body.isNotBlank()) Text(entry.body, color = colors.text, fontSize = 13.sp)
                    // Traduccion de la nota (la original no se reemplaza): debajo, en tono secundario.
                    val translation = entry.translation
                    if (!translation.isNullOrBlank() && translation != entry.body) {
                        Text(translation, color = colors.muted, fontSize = 13.sp)
                    }
                    if (entry.caption.isNotBlank()) Text(entry.caption, color = colors.muted, fontSize = 11.sp)
                }
            }
        }
        if (node.entries.size > shown) ShowMoreButton(node.entries.size - shown, colors) { shown += PageSize }
    }
}

private fun formatValue(value: Double): String =
    if (value == value.toLong().toDouble()) value.toLong().toString() else ((value * 10).toLong() / 10.0).toString()
