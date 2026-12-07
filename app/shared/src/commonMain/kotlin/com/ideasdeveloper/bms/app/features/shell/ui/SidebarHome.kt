package com.ideasdeveloper.bms.app.features.shell.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.layout.AdaptiveGrid
import com.ideasdeveloper.bms.app.core.session.SessionStore
import com.ideasdeveloper.bms.app.features.viewas.viewAsReadOnly
import androidx.compose.runtime.collectAsState
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.core.theme.accentButtonColors
import com.ideasdeveloper.bms.ui.UiHomeSummaries
import com.ideasdeveloper.bms.ui.UiSummaryItem
import kotlinx.coroutines.launch

// Ancho maximo de la rejilla: con tarjetas de 240dp como minimo caben hasta 4 columnas.
private val GridMaxWidth = 1040.dp
private val CardMinWidth = 240.dp

/**
 * «Inicio» de la vista principal con barra lateral: la rejilla de resumenes configurables que dan los modulos. Se pide segun la opcion del
 * selector de empresa de la barra lateral (una empresa o «Todas») y se vuelve a pedir al cambiarla. Una tarjeta abre la pantalla del
 * modulo; con «Todas» abre el desglose por empresa. «Configurar» elige cuales se ven y en que orden.
 */
@Composable
internal fun SidebarHome(controller: SidebarController, modifier: Modifier = Modifier) {
    val colors = AppTheme.colors
    val state = controller.home
    val scope = rememberCoroutineScope()
    val opener = LocalSummaryOpener.current
    var breakdown by remember { mutableStateOf<UiSummaryItem?>(null) }
    var configuring by remember { mutableStateOf(false) }
    // «Configurar» guarda la eleccion (PUT): durante «ver como» (solo lectura) no se ofrece.
    val session by SessionStore.session.collectAsState()
    val canConfigure = !viewAsReadOnly(session)
    // Los resumenes los pide AppShellLayout (controller.loadHome) en cuanto hay conexion; aqui solo se muestran.
    val summaries = state.summaries

    fun openItem(item: UiSummaryItem) {
        when (val click = summaryClick(item)) {
            SummaryClick.None -> Unit
            is SummaryClick.Open -> opener?.open(click.moduleId, click.action, click.switchToCompany, null, null)
            is SummaryClick.Breakdown -> breakdown = click.item
        }
    }

    suspend fun saveSelection(ids: List<String>): String? {
        val current = controller.connection ?: return tr("No se pudo guardar la elección.")
        val message = state.save(current, ids)
        if (message == null) controller.homeReload++
        return message
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.surface, MaterialTheme.shapes.medium)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr("Inicio"), style = MaterialTheme.typography.titleLarge, color = colors.text, modifier = Modifier.weight(1f))
            if (canConfigure && state.phase == HomeSummariesPhase.Ready && summaries != null) {
                TextButton(onClick = { configuring = true }, enabled = !controller.switching) {
                    Text(tr("Configurar"), color = colors.accentText, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        controller.notice?.let { Text(it, color = colors.muted, fontSize = 13.sp) }
        // La barra manda: con un servidor antiguo o con error no hay inicio que mostrar, pero nunca una rejilla de modulos.
        if (controller.phase == SidebarPhase.Unsupported) {
            Text(tr("Este servidor necesita actualizarse para usar esta versión de la app."), style = MaterialTheme.typography.bodyMedium, color = colors.text)
        } else if (controller.phase == SidebarPhase.Failed) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(controller.errorMessage ?: tr("No se pudo cargar el menú."), color = colors.danger, fontSize = 13.sp)
                Button(onClick = { scope.launch { controller.load() } }, colors = accentButtonColors()) { Text(tr("Reintentar")) }
            }
        } else when (state.phase) {
            HomeSummariesPhase.Loading -> HomeLoading()
            HomeSummariesPhase.Unsupported ->
                Text(tr("Bienvenido. Elige una función en el menú para empezar."), style = MaterialTheme.typography.bodyMedium, color = colors.muted)
            HomeSummariesPhase.Failed -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(state.errorMessage ?: tr("No se pudieron cargar los resúmenes."), color = colors.danger, fontSize = 13.sp)
                Button(onClick = { controller.homeReload++ }, colors = accentButtonColors()) { Text(tr("Reintentar")) }
            }
            HomeSummariesPhase.Ready -> {
                if (summaries != null) HomeReady(summaries, enabled = !controller.switching, canConfigure = canConfigure, onOpen = { openItem(it) }, onConfigure = { configuring = true })
            }
        }
    }

    val shown = breakdown
    if (shown != null && summaries != null) {
        SummaryBreakdownDialog(
            item = shown,
            partial = summaries.partial == true,
            onOpen = { row ->
                breakdown = null
                opener?.open(shown.moduleId, row.action, row.switchToCompany, row.companyCode, row.companyName)
            },
            onClose = { breakdown = null },
        )
    }
    if (configuring && summaries != null) {
        SummaryConfigDialog(summaries, onSave = { ids -> saveSelection(ids) }, onClose = { configuring = false })
    }
}

@Composable
private fun HomeLoading() {
    val description = tr("Cargando...")
    Box(modifier = Modifier.padding(12.dp).semantics { contentDescription = description }) {
        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp, color = AppTheme.colors.accentText)
    }
}

@Composable
private fun HomeReady(summaries: UiHomeSummaries, enabled: Boolean, canConfigure: Boolean, onOpen: (UiSummaryItem) -> Unit, onConfigure: () -> Unit) {
    val colors = AppTheme.colors
    val items = remember(summaries) { orderedItems(summaries) }
    if (items.isEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr("No hay resúmenes que mostrar."), color = colors.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            if (canConfigure) Text(tr("Elige cuáles quieres ver con Configurar."), color = colors.muted, fontSize = 13.sp)
            if (canConfigure && summaries.catalog.isNotEmpty()) Button(onClick = onConfigure, enabled = enabled, colors = accentButtonColors()) { Text(tr("Configurar")) }
        }
        return
    }
    if (showsPartialNotice(summaries)) {
        Text(tr("Datos parciales: alguna empresa no respondió a tiempo."), color = colors.muted, fontSize = 13.sp)
    }
    val moduleNames = remember(summaries) { summaries.catalog.associate { it.id to it.moduleName } }
    AdaptiveGrid(minItemWidth = CardMinWidth, gap = 12.dp, modifier = Modifier.widthIn(max = GridMaxWidth).fillMaxWidth()) {
        items.forEach { item ->
            key(item.id) {
                SummaryCard(item, moduleNames[item.id].orEmpty(), enabled) { onOpen(item) }
            }
        }
    }
}
