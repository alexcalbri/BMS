package com.ideasdeveloper.bms.app.features.modules.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.layout.AdaptiveLayout
import com.ideasdeveloper.bms.app.core.session.SessionStore
import com.ideasdeveloper.bms.app.core.theme.PersistentPreferences
import com.ideasdeveloper.bms.app.features.shell.ui.CollapsibleSection
import com.ideasdeveloper.bms.ui.UiNode

/**
 * Pinta [node]: si es el bloque de filtros de una lista (ver [filterBlocks]) va en un contenedor plegable «Filtros» con el resumen de
 * los filtros activos; cualquier otro nodo se pinta como siempre. [blocks] sale de [filterBlocks] de la lista de hermanos.
 */
@Composable
internal fun ModuleNodeOrFilters(node: UiNode, blocks: Map<UiNode, UiNode>, context: ModuleRenderContext) {
    val list = blocks[node]
    val form = if (list != null) filterForm(node) else null
    if (list == null || form == null) {
        ModuleNode(node, context)
        return
    }
    val userId = SessionStore.session.value?.userId.orEmpty()
    val key = filterFoldKey(userId, list, form)
    val wide = AdaptiveLayout.roomy
    // Plegado por defecto en pantallas estrechas y desplegado en anchas, salvo lo que el usuario dejo para esta tabla.
    var open by remember(key) {
        mutableStateOf(decodeFilterOpen(runCatching { PersistentPreferences.get(key) }.getOrNull(), wide))
    }
    val active = activeFilters(form) { field -> context.formValue(form.id, field) }
    val summary = if (active.isEmpty()) tr("Sin filtros activos") else active.joinToString(" · ") { filter ->
        if (filter.value == null) filter.label else tr("{0}: {1}", filter.label, filter.value)
    }
    CollapsibleSection(
        title = if (active.isEmpty()) tr("Filtros") else tr("Filtros ({0})", active.size),
        color = context.colors.text,
        open = open,
        onToggle = {
            open = !open
            runCatching { PersistentPreferences.set(key, encodeFilterOpen(open)) }
        },
        subtitle = summary,
    ) {
        ModuleNode(node, context)
    }
}
