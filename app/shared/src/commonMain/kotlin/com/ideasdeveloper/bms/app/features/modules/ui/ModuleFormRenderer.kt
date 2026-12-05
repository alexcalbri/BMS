package com.ideasdeveloper.bms.app.features.modules.ui

import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.features.viewas.viewAsBlocksAction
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
internal fun ModuleForm(node: UiForm, context: ModuleRenderContext) {
    // Observacion de solo lectura («ver como»): un formulario que guarda se ve con su aviso, sin campos editables ni boton.
    // Un formulario con autoguardado y sin submit escribe por la peticion del autoguardado (en observacion no hay controlador): tambien es solo lectura.
    val readOnlyForm = (node.submit?.action ?: node.autosave?.save)?.let { viewAsBlocksAction(context.readOnlyObservation, it) } == true
    // Con guardado automatico no hay boton Guardar: un pie dice el estado. Sin controlador todo es como siempre.
    val autosave = context.autosave(node.id)
    // Valores que puso una sugerencia elegida en claves que no son campos (p. ej. el id del cliente).
    var chosenExtraKeys by remember(node.id) { mutableStateOf(emptySet<String>()) }
    val openSections = remember(node.id) { mutableStateMapOf<String, Boolean>().apply { node.openSections.forEach { put(it, true) } } }
    // Derivados de los valores del formulario: una tecla solo recompone el formulario si cambia la
    // visibilidad de algun campo (igualdad estructural: sin cambios se conserva la misma lista).
    val visible by remember(node, context.formValue) {
        derivedStateOf(structuralEqualityPolicy()) {
            node.fields.filter { field ->
                field.visibleWhen?.let { condition -> context.formValue(node.id, condition.key) in condition.values } ?: true
            }
        }
    }
    // Agrupa campos consecutivos de la misma seccion bajo un titulo; solo se rehace si cambia la visibilidad.
    val groups = remember(visible) {
        buildList<Pair<String, List<UiField>>> {
            var currentSection: String? = null
            var current = mutableListOf<UiField>()
            visible.forEach { field ->
                val previous = currentSection
                if (previous != null && previous != field.section) {
                    add(previous to current)
                    current = mutableListOf()
                }
                currentSection = field.section
                current += field
            }
            currentSection?.let { add(it to current) }
        }
    }
    val missing by remember(node, context.formValue) {
        derivedStateOf(structuralEqualityPolicy()) {
            visible.firstOrNull { field ->
                field.required && !field.readOnly && field.type != "password" && field.type != "boolean" && context.formValue(node.id, field.key).isBlank()
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
        // Aviso arriba, antes de los campos atenuados, para que se entienda por que no se pueden editar.
        if (readOnlyForm) Text(tr("Solo lectura: estás viendo como otro usuario."), color = context.colors.muted, fontSize = 12.sp)
        groups.forEach { (section, fields) ->
            // Con collapsibleSections cada seccion con nombre es un acordeon; empieza cerrado salvo las de openSections.
            val collapsible = node.collapsibleSections && section.isNotBlank()
            val open = !collapsible || openSections[section] == true
            if (section.isNotBlank()) {
                Text(
                    if (collapsible) "${if (open) "\u25BE" else "\u25B8"}  $section" else section,
                    color = context.colors.accentText, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 4.dp).then(
                        if (collapsible) Modifier.clickable { openSections[section] = !open }.padding(vertical = 4.dp) else Modifier,
                    ),
                )
                node.sectionNotes[section]?.takeIf { it.isNotBlank() }?.let { Text(it, color = context.colors.muted, fontSize = 12.sp) }
            }
            if (open) ResponsiveGrid(fields.size, node.minFieldWidth.dp, 12.dp) { index ->
                val field = fields[index]
                val suggest = field.suggest
                if (field.type == "files") {
                    FilesField(node, field, context, readOnlyForm)
                } else if (suggest != null && !field.readOnly && !readOnlyForm) {
                    SuggestingField(node, field, suggest, context, chosenExtraKeys, autosave) { chosenExtraKeys = it }
                } else {
                    ModuleField(
                        field, context.formValue(node.id, field.key), !context.busy && !readOnlyForm, context.colors,
                        onFocusLost = { autosave?.onFocusLost() },
                        error = autosave?.state?.errors?.get(field.key),
                    ) { value ->
                        context.setFormValue(node.id, field.key, value)
                    }
                }
            }
        }
        if (autosave != null) FormAutosaveFooter(node, autosave, context)
        // Con el autoguardado detenido (403, 404...) vuelve el boton para ver el estado del servidor.
        if (autosave == null || !autosave.active) node.submit?.let { submit ->
            val missingField = missing
            val submitButton = remember(submit, missingField == null) { submit.copy(enabled = submit.enabled && missingField == null) }
            ModuleButton(submitButton, context)
            missingField?.let { Text(tr("Completa: {0}", it.label), color = context.colors.muted, fontSize = 12.sp) }
        }
    }
}

/**
 * Campo con sugerencias del servidor: mientras se escribe pide coincidencias (con una pausa para no
 * consultar en cada tecla) y las muestra debajo. Elegir una llena el formulario con sus valores.
 */
@Composable
private fun SuggestingField(
    form: UiForm,
    field: UiField,
    suggest: UiSuggest,
    context: ModuleRenderContext,
    chosenExtraKeys: Set<String>,
    autosave: FormAutosaveController?,
    onChosenExtraKeys: (Set<String>) -> Unit,
) {
    // Con trigger (p. ej. "@") se sugiere solo para la palabra bajo el cursor; sin el, todo sigue igual.
    val trigger = suggest.trigger
    if (trigger != null) {
        TriggerSuggestingField(form, field, suggest, trigger, context, autosave)
        return
    }
    val colors = context.colors
    val value = context.formValue(form.id, field.key)
    var result by remember(form.id, field.key) { mutableStateOf(UiSuggestions()) }
    // Valor que dejo la ultima sugerencia elegida: no se vuelve a buscar hasta que el usuario lo cambie.
    var chosenValue by remember(form.id, field.key) { mutableStateOf<String?>(null) }
    // Solo se busca lo que el usuario escribe, no los valores iniciales del formulario.
    var typed by remember(form.id, field.key) { mutableStateOf(false) }

    LaunchedEffect(value, typed) {
        val query = value.trim()
        if (!typed || query.length < suggest.minLength || query == chosenValue) {
            result = UiSuggestions()
            return@LaunchedEffect
        }
        delay(350)
        val fieldKeys = form.fields.map { it.key }.toSet()
        val params = (fieldKeys + chosenExtraKeys).associateWith { context.formValue(form.id, it) } + mapOf("q" to query, "field" to field.key)
        result = context.suggest(suggest.route, params)
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        ModuleField(
            field, value, !context.busy, colors,
            onFocusLost = { autosave?.onFocusLost() },
            error = autosave?.state?.errors?.get(field.key),
        ) { input ->
            typed = true
            if (chosenExtraKeys.isNotEmpty() && input != chosenValue) {
                // El usuario cambio lo que eligio: deja de apuntar al registro sugerido.
                chosenExtraKeys.forEach { context.setFormValue(form.id, it, "") }
                onChosenExtraKeys(emptySet())
            }
            context.setFormValue(form.id, field.key, input)
        }
        if (result.items.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surfaceAlt, RoundedCornerShape(10.dp))
                    .border(1.dp, colors.border, RoundedCornerShape(10.dp))
                    .padding(vertical = 4.dp),
            ) {
                if (result.heading.isNotBlank()) {
                    Text(result.heading, color = colors.muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                }
                result.items.forEach { item ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !context.busy) {
                                val fieldKeys = form.fields.map { it.key }.toSet()
                                item.values.forEach { (key, itemValue) -> context.setFormValue(form.id, key, itemValue) }
                                onChosenExtraKeys(item.values.keys - fieldKeys)
                                chosenValue = (item.values[field.key] ?: value).trim()
                                result = UiSuggestions()
                            }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(item.title, color = colors.text, fontWeight = FontWeight.SemiBold)
                        if (item.subtitle.isNotBlank()) Text(item.subtitle, color = colors.muted, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

// Largo maximo de la palabra que sigue al trigger; los nombres pueden llevar espacios, no saltos de linea.
private const val MaxTriggerToken = 40

/** Mencion en curso: donde empieza el trigger en el texto y lo escrito despues de el hasta el cursor. */
class TriggerToken(val start: Int, val query: String)

/**
 * Busca el ultimo [trigger] antes del cursor que empieza una palabra (al inicio o tras un espacio) y cuya
 * consulta no tiene saltos de linea ni pasa de 40 caracteres. Devuelve null si el cursor no esta en una.
 */
fun findTriggerToken(text: String, cursor: Int, trigger: String): TriggerToken? {
    if (trigger.isEmpty() || cursor < 0 || cursor > text.length) return null
    var i = cursor - trigger.length
    while (i >= 0) {
        if (cursor - i - trigger.length > MaxTriggerToken) return null
        if (text.startsWith(trigger, i) && (i == 0 || text[i - 1].isWhitespace())) {
            val query = text.substring(i + trigger.length, cursor)
            return if ('\n' in query) null else TriggerToken(i, query)
        }
        // Un salto de linea entre el cursor y el trigger corta la busqueda.
        if (text[i] == '\n') return null
        i--
    }
    return null
}

/**
 * Campo (texto o textarea) con sugerencias por trigger: la lista aparece bajo el campo para la palabra que
 * se escribe tras el trigger; elegir una reemplaza "@palabra" por "@" + values["insert"] (o titulo) + espacio.
 * Teclado: flechas, Enter/Tab para elegir y Escape para cerrar; tambien se elige con clic o toque.
 */
@Composable
private fun TriggerSuggestingField(
    form: UiForm,
    field: UiField,
    suggest: UiSuggest,
    trigger: String,
    context: ModuleRenderContext,
    autosave: FormAutosaveController?,
) {
    val colors = context.colors
    val value = context.formValue(form.id, field.key)
    // El TextFieldValue local manda (conserva el cursor); solo se resincroniza si el valor cambio por fuera
    // (p. ej. se limpio tras enviar), es decir, si no es el ultimo texto que escribio este campo.
    var state by remember(form.id, field.key) { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    var lastWritten by remember(form.id, field.key) { mutableStateOf<String?>(null) }
    val external = value != state.text && value != lastWritten
    val current = if (external) TextFieldValue(value, TextRange(value.length)) else state
    SideEffect {
        if (external) {
            state = current
            lastWritten = value
        }
    }
    var result by remember(form.id, field.key) { mutableStateOf(UiSuggestions()) }
    // Consulta a la que pertenece el resultado: una lista de otra palabra nunca se muestra ni se inserta.
    var resultFor by remember(form.id, field.key) { mutableStateOf<String?>(null) }
    var dismissed by remember(form.id, field.key) { mutableStateOf(false) }
    var selectedIndex by remember(form.id, field.key) { mutableIntStateOf(0) }
    // Solo se busca lo que el usuario escribe, no los valores iniciales.
    var typed by remember(form.id, field.key) { mutableStateOf(false) }
    val token = if (typed && current.selection.collapsed) findTriggerToken(current.text, current.selection.end, trigger) else null
    val tokenStart = token?.start
    val tokenQuery = token?.query

    LaunchedEffect(tokenStart, tokenQuery) {
        result = UiSuggestions()
        resultFor = null
        if (tokenQuery == null) return@LaunchedEffect
        // Al cambiar la palabra se cancela la consulta anterior; la pausa evita consultar en cada tecla.
        delay(250)
        // Solo q y field: las notas largas no deben viajar en la URL de un GET.
        val found = context.suggest(suggest.route, mapOf("q" to tokenQuery, "field" to field.key))
        result = found
        resultFor = tokenQuery
        selectedIndex = 0
    }

    val items = if (token != null && !dismissed && resultFor == tokenQuery) result.items else emptyList()

    fun choose(item: UiSuggestion) {
        val start = token?.start ?: return
        val insert = trigger + (item.values["insert"] ?: item.title) + " "
        val text = current.text.substring(0, start) + insert + current.text.substring(current.selection.end)
        state = TextFieldValue(text, TextRange(start + insert.length))
        lastWritten = text
        context.setFormValue(form.id, field.key, text)
        result = UiSuggestions()
        resultFor = null
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        ModuleField(
            field, value, !context.busy, colors,
            onFocusLost = { autosave?.onFocusLost() },
            error = autosave?.state?.errors?.get(field.key),
            textState = current,
            onTextState = { input ->
                typed = true
                if (input.text != current.text) dismissed = false
                state = input
                lastWritten = input.text
                context.setFormValue(form.id, field.key, input.text)
            },
            fieldModifier = Modifier.onPreviewKeyEvent { event ->
                if (items.isEmpty()) return@onPreviewKeyEvent false
                val handled = event.key == Key.DirectionDown || event.key == Key.DirectionUp || event.key == Key.Enter ||
                    event.key == Key.NumPadEnter || event.key == Key.Tab || event.key == Key.Escape
                if (!handled) return@onPreviewKeyEvent false
                if (event.type == KeyEventType.KeyDown) {
                    when (event.key) {
                        Key.DirectionDown -> selectedIndex = (selectedIndex + 1) % items.size
                        Key.DirectionUp -> selectedIndex = (selectedIndex - 1 + items.size) % items.size
                        Key.Escape -> dismissed = true
                        else -> choose(items[selectedIndex.coerceIn(0, items.lastIndex)])
                    }
                }
                true
            },
        ) { input -> context.setFormValue(form.id, field.key, input) }
        if (items.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surfaceAlt, RoundedCornerShape(10.dp))
                    .border(1.dp, colors.border, RoundedCornerShape(10.dp))
                    .padding(vertical = 4.dp),
            ) {
                items.forEachIndexed { index, item ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (index == selectedIndex) colors.accent.copy(alpha = 0.16f) else Color.Transparent)
                            .clickable(enabled = !context.busy) { choose(item) }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(item.title, color = colors.text, fontWeight = FontWeight.SemiBold)
                        if (item.subtitle.isNotBlank()) Text(item.subtitle, color = colors.muted, fontSize = 12.sp)
                    }
                }
                TextButton(onClick = { dismissed = true }) { Text(tr("Cerrar"), color = colors.accentText, fontSize = 12.sp) }
            }
        }
    }
}
