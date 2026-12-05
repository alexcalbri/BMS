package com.ideasdeveloper.bms.app.features.shell.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.ui.UiSummaryCompany
import com.ideasdeveloper.bms.ui.UiSummaryItem

/**
 * Desglose de un resumen con «Todas»: una fila por empresa con su valor y el boton «Abrir», que cambia a esa empresa y abre su pantalla.
 * La vista combinada con las filas de cada empresa llega en un paso posterior.
 */
@Composable
internal fun SummaryBreakdownDialog(item: UiSummaryItem, partial: Boolean, onOpen: (UiSummaryCompany) -> Unit, onClose: () -> Unit) {
    val colors = AppTheme.colors
    val rows = breakdownRows(item)
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(item.label) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(tr("Total: {0}", summaryValueText(item.value)), color = colors.text, fontWeight = FontWeight.SemiBold)
                if (partial) Text(tr("Datos parciales: alguna empresa no respondió a tiempo."), color = colors.muted, fontSize = 13.sp)
                rows.forEach { row ->
                    key(row.companyCode) {
                        HorizontalDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(row.companyName, color = colors.text, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text(summaryValueText(row.value), color = colors.text, fontWeight = FontWeight.Bold)
                            val description = tr("Abrir {0} en {1}", item.label, row.companyName)
                            TextButton(onClick = { onOpen(row) }, modifier = Modifier.semantics { contentDescription = description }) {
                                Text(tr("Abrir"), color = colors.accentText)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(tr("Cerrar")) } },
    )
}
