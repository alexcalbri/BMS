package com.ideasdeveloper.bms.app.features.shell.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.platform.PlatformBackHandler
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.features.auth.data.LoginResponse
import com.ideasdeveloper.bms.app.features.company.data.CompanySwitch
import com.ideasdeveloper.bms.app.features.company.data.OwnedCompany
import com.ideasdeveloper.bms.ui.UiAction
import com.ideasdeveloper.bms.ui.UiSidebarNode
import kotlinx.coroutines.launch

// Desde este ancho la barra lateral va fija a la izquierda; por debajo es un cajon que abre el boton del menu.
private val WideShellWidth = 840.dp
private val SidebarWidth = 280.dp

/**
 * Vista principal con barra lateral: en pantallas anchas la barra va fija a la izquierda y la pantalla a su derecha; en
 * estrechas la barra es un cajon que abre el boton del menu de la barra superior ([LocalSidebarToggle]). [content] queda
 * siempre en el mismo sitio del arbol, asi el cambio de ruta no recrea la navegacion.
 *
 * [showSidebar] es falso fuera de las pantallas de la vista principal (login, ajustes...) y con servidores anteriores al Core
 * 0.19.0: entonces no se dibuja nada y la app sigue con la rejilla de inicio.
 *
 * [onOpenFunction] abre el modulo con la accion de la funcion (la navegacion de la app la pone App).
 */
@Composable
internal fun AppShellLayout(
    controller: SidebarController,
    showSidebar: Boolean,
    atHome: Boolean,
    serverUrl: String?,
    session: LoginResponse?,
    onOpenFunction: (moduleId: String, action: UiAction?) -> Unit,
    onCompanySwitched: () -> Unit,
    onOpenAdmin: (moduleId: String) -> Unit,
    content: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var drawerOpen by remember { mutableStateOf(false) }
    val sessionCompany = session?.companyCode
    val token = session?.accessToken
    val currentSession by rememberUpdatedState(session)
    val currentOpen by rememberUpdatedState(onOpenFunction)
    val currentSwitched by rememberUpdatedState(onCompanySwitched)
    val currentAdmin by rememberUpdatedState(onOpenAdmin)

    // La conexion se actualiza en cada recomposicion: tras cambiar de empresa el token y la empresa son otros.
    SideEffect {
        if (serverUrl != null && token != null) controller.connect(SidebarConnection(serverUrl, token, sessionCompany))
    }
    // Se pide al abrir la sesion y cuando la sesion pasa a otra empresa, salvo que el usuario haya elegido otra opcion en el
    // selector (esa se conserva). Los nodos que ya estan a la vista se quedan mientras llega el nuevo arbol.
    LaunchedEffect(serverUrl, session?.userId, sessionCompany) {
        if (serverUrl == null || token == null) return@LaunchedEffect
        if (controller.phase == SidebarPhase.Ready && controller.chosen != null) return@LaunchedEffect
        controller.load()
    }
    // La funcion marcada es la de la ultima pulsacion; al volver al inicio ya no hay ninguna.
    LaunchedEffect(atHome) { if (atHome) controller.activeId = null }
    LaunchedEffect(showSidebar) { if (!showSidebar) drawerOpen = false }
    val openDrawer = remember { { drawerOpen = true } }

    fun openFunction(node: UiSidebarNode) {
        val active = currentSession ?: return
        val url = serverUrl ?: return
        val moduleId = node.moduleId ?: return
        drawerOpen = false
        val step = switchStepFor(node, active.companyCode, active.workspaceCompanyCode)
        if (step == SwitchStep.None) {
            controller.notice = null
            controller.activeId = node.id
            currentOpen(moduleId, node.action)
            return
        }
        // Otra empresa: primero se cambia (con la verificacion en dos pasos de siempre) y despues se abre la funcion.
        val target = when (step) {
            is SwitchStep.Company -> OwnedCompany(step.code, companyLabel(controller.nodes, step.code) ?: step.code)
            else -> null
        }
        controller.switching = true
        controller.notice = tr("Entrando a {0}...", target?.name ?: tr("el servidor"))
        scope.launch {
            val failure = CompanySwitch.switchTo(url, active, target)
            controller.switching = false
            controller.notice = failure
            if (failure == null) {
                currentSwitched()
                controller.activeId = node.id
                currentOpen(moduleId, node.action)
            }
        }
    }

    // Mientras carga (o si el menu fallo) ya hay barra con su aviso; solo con un servidor anterior no hay nada.
    val barVisible = showSidebar && controller.phase != SidebarPhase.Unsupported
    val colors = AppTheme.colors
    // Con la barra lista, las pantallas de administracion pasan al menu de la cuenta de la barra superior.
    val entries = rememberAdminEntries(serverUrl, session, enabled = controller.phase == SidebarPhase.Ready)
    val adminMenu = remember(entries, controller.phase) {
        if (controller.phase == SidebarPhase.Ready && entries.isNotEmpty()) AdminMenu(entries) { id -> currentAdmin(id) } else null
    }
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val wide = maxWidth >= WideShellWidth
        val fixed = barVisible && wide
        val drawer = barVisible && !wide
        val shownNavigation = barVisible && controller.phase == SidebarPhase.Ready
        val drawerWidth = minOf(SidebarWidth + 40.dp, maxWidth * 0.85f)
        Row(modifier = Modifier.fillMaxSize()) {
            if (fixed) {
                AppSidebarPanel(controller, onFunction = { node -> openFunction(node) }, modifier = Modifier.width(SidebarWidth))
                Box(modifier = Modifier.width(1.dp).fillMaxHeight().background(colors.border))
            }
            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                CompositionLocalProvider(
                    LocalSidebarToggle provides (if (drawer) openDrawer else null),
                    LocalSidebarShowsNavigation provides shownNavigation,
                    LocalAdminMenu provides adminMenu,
                ) { content() }
            }
        }
        if (drawer && drawerOpen) {
            PlatformBackHandler(enabled = true, onBack = { drawerOpen = false })
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.4f))
                    .clickable(role = Role.Button, onClickLabel = tr("Cerrar el menu")) { drawerOpen = false },
            )
            Surface(
                modifier = Modifier.fillMaxHeight().width(drawerWidth),
                color = colors.surface,
                shadowElevation = 8.dp,
            ) {
                AppSidebarPanel(controller, onFunction = { node -> openFunction(node) }, modifier = Modifier.fillMaxSize())
            }
        }
    }
}
