package com.ideasdeveloper.bms.app.features.shell.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.theme.AppTheme

/**
 * Contenedor «Inicio» de la vista principal con barra lateral. Es un composable aparte a proposito: el panel de resumen
 * (tarjetas que aporta cada modulo) lo sustituira por dentro sin tocar la barra lateral ni el resto de la pantalla.
 * Por ahora solo da la bienvenida y dice como seguir.
 */
@Composable
internal fun SidebarHome(modifier: Modifier = Modifier) {
    val colors = AppTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.surface, MaterialTheme.shapes.medium)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(tr("Inicio"), style = MaterialTheme.typography.titleLarge, color = colors.text)
        Text(tr("Bienvenido. Elige una funcion en el menu para empezar."), style = MaterialTheme.typography.bodyMedium, color = colors.muted)
    }
}
