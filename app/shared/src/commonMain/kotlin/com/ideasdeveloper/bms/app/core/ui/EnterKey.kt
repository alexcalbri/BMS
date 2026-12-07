package com.ideasdeveloper.bms.app.core.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import com.ideasdeveloper.bms.app.core.platform.isFromSoftKeyboard

// Enter de la fila principal o del teclado numerico.
internal fun KeyEvent.isEnterKey(): Boolean = key == Key.Enter || key == Key.NumPadEnter

// Campo de varias lineas con teclado fisico (escritorio, web y tabletas con teclado): Enter envia; Ctrl, Shift, Alt o Meta + Enter
// piden un salto de linea. Con `composing` (IME en composicion) no hace nada y deja la tecla al teclado; el Enter del teclado
// en pantalla (algunos lo mandan como evento de tecla) tambien se deja pasar: en movil Enter sigue haciendo salto de linea. Solo actua en KeyDown.
internal fun Modifier.sendOnEnter(
    canSend: Boolean,
    composing: Boolean,
    onSend: () -> Unit,
    onNewLine: () -> Unit,
): Modifier = onPreviewKeyEvent { event ->
    if (!event.isEnterKey() || event.type != KeyEventType.KeyDown || composing || event.isFromSoftKeyboard()) {
        false
    } else if (event.isCtrlPressed || event.isShiftPressed || event.isAltPressed || event.isMetaPressed) {
        onNewLine()
        true
    } else {
        // Con el boton deshabilitado (vacio, cargando o respuesta en curso) Enter no envia ni mete un salto suelto.
        if (canSend) onSend()
        true
    }
}
