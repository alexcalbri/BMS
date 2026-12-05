package com.ideasdeveloper.bms.app.features.shell.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ideasdeveloper.bms.app.core.company.CompanyIdentityStore
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.layout.showsHorizontalScrollbar
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.core.theme.accentButtonColors
import com.ideasdeveloper.bms.ui.UiSidebarNode
import com.ideasdeveloper.bms.ui.UiSidebarNodeType
import com.ideasdeveloper.bms.ui.UiSidebarOption
import kotlinx.coroutines.launch

// Alto minimo de una fila: 44dp (objetivo tactil) en pantallas tactiles y 36dp con raton.
private val RowMinHeight: Dp get() = if (showsHorizontalScrollbar) 36.dp else 44.dp
private const val IndentDp = 14

/**
 * Contenido de la barra lateral: selector de empresa (solo si el servidor lo da) y el arbol empresa/modulo/funcion que
 * dio el servidor, con grupos plegables. Los colores salen del tema activo. Lo usan la barra fija y el cajon.
 */
@Composable
internal fun AppSidebarPanel(
    controller: SidebarController,
    onFunction: (UiSidebarNode) -> Unit,
    onSelectCompany: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val scope = rememberCoroutineScope()
    Column(
        modifier = modifier
            .fillMaxHeight()
            .background(colors.surface)
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        // El servidor solo manda el selector si el usuario ve mas de una empresa; quien puede volver a «Servidor» lo necesita igual.
        val selector = controller.selector
        if (selector != null || controller.serverEntry != null) {
            val sessionCode = controller.connection?.companyCode
            val identity by CompanyIdentityStore.identity.collectAsState()
            // Sin selector la unica empresa es la de la sesion: su nombre sale del arbol, de la identidad o, al final, de su codigo.
            val sessionLabel = sessionCode?.let { code -> companyLabel(controller.nodes, code) ?: identity?.takeIf { it.code == code }?.name ?: code }
            CompanySelector(
                options = selector?.options.orEmpty(),
                selected = controller.selected,
                fallbackLabel = sessionLabel,
                serverName = controller.serverEntry,
                busy = controller.switching,
                onSelect = onSelectCompany,
            )
        }
        when (controller.phase) {
            SidebarPhase.Loading -> LoadingIndicator()
            SidebarPhase.Failed -> Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(controller.errorMessage ?: tr("No se pudo cargar el menú."), color = colors.danger, fontSize = 13.sp)
                Button(onClick = { scope.launch { controller.load() } }, colors = accentButtonColors()) { Text(tr("Reintentar")) }
            }
            SidebarPhase.Ready -> SidebarNodes(controller.nodes, 0, controller, onFunction)
            SidebarPhase.Unsupported -> Unit
        }
        controller.notice?.let { Text(it, color = colors.muted, fontSize = 13.sp, modifier = Modifier.padding(8.dp)) }
    }
}

@Composable
private fun LoadingIndicator(modifier: Modifier = Modifier) {
    val description = tr("Cargando...")
    Box(modifier = modifier.padding(12.dp).semantics { contentDescription = description }) {
        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = AppTheme.colors.accentText)
    }
}

@Composable
private fun SidebarNodes(nodes: List<UiSidebarNode>, depth: Int, controller: SidebarController, onFunction: (UiSidebarNode) -> Unit) {
    nodes.forEach { node -> key(node.id) { SidebarNode(node, depth, controller, onFunction) } }
}

@Composable
private fun SidebarNode(node: UiSidebarNode, depth: Int, controller: SidebarController, onFunction: (UiSidebarNode) -> Unit) {
    val open = controller.isExpanded(node.id)
    if (node.type == UiSidebarNodeType.Function) {
        FunctionRow(node, depth, open, active = controller.activeId == node.id, enabled = !controller.switching, controller, onFunction)
        if (open && node.children.isNotEmpty()) SidebarNodes(node.children, depth + 1, controller, onFunction)
        return
    }
    FoldRow(node, depth, open, controller)
    if (!open) return
    if (needsLoading(node)) LazyCompanyBody(node, depth, controller)
    SidebarNodes(node.children, depth + 1, controller, onFunction)
}

// Grupo de empresas, empresa o modulo: la fila entera pliega y despliega.
@Composable
private fun FoldRow(node: UiSidebarNode, depth: Int, open: Boolean, controller: SidebarController) {
    val colors = AppTheme.colors
    val label = if (node.type == UiSidebarNodeType.OwnerGroup) node.label.uppercase() else node.label
    val size = if (node.type == UiSidebarNodeType.OwnerGroup) 12.sp else 14.sp
    val weight = if (node.type == UiSidebarNodeType.Module) FontWeight.SemiBold else FontWeight.Bold
    val color = if (node.type == UiSidebarNodeType.OwnerGroup) colors.muted else colors.text
    // Una empresa ya cargada sin modulos no tiene nada que desplegar.
    val leaf = node.children.isEmpty() && !needsLoading(node)
    val stateText = if (open) tr("Desplegado") else tr("Plegado")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = RowMinHeight)
            .clip(RoundedCornerShape(8.dp))
            .then(
                if (leaf) Modifier else Modifier
                    .clickable(role = Role.Button, onClickLabel = if (open) tr("Cerrar {0}", node.label) else tr("Abrir {0}", node.label)) { controller.toggle(node.id) }
                    .semantics { stateDescription = stateText },
            )
            .padding(start = (8 + depth * IndentDp).dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Indicador decorativo: el estado lo describe la fila.
        Text(if (leaf) " " else if (open) "▾" else "▸", color = colors.muted, fontSize = 14.sp, modifier = Modifier.clearAndSetSemantics {})
        Text(label, color = color, fontSize = size, fontWeight = weight, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
    }
}

// Funcion (hoja): abre su pantalla. Con submenu lleva ademas su propio boton de plegado.
@Composable
private fun FunctionRow(
    node: UiSidebarNode,
    depth: Int,
    open: Boolean,
    active: Boolean,
    enabled: Boolean,
    controller: SidebarController,
    onFunction: (UiSidebarNode) -> Unit,
) {
    val colors = AppTheme.colors
    val shape = RoundedCornerShape(8.dp)
    val activeBackground = colors.accent.copy(alpha = 0.16f).compositeOver(colors.surface)
    val stateText = if (open) tr("Desplegado") else tr("Plegado")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .then(if (active) Modifier.background(activeBackground) else Modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = RowMinHeight)
                .clickable(enabled = enabled, role = Role.Button, onClickLabel = tr("Abrir {0}", node.label)) { onFunction(node) }
                .semantics { selected = active }
                .padding(start = (8 + depth * IndentDp).dp + 22.dp, end = 8.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                node.label,
                color = if (active) colors.accentText else colors.text,
                fontSize = 14.sp,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (node.children.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .size(RowMinHeight)
                    .clickable(role = Role.Button, onClickLabel = if (open) tr("Cerrar {0}", node.label) else tr("Abrir {0}", node.label)) { controller.toggle(node.id) }
                    .semantics { stateDescription = stateText },
                contentAlignment = Alignment.Center,
            ) {
                Text(if (open) "▾" else "▸", color = colors.muted, fontSize = 14.sp, modifier = Modifier.clearAndSetSemantics {})
            }
        }
    }
}

// Empresa cuyos modulos se piden al desplegarla: indicador de carga o, si fallo, el mensaje con reintento.
@Composable
private fun LazyCompanyBody(node: UiSidebarNode, depth: Int, controller: SidebarController) {
    val colors = AppTheme.colors
    val scope = rememberCoroutineScope()
    LaunchedEffect(node.id) { controller.loadCompany(node) }
    val failure = controller.companyErrors[node.id]
    if (failure == null) {
        LoadingIndicator(Modifier.padding(start = (8 + (depth + 1) * IndentDp).dp))
        return
    }
    Column(
        modifier = Modifier.padding(start = (8 + (depth + 1) * IndentDp).dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(failure, color = colors.danger, fontSize = 13.sp)
        Button(onClick = { scope.launch { controller.loadCompany(node) } }, colors = accentButtonColors()) { Text(tr("Reintentar")) }
    }
}

// Selector de empresa: cada empresa y «Todas», mas «Servidor» si la sesion puede volver a el. Sin opciones del servidor solo muestra
// la empresa de la sesion ([fallbackLabel]) y «Servidor».
@Composable
private fun CompanySelector(
    options: List<UiSidebarOption>,
    selected: String?,
    fallbackLabel: String?,
    serverName: String?,
    busy: Boolean,
    onSelect: (String) -> Unit,
) {
    val colors = AppTheme.colors
    var open by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)
    val current = options.firstOrNull { it.id == selected }
    Column(modifier = Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(tr("Empresa"), color = colors.muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 4.dp))
        Box {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .clip(shape)
                    .border(1.dp, colors.fieldBorder, shape)
                    .clickable(enabled = !busy, role = Role.Button, onClickLabel = tr("Cambiar de empresa")) { open = true }
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(current?.label ?: fallbackLabel ?: tr("Empresa"), color = colors.text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (busy) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.accentText)
                } else {
                    Text("▾", color = colors.muted, fontSize = 14.sp, modifier = Modifier.clearAndSetSemantics {})
                }
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                if (serverName != null) {
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(serverName)
                                if (serverName != tr("Servidor")) Text(tr("Servidor"), color = colors.muted, fontSize = 12.sp)
                            }
                        },
                        onClick = {
                            open = false
                            onSelect(ServerOptionId)
                        },
                    )
                }
                options.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option.label, fontWeight = if (option.id == selected) FontWeight.Bold else FontWeight.Normal) },
                        onClick = {
                            open = false
                            onSelect(option.id)
                        },
                    )
                }
            }
        }
    }
}
