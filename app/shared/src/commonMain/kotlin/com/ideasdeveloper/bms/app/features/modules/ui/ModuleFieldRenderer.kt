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
import androidx.compose.material3.TextFieldColors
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
import androidx.compose.ui.focus.onFocusChanged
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
 * Adjuntos de un campo "files": lista los archivos agrupados por carpeta, los descarga y sube los que
 * el usuario elige (archivos sueltos o carpetas completas). El valor del campo es la lista de referencias.
 */
@Composable
internal fun FilesField(form: UiForm, field: UiField, context: ModuleRenderContext, readOnlyForm: Boolean = false) {
    val colors = context.colors
    val files = field.files
    val scope = rememberCoroutineScope()
    var status by remember(form.id, field.key) { mutableStateOf<String?>(null) }
    var uploading by remember(form.id, field.key) { mutableStateOf(false) }
    val rawValue = context.formValue(form.id, field.key)
    val current = remember(rawValue) { UiFieldValues.files(rawValue) }
    val folders = remember(current) { current.groupBy { it.path }.entries.sortedBy { it.key }.map { it.key to it.value } }
    val editable = !field.readOnly && files != null && !readOnlyForm
    val maxBytes = files?.maxFileBytes ?: 0L

    fun setFiles(next: List<UiFileRef>) = context.setFormValue(form.id, field.key, UiFieldValues.files(next))

    val picker = rememberFilePicker(maxBytes) { picked ->
        if (files == null) return@rememberFilePicker
        scope.launch {
            uploading = true
            val problems = mutableListOf<String>()
            var added = 0
            picked.forEachIndexed { index, file ->
                status = tr("Subiendo {0} de {1}: {2}", index + 1, picked.size, file.name)
                if (file.bytes == null) {
                    problems += tr("{0} supera {1}", file.name, formatBytes(maxBytes))
                    return@forEachIndexed
                }
                try {
                    val ref = context.uploadFile(files.upload, file)
                    // Se agrega uno por uno para que un error no pierda los que ya subieron.
                    setFiles(UiFieldValues.files(context.formValue(form.id, field.key)) + ref)
                    added++
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Throwable) {
                    problems += exception.message ?: tr("No se pudo subir {0}", file.name)
                }
            }
            uploading = false
            status = buildString {
                if (added > 0) append(if (added == 1) tr("{0} archivo listo; se guardan al guardar el formulario.", added) else tr("{0} archivos listos; se guardan al guardar el formulario.", added))
                if (problems.isNotEmpty()) {
                    if (isNotEmpty()) append(" ")
                    append(tr("No se adjuntaron: ")).append(problems.take(5).joinToString("; "))
                    if (problems.size > 5) append(tr(" y {0} más", problems.size - 5))
                    append(".")
                }
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        Text(field.label + if (field.required && editable) " *" else "", color = colors.muted, fontSize = 12.sp)
        Column(
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.surfaceAlt, RoundedCornerShape(10.dp))
                .border(1.dp, colors.border, RoundedCornerShape(10.dp))
                .padding(10.dp),
        ) {
            if (current.isEmpty()) Text(tr("Sin archivos."), color = colors.muted, fontSize = 13.sp)
            folders.forEach { (folder, items) ->
                if (folder.isNotBlank()) {
                    Text(tr("Carpeta: {0}", folder), color = colors.accentText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
                }
                items.forEach { file ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(file.name, color = colors.text, fontSize = 14.sp)
                            if (file.size > 0) Text(formatBytes(file.size), color = colors.muted, fontSize = 11.sp)
                        }
                        if (files != null) {
                            Text(
                                tr("Descargar"),
                                color = colors.accentText,
                                fontSize = 13.sp,
                                modifier = Modifier.clickable(enabled = !uploading) {
                                    scope.launch { status = context.downloadFile(files.download, file) }
                                }.padding(4.dp),
                            )
                        }
                        if (editable) {
                            Text(
                                tr("Quitar"),
                                color = colors.danger,
                                fontSize = 13.sp,
                                modifier = Modifier.clickable(enabled = !uploading && !context.busy) {
                                    setFiles(current.filter { it.id != file.id })
                                    status = tr("{0} se quita al guardar el formulario.", file.name)
                                }.padding(4.dp),
                            )
                        }
                    }
                }
            }
        }
        if (editable) {
            if (picker.supported) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val enabled = !uploading && !context.busy
                    OutlinedButton(onClick = { picker.pickFiles() }, enabled = enabled, border = BorderStroke(1.dp, if (enabled) colors.accentText else colors.border)) {
                        Text(tr("Adjuntar archivos"), color = if (enabled) colors.accentText else colors.muted)
                    }
                    if (files?.folders == true && picker.supportsFolders) {
                        OutlinedButton(onClick = { picker.pickFolder() }, enabled = enabled, border = BorderStroke(1.dp, if (enabled) colors.accentText else colors.border)) {
                            Text(tr("Adjuntar carpeta"), color = if (enabled) colors.accentText else colors.muted)
                        }
                    }
                }
            } else {
                Text(tr("En este dispositivo aún no se pueden adjuntar archivos; hazlo desde la app de escritorio, web o Android."), color = colors.muted, fontSize = 12.sp)
            }
        }
        if (uploading) Text(tr("Espera a que terminen de subir antes de guardar."), color = colors.warning, fontSize = 12.sp)
        status?.let { Text(it, color = colors.muted, fontSize = 12.sp) }
        if (field.help.isNotBlank()) Text(field.help, color = colors.muted, fontSize = 12.sp)
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 -> "${(bytes * 10 / (1024 * 1024)) / 10.0} MB"
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

// Atenuacion de lo deshabilitado, la misma del resto de la app (0.38).
private const val DisabledAlpha = 0.38f

private fun Color.dimmed(enabled: Boolean): Color = if (enabled) this else copy(alpha = DisabledAlpha)

// Colores de los campos de texto y de fecha: con enabled = false (observacion de solo lectura, guardando) se ven atenuados con el tema.
@Composable
private fun moduleTextFieldColors(colors: ModuleColors): TextFieldColors = OutlinedTextFieldDefaults.colors(
    focusedTextColor = colors.text,
    unfocusedTextColor = colors.text,
    disabledTextColor = colors.text.copy(alpha = DisabledAlpha),
    focusedBorderColor = colors.accentText,
    unfocusedBorderColor = colors.fieldBorder,
    disabledBorderColor = colors.fieldBorder.copy(alpha = DisabledAlpha),
    focusedLabelColor = colors.accentText,
    unfocusedLabelColor = colors.muted,
    disabledLabelColor = colors.muted.copy(alpha = DisabledAlpha),
    cursorColor = colors.accentText,
    focusedPlaceholderColor = colors.muted,
    unfocusedPlaceholderColor = colors.muted,
    disabledPlaceholderColor = colors.muted.copy(alpha = DisabledAlpha),
    disabledContainerColor = colors.surfaceAlt.copy(alpha = 0.5f),
)

@Composable
internal fun ModuleField(
    field: UiField,
    value: String,
    enabled: Boolean,
    colors: ModuleColors,
    // Con textState el campo de texto usa TextFieldValue (cursor conocido), p. ej. para sugerencias por trigger.
    textState: TextFieldValue? = null,
    onTextState: ((TextFieldValue) -> Unit)? = null,
    fieldModifier: Modifier = Modifier,
    // Guardado automatico: el campo de texto perdio el foco / mensaje de validacion del servidor para este campo.
    onFocusLost: () -> Unit = {},
    error: String? = null,
    onChange: (String) -> Unit,
) {
    val label = field.label + if (field.required && !field.readOnly) " *" else ""
    val focusWatcher = rememberFocusLostWatcher(onFocusLost)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
        when {
            field.readOnly -> {
                val display = if (field.multiple) UiFieldValues.options(value).joinToString(", ") { optionLabel(field, it) } else optionLabel(field, value)
                if (field.multiple || display.isBlank()) {
                    Text(field.label, color = colors.muted, fontSize = 12.sp)
                    Text(
                        display.ifBlank { "-" },
                        color = colors.text,
                        modifier = Modifier.fillMaxWidth().background(colors.surfaceAlt, RoundedCornerShape(10.dp)).padding(12.dp),
                    )
                } else {
                    // Valor de solo lectura (token, codigo, enlace...): seleccionable y con boton de copiar.
                    CopyableCode(
                        label = field.label,
                        code = display,
                        labelColor = colors.muted,
                        codeColor = colors.text,
                        modifier = Modifier.fillMaxWidth().background(colors.surfaceAlt, RoundedCornerShape(10.dp)).padding(12.dp),
                    )
                }
            }
            field.type == "boolean" -> Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = value == "true",
                    onCheckedChange = { onChange(it.toString()) },
                    enabled = enabled,
                    colors = CheckboxDefaults.colors(checkedColor = colors.accent, uncheckedColor = colors.muted, disabledCheckedColor = colors.accent.copy(alpha = DisabledAlpha), disabledUncheckedColor = colors.muted.copy(alpha = DisabledAlpha)),
                )
                Text(label, color = colors.text.dimmed(enabled))
            }
            field.type == "select" -> {
                Text(label, color = colors.muted, fontSize = 12.sp)
                field.options.forEach { option ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = value == option,
                            onClick = { onChange(option) },
                            enabled = enabled,
                            colors = RadioButtonDefaults.colors(selectedColor = colors.accent, unselectedColor = colors.muted, disabledSelectedColor = colors.accent.copy(alpha = DisabledAlpha), disabledUnselectedColor = colors.muted.copy(alpha = DisabledAlpha)),
                        )
                        Text(optionLabel(field, option), color = colors.text.dimmed(enabled))
                    }
                }
            }
            field.type == "dropdown" && field.multiple -> {
                var expanded by remember { mutableStateOf(false) }
                val chosen = UiFieldValues.options(value)
                // Opciones que ya tenia el registro aunque el modulo las haya quitado, para poder desmarcarlas.
                val options = field.options + chosen.filter { it !in field.options }
                Text(label, color = colors.muted, fontSize = 12.sp)
                Box {
                    OutlinedButton(
                        onClick = { expanded = true },
                        enabled = enabled && options.isNotEmpty(),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, colors.border.dimmed(enabled)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            chosen.joinToString(", ") { optionLabel(field, it) }.ifBlank { field.placeholder.ifBlank { tr("Selecciona una o varias opciones") } },
                            color = (if (chosen.isEmpty()) colors.muted else colors.text).dimmed(enabled),
                            modifier = Modifier.weight(1f),
                        )
                        Text("v", color = colors.muted)
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        options.forEach { option ->
                            DropdownMenuItem(
                                text = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(
                                            checked = option in chosen,
                                            onCheckedChange = null,
                                            colors = CheckboxDefaults.colors(checkedColor = colors.accent, uncheckedColor = colors.muted),
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(optionLabel(field, option))
                                    }
                                },
                                // El menu sigue abierto para marcar varias; se cierra tocando fuera.
                                onClick = {
                                    val next = if (option in chosen) chosen - option else options.filter { it in chosen || it == option }
                                    onChange(UiFieldValues.options(next))
                                },
                            )
                        }
                    }
                }
            }
            field.type == "dropdown" -> {
                var expanded by remember { mutableStateOf(false) }
                Text(label, color = colors.muted, fontSize = 12.sp)
                Box {
                    OutlinedButton(
                        onClick = { expanded = true },
                        enabled = enabled && field.options.isNotEmpty(),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, colors.border.dimmed(enabled)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            if (value.isBlank()) field.placeholder.ifBlank { tr("Selecciona una opción") } else optionLabel(field, value),
                            color = (if (value.isBlank()) colors.muted else colors.text).dimmed(enabled),
                            modifier = Modifier.weight(1f),
                        )
                        Text("v", color = colors.muted)
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        field.options.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(optionLabel(field, option)) },
                                onClick = {
                                    expanded = false
                                    onChange(option)
                                },
                            )
                        }
                    }
                }
            }
            field.type == "date" || field.type == "datetime" -> DateFieldPicker(
                value = value,
                onValueChange = onChange,
                label = label,
                withTime = field.type == "datetime",
                enabled = enabled,
                placeholder = field.placeholder.ifBlank { if (field.type == "datetime") tr("AAAA-MM-DDTHH:mm") else tr("AAAA-MM-DD") },
                textFieldColors = moduleTextFieldColors(colors),
                modifier = Modifier.fillMaxWidth(),
            )
            else -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val fieldLabel: @Composable () -> Unit = { Text(label) }
                val fieldPlaceholder: (@Composable () -> Unit)? = when {
                    field.placeholder.isNotBlank() -> ({ Text(field.placeholder) })
                    field.type == "color" -> ({ Text("#RRGGBB") })
                    else -> null
                }
                val keyboard = KeyboardOptions(
                    keyboardType = when (field.type) {
                        "number" -> KeyboardType.Number
                        "email" -> KeyboardType.Email
                        "phone" -> KeyboardType.Phone
                        "url" -> KeyboardType.Uri
                        "password" -> KeyboardType.Password
                        else -> KeyboardType.Text
                    }
                )
                val textColors = moduleTextFieldColors(colors)
                val transformation = if (field.type == "password") PasswordVisualTransformation() else VisualTransformation.None
                if (textState != null && onTextState != null) {
                    OutlinedTextField(
                        value = textState,
                        onValueChange = onTextState,
                        label = fieldLabel,
                        placeholder = fieldPlaceholder,
                        enabled = enabled,
                        singleLine = field.type != "textarea",
                        minLines = if (field.type == "textarea") 3 else 1,
                        visualTransformation = transformation,
                        keyboardOptions = keyboard,
                        colors = textColors,
                        isError = error != null,
                        modifier = Modifier.weight(1f).then(fieldModifier).then(focusWatcher),
                    )
                } else {
                    OutlinedTextField(
                        value = value,
                        onValueChange = { input -> onChange(if (field.type == "number") input.filter { it.isDigit() || it == '-' } else input) },
                        label = fieldLabel,
                        placeholder = fieldPlaceholder,
                        enabled = enabled,
                        singleLine = field.type != "textarea",
                        minLines = if (field.type == "textarea") 3 else 1,
                        visualTransformation = transformation,
                        keyboardOptions = keyboard,
                        colors = textColors,
                        isError = error != null,
                        modifier = Modifier.weight(1f).then(focusWatcher),
                    )
                }
                if (field.type == "color") {
                    Box(
                        Modifier
                            .size(36.dp)
                            .background(value.toComposeColor(Color.Transparent), RoundedCornerShape(8.dp))
                            .border(1.dp, colors.border, RoundedCornerShape(8.dp))
                    )
                }
            }
        }
        if (error != null) Text(error, color = colors.danger, fontSize = 12.sp)
        if (field.help.isNotBlank()) Text(field.help, color = colors.muted, fontSize = 12.sp)
    }
}

// Modificador que avisa cuando el campo pierde el foco despues de haberlo tenido (no al dibujarse sin foco).
@Composable
private fun rememberFocusLostWatcher(onFocusLost: () -> Unit): Modifier {
    var hadFocus by remember { mutableStateOf(false) }
    val latest by rememberUpdatedState(onFocusLost)
    return Modifier.onFocusChanged { focus ->
        if (focus.isFocused) {
            hadFocus = true
        } else if (hadFocus) {
            hadFocus = false
            latest()
        }
    }
}
