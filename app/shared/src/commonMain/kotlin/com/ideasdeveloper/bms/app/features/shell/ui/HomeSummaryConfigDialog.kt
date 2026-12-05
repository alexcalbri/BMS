package com.ideasdeveloper.bms.app.features.shell.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.features.modules.ui.OrderItem
import com.ideasdeveloper.bms.app.features.modules.ui.OrderList
import com.ideasdeveloper.bms.app.features.modules.ui.movedTo
import com.ideasdeveloper.bms.ui.UiHomeSummaries
import com.ideasdeveloper.bms.ui.UiSummaryDefinition
import kotlinx.coroutines.launch

/**
 * «Configurar»: el catalogo agrupado por modulo con casillas para elegir y, debajo de «Se muestran en este orden», la lista que se
 * reordena arrastrando (la misma que el dialogo «Ordenar» de la tabla). Guardar manda los ids en orden; [onSave] devuelve el mensaje de
 * error (o nulo si se guardo). Restablecer deja los predeterminados de los modulos.
 */
@Composable
internal fun SummaryConfigDialog(summaries: UiHomeSummaries, onSave: suspend (List<String>) -> String?, onClose: () -> Unit) {
    val colors = AppTheme.colors
    val scope = rememberCoroutineScope()
    var ids by remember { mutableStateOf(editableIds(summaries)) }
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val catalog = summaries.catalog

    fun toggle(id: String) {
        val next = toggledSummary(ids, id)
        if (next == null) {
            failure = tr("Puedes elegir hasta {0} resúmenes.", MaxSummaries)
        } else {
            ids = next
            failure = null
        }
    }

    fun save() {
        saving = true
        failure = null
        scope.launch {
            val message = onSave(ids)
            saving = false
            if (message == null) onClose() else failure = message
        }
    }

    AlertDialog(
        onDismissRequest = { if (!saving) onClose() },
        title = { Text(tr("Configurar el inicio")) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    tr("Marca los resúmenes que quieres ver y ordénalos arrastrando. Puedes elegir hasta {0}.", MaxSummaries),
                    color = colors.muted,
                    fontSize = 13.sp,
                )
                OrderList(
                    tr("Se muestran en este orden"),
                    ids.map { OrderItem(it, summaryLabel(catalog, it)) },
                    !saving,
                    onMove = { from, to -> ids = ids.movedTo(from, to) },
                )
                catalogByModule(catalog).forEach { group ->
                    Column {
                        Text(group.moduleName, fontWeight = FontWeight.SemiBold, color = colors.text)
                        group.definitions.forEach { definition ->
                            key(definition.id) {
                                SummaryChoiceRow(definition, definition.id in ids, !saving) { toggle(definition.id) }
                            }
                        }
                    }
                }
                TextButton(onClick = { ids = defaultSummaryIds(catalog); failure = null }, enabled = !saving) {
                    Text(tr("Restablecer"), color = colors.accentText)
                }
                failure?.let { Text(it, color = colors.danger, fontSize = 13.sp) }
            }
        },
        confirmButton = { TextButton(onClick = { save() }, enabled = !saving) { Text(tr("Guardar")) } },
        dismissButton = { TextButton(onClick = onClose, enabled = !saving) { Text(tr("Cancelar")) } },
    )
}

// Fila de una casilla: toda la fila marca o desmarca (objetivo tactil de 44dp).
@Composable
private fun SummaryChoiceRow(definition: UiSummaryDefinition, checked: Boolean, enabled: Boolean, onToggle: () -> Unit) {
    val colors = AppTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = { onToggle() })
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = null,
            colors = CheckboxDefaults.colors(checkedColor = colors.accent, uncheckedColor = colors.muted, checkmarkColor = colors.onAccent),
        )
        Text(definition.label, color = colors.text, modifier = Modifier.weight(1f))
    }
}
