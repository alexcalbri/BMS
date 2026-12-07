package com.ideasdeveloper.bms.app.core.platform

import androidx.compose.ui.input.key.KeyEvent

// Verdadero si la tecla la envio el teclado en pantalla (Android lo marca con FLAG_SOFT_KEYBOARD); en los demas destinos es falso.
expect fun KeyEvent.isFromSoftKeyboard(): Boolean
