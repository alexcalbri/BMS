package com.ideasdeveloper.bms.app.features.modules.ui

import androidx.compose.ui.graphics.Color
import com.ideasdeveloper.bms.app.core.theme.readableOver
import com.ideasdeveloper.bms.ui.UiLabelColor

// Color con nombre del servidor (UiLabelColor) ya traducido: relleno y el color del texto que se lee bien encima.
internal class LabelColor(val fill: Color, val on: Color)

private fun label(rgb: Long): LabelColor {
    val fill = Color(0xFF000000 or rgb)
    // Negro o blanco, el que mas contraste da sobre el relleno (siempre >= 4.5:1 sobre un solo fondo).
    return LabelColor(fill, readableOver(listOf(fill)))
}

private val LightLabels: Map<String, LabelColor> = mapOf(
    UiLabelColor.Gray to label(0xA1A6B3),
    UiLabelColor.Blue to label(0x579BFC),
    UiLabelColor.Navy to label(0x225091),
    UiLabelColor.Purple to label(0xA25DDC),
    UiLabelColor.Pink to label(0xFF7EB6),
    UiLabelColor.Red to label(0xDF2F4A),
    UiLabelColor.Orange to label(0xFDAB3D),
    UiLabelColor.Yellow to label(0xFFCB00),
    UiLabelColor.Lime to label(0x9CD326),
    UiLabelColor.Green to label(0x00C875),
    UiLabelColor.Teal to label(0x4ECCC6),
    UiLabelColor.Brown to label(0x7F5347),
)

// En oscuro los rellenos bajan un punto de luminosidad para no deslumbrar sobre el fondo oscuro.
private val DarkLabels: Map<String, LabelColor> = mapOf(
    UiLabelColor.Gray to label(0x8A8FA0),
    UiLabelColor.Blue to label(0x4A86DB),
    UiLabelColor.Navy to label(0x3566B3),
    UiLabelColor.Purple to label(0x9050C4),
    UiLabelColor.Pink to label(0xE0629F),
    UiLabelColor.Red to label(0xD13852),
    UiLabelColor.Orange to label(0xE59A33),
    UiLabelColor.Yellow to label(0xE6B800),
    UiLabelColor.Lime to label(0x86B81F),
    UiLabelColor.Green to label(0x00AD64),
    UiLabelColor.Teal to label(0x3DB5AF),
    UiLabelColor.Brown to label(0x956A5C),
)

// Un nombre desconocido (de un servidor mas nuevo) es gris.
internal fun labelColor(name: String?, dark: Boolean): LabelColor {
    val table = if (dark) DarkLabels else LightLabels
    return table[name] ?: table.getValue(UiLabelColor.Gray)
}

// Color estable de un avatar a partir del id de la persona (no usa hashCode de String: es estable entre plataformas).
internal fun avatarColor(personId: String, dark: Boolean): LabelColor {
    var hash = 7
    personId.forEach { hash = hash * 31 + it.code }
    val names = AvatarPalette
    return labelColor(names[(hash and 0x7fffffff) % names.size], dark)
}

private val AvatarPalette = listOf(
    UiLabelColor.Blue, UiLabelColor.Purple, UiLabelColor.Teal, UiLabelColor.Orange,
    UiLabelColor.Pink, UiLabelColor.Green, UiLabelColor.Navy, UiLabelColor.Brown,
)
