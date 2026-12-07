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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.platform.PlatformBackHandler
import com.ideasdeveloper.bms.app.core.session.SessionStore
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.features.auth.data.LoginResponse
import com.ideasdeveloper.bms.app.features.auth.data.ServerPermission
import com.ideasdeveloper.bms.app.features.auth.data.can
import com.ideasdeveloper.bms.app.features.company.data.CompanySwitch
import com.ideasdeveloper.bms.app.features.company.data.OwnedCompany
import com.ideasdeveloper.bms.app.features.shell.data.StartupProbes
import com.ideasdeveloper.bms.ui.UiAction
import com.ideasdeveloper.bms.ui.UiSidebarNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Conexion con el token vigente: justo tras un cambio de empresa la recomposicion aun no la ha actualizado y el token anterior ya esta revocado.
private fun freshLink(serverUrl: String): SidebarConnection? =
    SessionStore.session.value?.let { SidebarConnection(serverUrl, it.accessToken, it.companyCode, it.viewAs != null) }

// Desde este ancho la barra lateral va fija a la izquierda; por debajo es un cajon que abre el boton del menu.
private val WideShellWidth = 840.dp
private val SidebarWidth = 280.dp

// Pausa antes de pedir los resumenes: junta los reinicios en cascada del efecto en una sola peticion.
private const val HomeRequestDebounceMillis = 150L

// Esperas antes de cada reintento automatico de la carga del arbol (la primera es la pausa que deja arrancar a la carga normal).
private val TreeRetryDelaysMillis = listOf(150L, 1_000L, 3_000L)

/**
 * Vista principal con barra lateral: en pantallas anchas la barra va fija a la izquierda y la pantalla a su derecha; en
 * estrechas la barra es un cajon que abre el boton del menu de la barra superior ([LocalSidebarToggle]). [content] queda
 * siempre en el mismo sitio del arbol, asi el cambio de ruta no recrea la navegacion.
 *
 * [showSidebar] es falso fuera de las pantallas de la vista principal (login, ajustes...) y con servidores anteriores al Core
 * 0.19.0: entonces no se dibuja la barra y el inicio avisa de que el servidor debe actualizarse.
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
    onOpenHome: () -> Unit,
    onOpenAdmin: (moduleId: String) -> Unit,
    content: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var drawerOpen by remember { mutableStateOf(false) }
    val sessionCompany = session?.companyCode
    val token = session?.accessToken
    val currentSession by rememberUpdatedState(session)
    val currentUrl by rememberUpdatedState(serverUrl)
    val currentOpen by rememberUpdatedState(onOpenFunction)
    val currentSwitched by rememberUpdatedState(onCompanySwitched)
    val currentHome by rememberUpdatedState(onOpenHome)
    val currentAdmin by rememberUpdatedState(onOpenAdmin)

    // La conexion se actualiza en cada recomposicion: tras cambiar de empresa el token y la empresa son otros.
    SideEffect {
        if (serverUrl != null && token != null) controller.connect(SidebarConnection(serverUrl, token, sessionCompany, session?.viewAs != null))
    }
    // Se pide al abrir la sesion y cuando la sesion pasa a otra empresa por un camino que no es el selector (con «Todas» el arbol
    // sigue valiendo; mientras el selector hace un cambio, el propio cambio pide el arbol cuando termina).
    LaunchedEffect(serverUrl, session?.userId, sessionCompany) {
        if (serverUrl == null || token == null) return@LaunchedEffect
        controller.loadForSession()
    }
    // Entrada «Servidor» del selector: la misma consulta y condicion que tenia el menu del titulo (el selector solo lista empresas).
    // No aparece para usuarios de empresa normales ni durante «Ver como».
    // La entrada solo se reinicia si cambia algo que altera la respuesta (servidor, usuario, empresa o si cumple la condicion), no con
    // cada renovacion del token; y no se quita antes de tener la nueva (no parpadea): solo cuando la sesion deja de cumplir la condicion.
    val serverEntryEligible = serverUrl != null && session != null && sessionCompany != null && session.viewAs == null &&
        (session.serverOwnerAccess || session.can(ServerPermission.CompaniesEnter))
    LaunchedEffect(serverUrl, session?.userId, sessionCompany, serverEntryEligible) {
        if (!serverEntryEligible) {
            controller.serverEntry = null
            return@LaunchedEffect
        }
        // La entrada se muestra siempre que la sesion cumple la condicion; el nombre del servidor es solo adorno y, si la consulta falla,
        // queda el rotulo generico (asi un fallo puntual no deja al usuario sin forma de volver al servidor).
        val fallback = tr("Servidor")
        if (controller.serverEntry == null) controller.serverEntry = fallback
        val active = currentSession ?: return@LaunchedEffect
        val url = currentUrl ?: return@LaunchedEffect
        val company = active.companyCode ?: return@LaunchedEffect
        val name = try {
            StartupProbes.switchTargets(url, active, company).serverName
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Throwable) {
            null
        }
        controller.serverEntry = name?.takeIf { it.isNotBlank() } ?: controller.serverEntry ?: fallback
    }
    // Red de seguridad: si una carga del arbol se cancelo a medias (cambio de vista, pantalla que salio) y la barra quedo esperando
    // sin nadie que la pida, se vuelve a pedir. El efecto NO depende de [needsTree] (la propia carga lo pone en falso y se cancelaria
    // a si mismo en bucle) y [collect] es secuencial: cada «necesidad» se atiende con hasta TreeRetryDelaysMillis.size intentos con
    // espera creciente; si se agotan, la barra pasa a su estado de error con reintento manual. Cada nueva necesidad reinicia el contador.
    LaunchedEffect(controller) {
        snapshotFlow { controller.needsTree }.collect { needs ->
            if (!needs) return@collect
            for (wait in TreeRetryDelaysMillis) {
                delay(wait)
                if (!controller.needsTree) return@collect
                controller.loadForSession()
                if (!controller.needsTree) return@collect
            }
            controller.giveUpTree()
        }
    }
    // Los resumenes del inicio se piden en cuanto hay conexion, sin esperar al arbol de la barra lateral.
    val link = controller.connection
    LaunchedEffect(link?.serverUrl, link?.companyCode, link?.accessToken, controller.chosen, controller.homeReload, controller.switching) {
        // Al entrar o salir de una observacion (o cambiar de empresa) cambian en cascada sesion, identidad y seleccion y este efecto
        // se reinicia varias veces: una pausa corta hace que los reinicios seguidos se cancelen antes de salir a la red (una sola peticion).
        delay(HomeRequestDebounceMillis)
        controller.loadHome()
    }
    // La funcion marcada es la de la ultima pulsacion; al volver al inicio ya no hay ninguna.
    LaunchedEffect(atHome) { if (atHome) controller.activeId = null }
    LaunchedEffect(showSidebar) { if (!showSidebar) drawerOpen = false }
    val openDrawer = remember { { drawerOpen = true } }

    // Abre un destino (funcion de la barra o tarjeta de resumen): si es de otra empresa cambia primero a ella.
    fun openTarget(
        moduleId: String,
        action: UiAction?,
        switchToCompany: String?,
        companyCode: String?,
        companyName: String?,
        activeId: String?,
    ) {
        val active = currentSession ?: return
        val url = currentUrl ?: return
        drawerOpen = false
        val step = switchStepFor(switchToCompany, companyCode, active.companyCode, active.workspaceCompanyCode)
        if (step == SwitchStep.None) {
            controller.notice = null
            controller.activeId = activeId
            currentOpen(moduleId, action)
            return
        }
        // Otra empresa: primero se cambia (con la verificacion en dos pasos de siempre, de uno en uno) y despues se abre el destino.
        val target = when (step) {
            is SwitchStep.Company -> OwnedCompany(step.code, companyName ?: companyLabel(controller.nodes, step.code) ?: step.code)
            else -> null
        }
        scope.launch {
            val switched = controller.runSwitch(target, target?.name ?: tr("el servidor"), showSession = false, freshLink = { freshLink(url) }) { next ->
                CompanySwitch.switchTo(url, active, next)
            }
            if (switched) {
                currentSwitched()
                controller.activeId = activeId
                currentOpen(moduleId, action)
            }
        }
    }

    // Elige una opcion del selector: «Todas» solo cambia la vista; una empresa es un cambio de sesion real y, ya hecho, lleva el
    // contenido a la vista principal (el modulo abierto de la empresa anterior se cierra).
    fun chooseCompany(optionId: String) {
        val active = SessionStore.session.value ?: return
        val url = currentUrl ?: return
        val label = if (optionId == ServerOptionId) {
            controller.serverEntry ?: tr("el servidor")
        } else {
            controller.selector?.options?.firstOrNull { it.id == optionId }?.label ?: optionId
        }
        val pick = selectorPick(optionId, controller.viewingAll, active.companyCode, active.workspaceCompanyCode)
        scope.launch {
            val changed = controller.choose(pick, label, freshLink = { freshLink(url) }) { next ->
                val failure = CompanySwitch.switchTo(url, active, next)
                // La sesion ya es otra: la pantalla abierta (de la empresa anterior) se deja ya, sin esperar al menu nuevo.
                if (failure == null && homeRightAfterSessionSwitch(pick)) {
                    currentSwitched()
                    controller.activeId = null
                    drawerOpen = false
                    currentHome()
                }
                failure
            }
            if (changed) {
                controller.activeId = null
                drawerOpen = false
                if (!homeRightAfterSessionSwitch(pick)) currentHome()
            }
        }
    }

    fun openFunction(node: UiSidebarNode) {
        val moduleId = node.moduleId ?: return
        openTarget(moduleId, node.action, node.switchToCompany, node.companyCode, null, node.id)
    }
    val summaryOpener = remember(controller) {
        SummaryOpener { moduleId, action, switchTo, company, name -> openTarget(moduleId, action, switchTo, company, name, null) }
    }

    // Mientras carga (o si el menu fallo) ya hay barra con su aviso; solo con un servidor anterior no hay nada.
    val barVisible = showSidebar && controller.phase != SidebarPhase.Unsupported
    val colors = AppTheme.colors
    // Con la barra lista, las pantallas de administracion pasan al menu de la cuenta de la barra superior.
    // Los modulos que el servidor manda a los ajustes (Core 0.28.3) van al mismo menu y se abren como su funcion de la barra.
    val moduleEntries = remember(controller.settings, sessionCompany) { settingsModuleEntries(controller.settings, sessionCompany) }
    val entries = rememberAdminEntries(serverUrl, session, enabled = controller.phase == SidebarPhase.Ready, moduleEntries = moduleEntries)
    val adminMenu = remember(entries, controller.phase) {
        if (controller.phase == SidebarPhase.Ready && entries.isNotEmpty()) {
            AdminMenu(entries) { entry ->
                val module = entry.module
                val function = module?.children?.firstOrNull()
                if (module == null || function == null) currentAdmin(entry.moduleId)
                else openTarget(entry.moduleId, function.action, function.switchToCompany, module.companyCode, null, null)
            }
        } else null
    }
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val wide = maxWidth >= WideShellWidth
        val fixed = barVisible && wide
        val drawer = barVisible && !wide
        val shownNavigation = barVisible && controller.phase == SidebarPhase.Ready
        val drawerWidth = minOf(SidebarWidth + 40.dp, maxWidth * 0.85f)
        Row(modifier = Modifier.fillMaxSize()) {
            if (fixed) {
                AppSidebarPanel(controller, onFunction = { node -> openFunction(node) }, onSelectCompany = { id -> chooseCompany(id) }, modifier = Modifier.width(SidebarWidth))
                Box(modifier = Modifier.width(1.dp).fillMaxHeight().background(colors.border))
            }
            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                CompositionLocalProvider(
                    LocalSidebarToggle provides (if (drawer) openDrawer else null),
                    LocalSidebarShowsNavigation provides shownNavigation,
                    LocalAdminMenu provides adminMenu,
                    LocalSummaryOpener provides summaryOpener,
                ) { content() }
            }
        }
        if (drawer && drawerOpen) {
            PlatformBackHandler(enabled = true, onBack = { drawerOpen = false })
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.4f))
                    .clickable(role = Role.Button, onClickLabel = tr("Cerrar el menú")) { drawerOpen = false },
            )
            Surface(
                modifier = Modifier.fillMaxHeight().width(drawerWidth),
                color = colors.surface,
                shadowElevation = 8.dp,
            ) {
                AppSidebarPanel(controller, onFunction = { node -> openFunction(node) }, onSelectCompany = { id -> chooseCompany(id) }, modifier = Modifier.fillMaxSize())
            }
        }
    }
}
