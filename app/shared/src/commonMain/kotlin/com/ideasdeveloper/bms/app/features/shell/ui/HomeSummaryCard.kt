package com.ideasdeveloper.bms.app.features.shell.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.core.theme.strongEnough
import com.ideasdeveloper.bms.app.features.modules.ui.labelColor
import com.ideasdeveloper.bms.ui.UiSummaryItem

/**
 * Tarjeta de resumen: franja con el color de la paleta (UiLabelColor), etiqueta, valor grande y nombre del modulo. Es un boton si tiene a
 * donde ir. Los colores salen del tema de la empresa; la franja y el valor se ajustan para leerse en claro y en oscuro.
 */
@Composable
internal fun SummaryCard(item: UiSummaryItem, moduleName: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = AppTheme.colors
    val shape = RoundedCornerShape(12.dp)
    val label = labelColor(item.color, colors.dark)
    val valueColor = strongEnough(label.fill, colors.surface, colors.text, 4.5)
    val click = summaryClick(item)
    val value = summaryValueText(item.value)
    val description = if (moduleName.isBlank()) tr("{0}: {1}", item.label, value) else tr("{0}: {1}. {2}", item.label, value, moduleName)
    val actionLabel = if (click is SummaryClick.Breakdown) tr("Ver el desglose de {0}", item.label) else tr("Abrir {0}", item.label)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surfaceAlt, shape)
            .border(1.dp, colors.border, shape)
            .then(
                if (click == SummaryClick.None) Modifier
                else Modifier.clickable(enabled = enabled, role = Role.Button, onClickLabel = actionLabel, onClick = onClick),
            )
            .semantics { contentDescription = description },
    ) {
        Box(modifier = Modifier.fillMaxWidth().height(6.dp).background(label.fill))
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(item.label, color = colors.muted, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(value, color = valueColor, fontSize = 32.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            if (moduleName.isNotBlank()) Text(moduleName, color = colors.muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
