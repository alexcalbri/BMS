package com.ideasdeveloper.bms.app.features.server.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.core.theme.accentButtonColors
import com.ideasdeveloper.bms.app.features.server.data.PackageHealthResponse

@Composable
// Aviso de un modulo o extension del servidor que ya no enlaza con su Core ("Incompatible"), con el boton que lo recompila.
// No pinta nada si el servidor no manda salud o el paquete esta bien.
fun PackageHealthNotice(
    health: PackageHealthResponse?,
    canRebuild: Boolean,
    enabled: Boolean,
    onRebuild: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (health?.status != "incompatible") return
    val colors = AppTheme.colors
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(tr("Incompatible con este Core"), style = MaterialTheme.typography.titleSmall, color = colors.danger)
        Text(tr("No logra ofrecer sus herramientas. Reinstalalo."), style = MaterialTheme.typography.bodySmall, color = colors.danger)
        health.builtWithCore?.takeIf { it.isNotBlank() }?.let { core ->
            Text(tr("Compilado con el Core {0}", core), style = MaterialTheme.typography.bodySmall, color = colors.muted)
        }
        if (canRebuild) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                Button(enabled = enabled, onClick = onRebuild, colors = accentButtonColors()) { Text(tr("Reinstalar")) }
            }
        }
    }
}
