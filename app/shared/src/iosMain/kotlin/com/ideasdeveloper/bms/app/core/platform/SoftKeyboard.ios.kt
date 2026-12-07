package com.ideasdeveloper.bms.app.core.platform

import androidx.compose.ui.input.key.KeyEvent

actual fun KeyEvent.isFromSoftKeyboard(): Boolean = false
