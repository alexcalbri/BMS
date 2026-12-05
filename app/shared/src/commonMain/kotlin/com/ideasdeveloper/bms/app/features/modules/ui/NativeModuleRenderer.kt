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
import com.ideasdeveloper.bms.ui.UiGroupedTable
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

// Colores resueltos de una pantalla; lo que el modulo no define usa el tema claro de la app.
data class ModuleColors(
    val background: Color,
    val surface: Color,
    val surfaceAlt: Color,
    val border: Color,
    val text: Color,
    val muted: Color,
    val accent: Color,
    // Acento apto para texto y bordes sobre superficies (4.5:1); el acento puro queda para rellenos.
    val accentText: Color,
    val fieldBorder: Color,
    val onAccent: Color,
    val success: Color,
    val warning: Color,
    val danger: Color,
) {
    fun tone(tone: String?): Color = when (tone) {
        UiTone.Success -> success
        UiTone.Warning -> warning
        UiTone.Danger -> danger
        UiTone.Info -> accentText
        else -> muted
    }

    companion object {
        // Las piezas de los modulos siempre usan el tema de la app; UiScreen.theme se ignora.
        fun from(app: AppColors) = ModuleColors(
            background = app.background,
            surface = app.surface,
            surfaceAlt = app.surfaceAlt,
            border = app.border,
            text = app.text,
            muted = app.muted,
            accent = app.accent,
            accentText = app.accentText,
            fieldBorder = app.fieldBorder,
            onAccent = app.onAccent,
            success = app.success,
            warning = app.warning,
            danger = app.danger,
        )
    }
}

// Lo que las piezas necesitan del host: colores, valores de formularios y ejecucion de acciones.
class ModuleRenderContext(
    val colors: ModuleColors,
    val busy: Boolean,
    val formValue: (formId: String, key: String) -> String,
    val setFormValue: (formId: String, key: String, value: String) -> Unit,
    val onAction: (UiAction) -> Unit,
    // Carga imagenes de piezas UiImage; null si no se pudo.
    val loadImage: suspend (url: String) -> ImageBitmap? = { null },
    // Pide sugerencias de un campo UiField.suggest; sin host que las soporte no hay sugerencias.
    val suggest: suspend (route: String, params: Map<String, String>) -> UiSuggestions = { _, _ -> UiSuggestions() },
    // Sube un archivo de un campo "files" y devuelve su referencia; lanza ModuleException si falla.
    val uploadFile: suspend (route: String, file: PickedFile) -> UiFileRef = { _, _ -> throw ModuleException(tr("Este host no puede subir archivos.")) },
    // Descarga y guarda un adjunto; devuelve el mensaje para el usuario.
    val downloadFile: suspend (route: String, file: UiFileRef) -> String = { _, _ -> tr("Este host no puede descargar archivos.") },
    // Guarda el orden de columnas y grupos de una tabla agrupada (UiGroupedTable.prefsId) y recarga la pantalla; devuelve el
    // mensaje de error o null si se guardo. Las listas vacias vuelven al orden por defecto.
    val saveTablePrefs: suspend (prefsId: String, columns: List<String>, groups: List<String>) -> String? =
        { _, _, _ -> tr("Este host no puede guardar el orden de la tabla.") },
    // Controlador del guardado automatico del formulario (UiForm.autosave); null = sin autoguardado: el formulario es como siempre.
    val autosave: (formId: String) -> FormAutosaveController? = { null },
    // «Ver como»: observacion de solo lectura. La calcula el host una vez (no cada boton o formulario) y viewAsBlocksAction la usa.
    val readOnlyObservation: Boolean = false,
)

@Composable
fun ModuleNode(node: UiNode, context: ModuleRenderContext) {
    when (node) {
        is UiText -> ModuleText(node, context.colors)
        is UiColumn -> Column(verticalArrangement = Arrangement.spacedBy(node.spacing.dp), modifier = Modifier.fillMaxWidth()) {
            ModuleChildren(node.children, node.spacing.dp, context)
        }
        is UiRow -> ModuleRow(node, context)
        is UiGrid -> ResponsiveGrid(node.children.size, node.minItemWidth.dp, node.spacing.dp) { index -> ModuleNode(node.children[index], context) }
        is UiCard -> ModuleCard(node, context)
        is UiMetric -> ModuleMetric(node, context.colors)
        is UiStatus -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(10.dp).background(context.colors.tone(node.tone), CircleShape))
            Text(node.label, color = context.colors.muted, fontSize = 13.sp)
        }
        is UiBarChart -> ModuleBarChart(node, context.colors)
        is UiTable -> ModuleTable(node, context.colors)
        is UiButton -> ModuleButton(node, context)
        is UiForm -> ModuleForm(node, context)
        is UiImage -> ModuleImage(node, context)
        is UiDivider -> HorizontalDivider(color = context.colors.border)
        is UiSpacer -> Spacer(Modifier.height(node.size.dp))
        is UiBoard -> ModuleBoard(node, context)
        is UiGroupedTable -> ModuleGroupedTable(node, context)
        is UiList -> ModuleList(node, context)
        is UiTimeline -> ModuleTimeline(node, context.colors)
        // Piezas de un servidor mas nuevo: se omiten para no romper la pantalla.
        else -> Unit
    }
}

// Tarjetas que pueden ir lado a lado: sin tablas, tableros, formularios ni graficos dentro.
private fun isFlowCard(node: UiNode): Boolean =
    node is UiCard && node.children.none { it.isWideNode() } && node.actions.none { it.isWideNode() }

private fun UiNode.isWideNode(): Boolean = when (this) {
    is UiTable, is UiBoard, is UiGroupedTable, is UiForm, is UiBarChart, is UiTimeline, is UiGrid, is UiImage -> true
    is UiCard -> children.any { it.isWideNode() }
    is UiColumn -> children.any { it.isWideNode() }
    is UiRow -> children.any { it.isWideNode() }
    else -> false
}

// Agrupa tarjetas consecutivas (se conserva el orden); el resto de nodos queda solo en su grupo.
private fun groupFlowCards(children: List<UiNode>): List<List<UiNode>> {
    val groups = ArrayList<MutableList<UiNode>>()
    var lastWasCard = false
    children.forEach { child ->
        val card = isFlowCard(child)
        if (card && lastWasCard) groups.last().add(child) else groups.add(mutableListOf(child))
        lastWasCard = card
    }
    return groups
}

/**
 * Hijos de una columna. En compacto se apilan como siempre; en ventanas medianas y amplias las
 * tarjetas consecutivas se acomodan en una cuadricula si caben dos o mas columnas.
 */
@Composable
private fun ModuleChildren(children: List<UiNode>, spacing: Dp, context: ModuleRenderContext) {
    // El bloque de filtros de una lista va en un contenedor plegable.
    val filters = remember(children) { filterBlocks(children) }
    if (!AdaptiveLayout.roomy) {
        children.forEach { ModuleNodeOrFilters(it, filters, context) }
        return
    }
    val groups = remember(children) { groupFlowCards(children) }
    groups.forEach { group ->
        if (group.size == 1) ModuleNodeOrFilters(group[0], filters, context)
        else AdaptiveGrid(modifier = Modifier.fillMaxWidth(), minItemWidth = 360.dp, gap = spacing, equalHeight = false) {
            group.forEach { ModuleNode(it, context) }
        }
    }
}

@Composable
fun ModuleNoticeBanner(notice: UiNotice, colors: ModuleColors) {
    val tone = colors.tone(notice.tone)
    Text(
        notice.text,
        color = colors.text,
        modifier = Modifier
            .fillMaxWidth()
            .background(tone.copy(alpha = 0.16f), RoundedCornerShape(12.dp))
            .border(1.dp, tone.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
            .padding(12.dp),
    )
}

@Composable
private fun ModuleText(node: UiText, colors: ModuleColors) {
    val color = node.tone?.let { colors.tone(it) }
    when (node.style) {
        UiTextStyle.Title -> Text(node.text, color = color ?: colors.text, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold)
        UiTextStyle.Subtitle -> Text(node.text, color = color ?: colors.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        UiTextStyle.Caption -> Text(node.text.uppercase(), color = color ?: colors.muted, fontSize = 12.sp, letterSpacing = 1.sp)
        else -> Text(node.text, color = color ?: colors.text, fontSize = 14.sp)
    }
}

@Composable
private fun ModuleRow(node: UiRow, context: ModuleRenderContext) {
    if (node.fill) {
        Row(horizontalArrangement = Arrangement.spacedBy(node.spacing.dp), modifier = Modifier.fillMaxWidth()) {
            node.children.forEach { child -> Box(Modifier.weight(1f)) { ModuleNode(child, context) } }
        }
    } else {
        // FlowRow pasa los elementos a la siguiente linea en pantallas angostas.
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(node.spacing.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            node.children.forEach { ModuleNode(it, context) }
        }
    }
}

// Tantas columnas como quepan con al menos minItemWidth; en telefono queda una sola.
@Composable
fun ResponsiveGrid(count: Int, minItemWidth: Dp, spacing: Dp, item: @Composable (Int) -> Unit) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val columns = ((maxWidth + spacing) / (minItemWidth + spacing)).toInt().coerceIn(1, maxOf(1, count))
        Column(verticalArrangement = Arrangement.spacedBy(spacing)) {
            (0 until count).chunked(columns).forEach { rowIndexes ->
                Row(horizontalArrangement = Arrangement.spacedBy(spacing), modifier = Modifier.fillMaxWidth()) {
                    rowIndexes.forEach { index -> Box(Modifier.weight(1f)) { item(index) } }
                    repeat(columns - rowIndexes.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}
