package com.ideasdeveloper.bms.app.features.modules.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.ui.UiForm

/** Pie del formulario con guardado automatico, en lugar del boton Guardar: estado, requeridos pendientes y atajos. */
@Composable
internal fun FormAutosaveFooter(form: UiForm, controller: FormAutosaveController, context: ModuleRenderContext) {
    val colors = context.colors
    // Se lee de los valores del formulario: cada tecla recompone solo este pie.
    val values = controller.currentValues()
    val shown = footer(
        state = controller.state,
        missing = missingRequired(form, values),
        fallbacks = controller.destination.fallbacks.orEmpty(),
        edited = changedKeys(values, controller.synced).isNotEmpty(),
        labelOf = { key -> form.fields.firstOrNull { it.key == key }?.label ?: key },
    )
    if (shown == AutosaveFooter.Empty) return
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        when (shown) {
            AutosaveFooter.Empty -> Unit
            AutosaveFooter.Saving -> Text(tr("Guardando…"), color = colors.muted, fontSize = 12.sp)
            AutosaveFooter.Saved -> Text(tr("Guardado"), color = colors.muted, fontSize = 12.sp)
            AutosaveFooter.Offline -> Text(tr("Sin conexión: se guardará al volver"), color = colors.warning, fontSize = 12.sp)
            is AutosaveFooter.Missing -> {
                Text(tr("Faltan: {0}", shown.labels.joinToString(", ")), color = colors.muted, fontSize = 12.sp)
                shown.fallbacks.forEach { fallback ->
                    Text(
                        fallback.label,
                        color = colors.accentText,
                        fontSize = 12.sp,
                        modifier = Modifier.clickable(enabled = !context.busy) { controller.applyFallback(fallback) }.padding(vertical = 4.dp),
                    )
                }
            }
            is AutosaveFooter.Review -> {
                if (shown.labels.isNotEmpty()) Text(tr("Revisa: {0}", shown.labels.joinToString(", ")), color = colors.danger, fontSize = 12.sp)
                shown.message?.let { Text(it, color = colors.danger, fontSize = 12.sp) }
            }
            is AutosaveFooter.Conflict ->
                Text(tr("{0} lo cambió otra persona: quedó «{1}»", shown.label, shown.value), color = colors.warning, fontSize = 12.sp)
            is AutosaveFooter.Notice -> Text(shown.text, color = colors.tone(shown.tone), fontSize = 12.sp)
            is AutosaveFooter.Stopped -> Text(shown.message, color = colors.danger, fontSize = 12.sp)
        }
    }
}
