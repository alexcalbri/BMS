package com.ideasdeveloper.bms

import com.ideasdeveloper.bms.app.core.i18n.AppLanguage
import com.ideasdeveloper.bms.app.core.i18n.tr
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.intl.Locale
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.savedstate.read
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.ideasdeveloper.bms.app.core.company.CompanyIdentityStore
import com.ideasdeveloper.bms.app.core.config.ClientConfigurationStore
import com.ideasdeveloper.bms.app.core.session.SessionStore
import com.ideasdeveloper.bms.app.core.theme.BMSTheme
import com.ideasdeveloper.bms.app.core.theme.ThemeStore
import com.ideasdeveloper.bms.app.features.auth.data.LoginApi
import com.ideasdeveloper.bms.app.features.auth.data.ServerPermission
import com.ideasdeveloper.bms.app.features.auth.data.can
import com.ideasdeveloper.bms.app.features.auth.data.isServerAdmin
import com.ideasdeveloper.bms.app.features.auth.data.isServerLevel
import com.ideasdeveloper.bms.app.features.auth.data.isServerOwner
import com.ideasdeveloper.bms.app.features.company.data.CompanyException
import com.ideasdeveloper.bms.app.features.company.data.CompanySwitch
import com.ideasdeveloper.bms.app.features.serveradmin.data.PasswordChangeRequiredCode
import com.ideasdeveloper.bms.app.features.serveradmin.data.TwoFactorSetupRequiredCode
import com.ideasdeveloper.bms.app.features.serveradmin.data.ServerAdminApi
import com.ideasdeveloper.bms.app.features.serveradmin.data.use
import com.ideasdeveloper.bms.app.features.serveradmin.ui.AuditLogScreen
import com.ideasdeveloper.bms.app.features.activitylog.ui.ActivityLogScreen
import com.ideasdeveloper.bms.app.features.assistant.ui.AssistantFloatingHost
import com.ideasdeveloper.bms.app.features.assistant.ui.AssistantServerScreen
import com.ideasdeveloper.bms.app.features.server.ui.ServerTranslationScreen
import com.ideasdeveloper.bms.app.features.serveradmin.ui.ForcedPasswordChangeScreen
import com.ideasdeveloper.bms.app.features.serveradmin.ui.ServerAdminsScreen
import com.ideasdeveloper.bms.app.features.auth.ui.LoginScreen
import com.ideasdeveloper.bms.app.features.auth.ui.ProfileDialog
import com.ideasdeveloper.bms.app.features.auth.ui.LastRecoveryCodeDialog
import com.ideasdeveloper.bms.app.features.auth.ui.RecoveryCodeUsedDialog
import com.ideasdeveloper.bms.app.features.auth.ui.TwoFactorNoticeDialog
import com.ideasdeveloper.bms.app.features.auth.ui.TwoFactorSetupRequiredScreen
import com.ideasdeveloper.bms.app.features.auth.data.AccountApi
import com.ideasdeveloper.bms.app.features.auth.data.LoginException
import com.ideasdeveloper.bms.app.features.auth.data.use
import com.ideasdeveloper.bms.app.features.company.ui.CompanyManagementScreen
import com.ideasdeveloper.bms.app.features.company.ui.CompanyProvisioningScreen
import com.ideasdeveloper.bms.app.features.server.ui.ServerModuleManagementScreen
import com.ideasdeveloper.bms.app.features.server.ui.ServerStaffScreen
import com.ideasdeveloper.bms.app.features.server.ui.ServerLogsScreen
import com.ideasdeveloper.bms.app.features.server.ui.ServerUpdateScreen
import com.ideasdeveloper.bms.app.features.dashboard.ui.DashboardScreen
import com.ideasdeveloper.bms.app.features.extensions.data.ExtensionTarget
import com.ideasdeveloper.bms.app.features.extensions.ui.ExtensionsScreen
import com.ideasdeveloper.bms.app.features.modules.ui.ServerDrivenModuleScreen
import com.ideasdeveloper.bms.app.features.modules.ui.ModuleDeepLinks
import com.ideasdeveloper.bms.app.features.notifications.ui.LocalNotificationNavigator
import com.ideasdeveloper.bms.app.features.notifications.ui.NotificationCenter
import com.ideasdeveloper.bms.app.features.settings.ui.SettingsScreen
import com.ideasdeveloper.bms.app.features.printing.ui.DevicePrintersScreen
import com.ideasdeveloper.bms.app.features.shell.ui.AppShellLayout
import com.ideasdeveloper.bms.app.features.shell.ui.ConfirmDialog
import com.ideasdeveloper.bms.app.features.shell.ui.SidebarController
import com.ideasdeveloper.bms.app.features.shell.ui.SidebarHome
import com.ideasdeveloper.bms.app.features.viewas.data.ViewAsFlow
import com.ideasdeveloper.bms.app.features.viewas.ui.LocalViewAsMenu
import com.ideasdeveloper.bms.app.features.viewas.ui.ViewAsBanner
import com.ideasdeveloper.bms.app.features.viewas.ui.ViewAsDialog
import com.ideasdeveloper.bms.app.features.viewas.ui.rememberViewAsMenu
import com.ideasdeveloper.bms.ui.UiAction
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiOpenModule
import com.ideasdeveloper.bms.navigation.NavRoute
import com.ideasdeveloper.bms.navigation.NavRoute.Companion.routeName

@Composable
// Orquesta la navegacion principal segun exista o no una sesion restaurada.
fun App(initialServerUrl: String = "") {
    // Idioma del dispositivo: solo se usa mientras no haya idioma guardado ni sesion.
    val deviceLanguageTag = Locale.current.language
    remember(deviceLanguageTag) { AppLanguage.useDeviceLanguage(deviceLanguageTag) }
    // Restaura la sesion y la identidad visual ANTES de que BMSTheme lea la marca: asi el primer frame ya sale con los colores
    // de la empresa y no se recompone todo el arbol (LocalAppColors es estatico). Los dos pasos son idempotentes.
    val restoredSession = remember {
        SessionStore.restore().also { CompanyIdentityStore.restore() }
    }
    BMSTheme {
        // Configuracion local y rutas.
        val navController = rememberNavController()
        val session by SessionStore.session.collectAsState()
        // Tras cerrar o vencer la sesion no se vuelve a usar la restaurada al iniciar.
        val currentSession = session
        val sessionExpired by SessionStore.expired.collectAsState()
        var confirmingLogout by remember { mutableStateOf(false) }
        // Sube cada vez que algo pide abrir el panel del asistente (la ruta antigua module/assistant).
        var assistantOpenRequest by remember { mutableStateOf(0) }
        var assistantOpenConversation by remember { mutableStateOf<String?>(null) }
        val scope = rememberCoroutineScope()
        // Barra lateral de navegacion (Core 0.19.0): su estado vive aqui, por encima de la navegacion, y se recrea solo con otro inicio de sesion
        // (login, sesion restaurada, cierre), no al cambiar de empresa (otro userId, misma persona) ni al ver como.
        val signIn by SessionStore.signIn.collectAsState()
        val backEntry by navController.currentBackStackEntryAsState()
        val currentRoute = backEntry?.destination?.route
        val sidebarController = remember(signIn.epoch) { SidebarController(signIn.userId) }
        // Con el cambio de contrasena o la verificacion en dos pasos pendientes no se pide ni se muestra el menu.
        val shellSession = currentSession?.takeIf { !it.mustChangePassword && !it.twoFactorSetupRequired }
        var clientConfiguration by remember { mutableStateOf(ClientConfigurationStore.load()) }
        // Trae los temas de los modulos instalados en el servidor configurado.
        LaunchedEffect(clientConfiguration?.serverUrl) { ThemeStore.refresh(clientConfiguration?.serverUrl) }
        // «Ver como otro usuario»: selector, salida en curso y entrada del menu de la cuenta (solo con permiso y fuera de una observacion).
        var viewAsDialog by remember { mutableStateOf(false) }
        var exitingViewAs by remember { mutableStateOf(false) }
        val viewAsMenu = rememberViewAsMenu(clientConfiguration?.serverUrl, shellSession) { viewAsDialog = true }
        val observing = currentSession?.viewAs != null

        // Regresa al dashboard limpiando pantallas duplicadas de la pila.
        fun openDashboard() {
            navController.navigate("dashboard") {
                popUpTo("dashboard") {
                    inclusive = true
                }
                launchSingleTop = true
            }
        }

        // Deja solo la pantalla de login en la pila, sin importar desde donde se llegue.
        fun openLogin() {
            navController.navigate("login") {
                popUpTo(navController.graph.id) {
                    inclusive = true
                }
                launchSingleTop = true
            }
        }

        // Abre la pantalla de un modulo. Desde otra pantalla de modulo la reemplaza (se vuelve a crear para tomar el enlace
        // pendiente); desde cualquier otra no apila dos veces el mismo destino.
        fun openModuleRoute(moduleId: String) {
            val onModule = navController.currentDestination?.route == "module/{moduleId}"
            navController.navigate("module/$moduleId") {
                launchSingleTop = !onModule
                if (onModule) popUpTo("module/{moduleId}") { inclusive = true }
            }
        }

        // Una funcion de la barra lateral: abre su modulo ejecutando la accion (UiNavigate = pantalla y parametros);
        // sin accion abre el modulo como siempre.
        fun openSidebarFunction(moduleId: String, action: UiAction?) {
            val navigate = action as? UiNavigate
            if (navigate != null) ModuleDeepLinks.open(UiOpenModule(moduleId, navigate.screen, navigate.params)) else ModuleDeepLinks.clear()
            openModuleRoute(moduleId)
        }

        // Sale de la observacion y vuelve a la sesion de origen; sin origen (observacion restaurada) la sesion se cerro y se va al login.
        fun exitViewAs() {
            if (exitingViewAs) return
            exitingViewAs = true
            scope.launch {
                val restored = try {
                    ViewAsFlow.exit(clientConfiguration?.serverUrl)
                } finally {
                    exitingViewAs = false
                }
                if (!restored) openLogin()
            }
        }

        // Cierra la sesion: primero avisa al servidor para invalidar el token (best-effort), luego limpia local.
        // [serverUrl] se captura antes de borrar la configuracion local para no perder la llamada al servidor.
        fun logout(serverUrl: String? = clientConfiguration?.serverUrl) {
            val current = SessionStore.session.value
            // Durante una observacion nunca se cierra ni se borra la sesion de origen: se sale de la observacion.
            if (current?.viewAs != null) {
                exitViewAs()
                return
            }
            val url = serverUrl
            if (current != null && !url.isNullOrBlank()) {
                scope.launch {
                    try {
                        val api = LoginApi(url)
                        try {
                            api.logout(current.companyCode, current.accessToken)
                        } finally {
                            api.close()
                        }
                    } catch (exception: CancellationException) {
                        throw exception
                    } catch (_: IllegalArgumentException) {
                        // URL malformada: no hay servidor al que avisar, se limpia solo lo local.
                    }
                }
            }
            SessionStore.clear()
            openLogin()
        }

        // Los botones de "Cerrar sesion" primero piden confirmacion.
        fun requestLogout() {
            confirmingLogout = true
        }

        // Cierra la sesion cuando vence el token aunque el usuario no haga ninguna peticion.
        LaunchedEffect(session) {
            if (session == null) return@LaunchedEffect
            val remaining = SessionStore.remaining() ?: return@LaunchedEffect
            delay(remaining)
            SessionStore.expire()
        }

        // Al entrar en una observacion o al salir de ella (tambien cuando termina sola) todo se recarga como esa sesion: de vuelta al inicio.
        var wasObserving by remember { mutableStateOf(observing) }
        LaunchedEffect(observing) {
            if (observing == wasObserving) return@LaunchedEffect
            wasObserving = observing
            if (SessionStore.session.value != null) openDashboard()
        }

        // Una observacion restaurada al abrir la app: se comprueba en el servidor que sigue activa (si no, de vuelta al login).
        LaunchedEffect(Unit) {
            val url = clientConfiguration?.serverUrl ?: return@LaunchedEffect
            if (restoredSession?.viewAs != null) ViewAsFlow.verifyRestored(url)
        }

        // Sesion vencida (por tiempo o rechazada por el servidor): de vuelta al login, que muestra el aviso.
        LaunchedEffect(sessionExpired) {
            if (sessionExpired) {
                confirmingLogout = false
                openLogin()
            }
        }

        // Sin sesion no queda nada del centro de notificaciones (la campana deja de actualizarse sola).
        LaunchedEffect(session == null) {
            if (session == null) {
                NotificationCenter.clear()
                ModuleDeepLinks.clear()
            }
        }

        // Los permisos de un administrador del servidor cambian en cualquier momento: se leen del servidor
        // al abrir la sesion (una sesion restaurada no los guarda) y asi tambien se conoce el cambio obligatorio de contrasena.
        LaunchedEffect(currentSession?.accessToken, clientConfiguration?.serverUrl) {
            val active = currentSession ?: return@LaunchedEffect
            val url = clientConfiguration?.serverUrl ?: return@LaunchedEffect
            if (!active.isServerAdmin) return@LaunchedEffect
            try {
                val me = ServerAdminApi(url).use { api -> api.me(active.accessToken) }
                SessionStore.update {
                    it.copy(
                        serverPermissions = me.permissions,
                        serverCompanies = if (me.allCompanies) null else me.companies,
                        mustChangePassword = me.mustChangePassword,
                    )
                }
                // El dueno puede exigir la verificacion en dos pasos a los administradores despues de que este entro (o la sesion
                // se restauro): se consulta el estado para mostrar la activacion. Con cambio de contrasena pendiente se espera.
                if (!me.mustChangePassword) {
                    try {
                        val twoFactor = AccountApi(url).use { api -> api.twoFactorStatus(active.accessToken, null) }
                        if (twoFactor != null) {
                            SessionStore.update { it.copy(twoFactorSetupRequired = twoFactor.requiredByServer && !twoFactor.enabled) }
                        }
                    } catch (_: LoginException) {
                        // Sin estado no se bloquea: el servidor responde 403 TWO_FACTOR_SETUP_REQUIRED cuando corresponde.
                    }
                }
            } catch (exception: CompanyException) {
                if (exception.code == PasswordChangeRequiredCode) SessionStore.update { it.copy(mustChangePassword = true) }
                if (exception.code == TwoFactorSetupRequiredCode) SessionStore.update { it.copy(twoFactorSetupRequired = true) }
            }
        }

        // Define las rutas activas de la app y decide la pantalla inicial. Los clics en las
        // notificaciones abren la pantalla de su modulo con la misma navegacion de los enlaces entre modulos.
        CompositionLocalProvider(
            LocalNotificationNavigator provides { action ->
                // Notificacion del asistente: abre su panel (en la conversacion indicada) en lugar de una pantalla.
                if (action.moduleId == "assistant") {
                    assistantOpenConversation = (action.params["conversationId"] ?: action.params["id"])?.takeIf { it.isNotBlank() }
                    assistantOpenRequest++
                } else {
                    ModuleDeepLinks.open(action)
                    openModuleRoute(action.moduleId)
                }
            },
            LocalViewAsMenu provides viewAsMenu,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
            // Aviso fijo y permanente mientras se ve la app como otro usuario (arriba de todo, tambien en movil).
            currentSession?.viewAs?.let { info -> ViewAsBanner(info = info, exiting = exitingViewAs, onExit = ::exitViewAs) }
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                AppShellLayout(
                    controller = sidebarController,
                    showSidebar = shellSession != null && (currentRoute == "dashboard" || currentRoute == "module/{moduleId}"),
                    atHome = currentRoute == "dashboard",
                    serverUrl = clientConfiguration?.serverUrl,
                    session = shellSession,
                    onOpenFunction = { moduleId, action -> openSidebarFunction(moduleId, action) },
                    onCompanySwitched = { clientConfiguration = ClientConfigurationStore.load() },
                    onOpenHome = { openDashboard() },
                    onOpenAdmin = { moduleId -> navController.navigate("module/$moduleId") },
                ) {
                    NavHost(
                        navController = navController,
                        startDestination = if (restoredSession == null) "login" else "dashboard"
                    ) {
                        composable("login") {
                            LoginScreen(
                                initialServerUrl = initialServerUrl,
                                onLoginSuccess = {
                                    // Recarga la configuracion guardada por el login antes de entrar al dashboard.
                                    clientConfiguration = ClientConfigurationStore.load()
                                    navController.navigate("dashboard") {
                                        popUpTo("login") {
                                            inclusive = true
                                        }
                                        launchSingleTop = true
                                    }
                                },
                            )
                        }
                        composable("dashboard") {
                            // Muestra el punto de entrada autenticado con los modulos disponibles.
                            DashboardScreen(
                                session = currentSession,
                                serverUrl = clientConfiguration?.serverUrl,
                                onNavigateTo = { route -> navController.navigate(route.routeName()) },
                                onLogout = ::requestLogout,
                                // La configuracion guardada ahora apunta a la otra empresa.
                                onCompanySwitched = { clientConfiguration = ClientConfigurationStore.load() },
                                // Los modulos se abren desde la barra lateral y el inicio muestra su propio contenido (cargando, error o resumenes).
                                homeContent = { SidebarHome(sidebarController) },
                                viewingAll = sidebarController.viewingAll,
                            )
                        }
                        composable("module/{moduleId}") { backStackEntry ->
                            val moduleId = backStackEntry.arguments?.read {
                                getStringOrNull("moduleId")
                            }.orEmpty()
                            val moduleName = moduleId.toModuleTitle()
                            // La administracion de Empresa usa pantallas propias para dueno del servidor y dueno del negocio.
                            if (moduleId == "server-modules" && (currentSession.can(ServerPermission.ModulesView) || currentSession.can(ServerPermission.ExtensionsInstall))) {
                                ServerModuleManagementScreen(
                                    serverUrl = clientConfiguration?.serverUrl,
                                    session = currentSession,
                                    onSettings = { navController.navigate(NavRoute.Settings.routeName()) },
                                    onLogout = ::requestLogout,
                                    onReturnToDashboard = ::openDashboard,
                                )
                            } else if (moduleId == "server-staff" && currentSession.can(ServerPermission.Workspace)) {
                                ServerStaffScreen(
                                    serverUrl = clientConfiguration?.serverUrl,
                                    session = currentSession,
                                    onSettings = { navController.navigate(NavRoute.Settings.routeName()) },
                                    onLogout = ::requestLogout,
                                    onReturnToDashboard = ::openDashboard,
                                )
                            } else if (moduleId == "server-logs" && currentSession.can(ServerPermission.LogsView)) {
                                ServerLogsScreen(
                                    serverUrl = clientConfiguration?.serverUrl,
                                    session = currentSession,
                                    onSettings = { navController.navigate(NavRoute.Settings.routeName()) },
                                    onLogout = ::requestLogout,
                                    onReturnToDashboard = ::openDashboard,
                                )
                            } else if (moduleId == "server-update" && currentSession.can(ServerPermission.CoreUpdate)) {
                                ServerUpdateScreen(
                                    serverUrl = clientConfiguration?.serverUrl,
                                    session = currentSession,
                                    onSettings = { navController.navigate(NavRoute.Settings.routeName()) },
                                    onLogout = ::requestLogout,
                                    onReturnToDashboard = ::openDashboard,
                                )
                            } else if (moduleId == "server-admins" && currentSession.isServerOwner) {
                                // Solo el dueno del servidor gestiona administradores.
                                ServerAdminsScreen(
                                    serverUrl = clientConfiguration?.serverUrl,
                                    session = currentSession,
                                    onSettings = { navController.navigate(NavRoute.Settings.routeName()) },
                                    onLogout = ::requestLogout,
                                    onReturnToDashboard = ::openDashboard,
                                )
                            } else if (moduleId == "server-audit" && currentSession.can(ServerPermission.AuditView)) {
                                AuditLogScreen(
                                    serverUrl = clientConfiguration?.serverUrl,
                                    session = currentSession,
                                    onSettings = { navController.navigate(NavRoute.Settings.routeName()) },
                                    onLogout = ::requestLogout,
                                    onReturnToDashboard = ::openDashboard,
                                )
                            } else if (moduleId == "server-assistant" && currentSession.can(ServerPermission.AssistantManage)) {
                                AssistantServerScreen(
                                    serverUrl = clientConfiguration?.serverUrl,
                                    session = currentSession,
                                    onSettings = { navController.navigate(NavRoute.Settings.routeName()) },
                                    onLogout = ::requestLogout,
                                    onReturnToDashboard = ::openDashboard,
                                )
                            } else if (moduleId == "server-translation" && currentSession.can(ServerPermission.TranslationManage)) {
                                ServerTranslationScreen(
                                    serverUrl = clientConfiguration?.serverUrl,
                                    session = currentSession,
                                    onSettings = { navController.navigate(NavRoute.Settings.routeName()) },
                                    onLogout = ::requestLogout,
                                    onReturnToDashboard = ::openDashboard,
                                )
                            } else if (moduleId == "assistant") {
                                // El chat ya no es una pantalla: es el boton flotante (AssistantFloatingHost). Esta ruta, por si algun
                                // enlace antiguo la usa, abre su panel y deja la pantalla de la que se venia.
                                OpenAssistantEffect(onOpen = { assistantOpenConversation = null; assistantOpenRequest++ }, onDone = { navController.popBackStack() })
                            } else if (moduleId == "company-activity") {
                                // Registro de actividad de la empresa: solo sesiones de empresa; el servidor decide con 403 si no hay permiso.
                                if (currentSession.isServerLevel || currentSession?.companyCode == null) {
                                    ReturnToDashboardEffect(onReturn = ::openDashboard)
                                } else {
                                    ActivityLogScreen(
                                        serverUrl = clientConfiguration?.serverUrl,
                                        session = currentSession,
                                        onSettings = { navController.navigate(NavRoute.Settings.routeName()) },
                                        onLogout = ::requestLogout,
                                        onReturnToDashboard = ::openDashboard,
                                    )
                                }
                            } else if (currentSession.isServerLevel && (moduleId in ServerOnlyScreens || (moduleId == "empresa" && !currentSession.can(ServerPermission.CompaniesView)))) {
                                // Pantalla del servidor para la que la sesion ya no tiene permiso (por ejemplo, se lo quitaron): vuelve al inicio.
                                ReturnToDashboardEffect(onReturn = ::openDashboard)
                            } else if (moduleId == "empresa") {
                                if (currentSession.isServerLevel) {
                                    CompanyProvisioningScreen(
                                        serverUrl = clientConfiguration?.serverUrl,
                                        session = currentSession,
                                        onSettings = { navController.navigate(NavRoute.Settings.routeName()) },
                                        onLogout = ::requestLogout,
                                        onReturnToDashboard = ::openDashboard,
                                    )
                                } else {
                                    CompanyManagementScreen(
                                        serverUrl = clientConfiguration?.serverUrl,
                                        session = currentSession,
                                        onSettings = { navController.navigate(NavRoute.Settings.routeName()) },
                                        onLogout = ::requestLogout,
                                        onReturnToDashboard = ::openDashboard,
                                    )
                                }
                            } else {
                                // Los demas modulos se renderizan desde metadata recibida del servidor.
                                ServerDrivenModuleScreen(
                                    moduleId = moduleId,
                                    serverUrl = clientConfiguration?.serverUrl,
                                    session = currentSession,
                                    fallbackTitle = moduleName,
                                    onSettings = { navController.navigate(NavRoute.Settings.routeName()) },
                                    onLogout = ::requestLogout,
                                    onReturnToDashboard = ::openDashboard,
                                    onCompanySwitched = { clientConfiguration = ClientConfigurationStore.load() },
                                    onOpenModule = { action ->
                                        ModuleDeepLinks.open(action)
                                        navController.navigate("module/${action.moduleId}")
                                    },
                                    // Entrada "Extensiones" de la Configuracion del modulo.
                                    onOpenExtensions = { id -> navController.navigate(NavRoute.ModuleExtensions(id).routeName()) },
                                    // Aviso de una impresion que no salio: lleva a «Impresoras de este equipo».
                                    onOpenPrinters = { navController.navigate(NavRoute.SettingsPrinters.routeName()) },
                                )
                            }
                        }
                        composable("module/{moduleId}/extensions") { backStackEntry ->
                            val moduleId = backStackEntry.arguments?.read {
                                getStringOrNull("moduleId")
                            }.orEmpty()
                            val serverOwner = currentSession.isServerLevel
                            // El business owner trabaja en su empresa; el server owner en el espacio del servidor.
                            val companyCode = currentSession?.companyCode ?: currentSession?.workspaceCompanyCode
                            if (companyCode != null) {
                                ExtensionsScreen(
                                    serverUrl = clientConfiguration?.serverUrl,
                                    session = currentSession,
                                    target = ExtensionTarget(companyCode, asServerOwner = serverOwner),
                                    companyName = null,
                                    moduleId = moduleId,
                                    onSettings = { navController.navigate(NavRoute.Settings.routeName()) },
                                    onLogout = ::requestLogout,
                                    // Vuelve al modulo (su Configuracion), no al inicio.
                                    onClose = { navController.popBackStack() },
                                )
                            }
                        }
                        composable(NavRoute.SettingsPrinters.routeName()) {
                            DevicePrintersScreen(
                                configuration = clientConfiguration,
                                session = currentSession,
                                onSettings = { navController.navigate(NavRoute.Settings.routeName()) },
                                onLogout = ::requestLogout,
                                onClose = { navController.popBackStack() },
                            )
                        }
                        composable("settings") {
                            SettingsScreen(
                                configuration = clientConfiguration,
                                session = currentSession,
                                onLogout = ::requestLogout,
                                onReturnToDashboard = ::openDashboard,
                                onOpenPrinters = { navController.navigate(NavRoute.SettingsPrinters.routeName()) },
                                onClearLocalConfiguration = {
                                    // Durante una observacion no se borra la configuracion: solo se sale de ella.
                                    if (observing) {
                                        exitViewAs()
                                        return@SettingsScreen
                                    }
                                    // Captura la URL antes de borrarla para que logout avise al servidor.
                                    val serverUrl = clientConfiguration?.serverUrl
                                    ClientConfigurationStore.clear()
                                    CompanyIdentityStore.clear()
                                    clientConfiguration = null
                                    logout(serverUrl)
                                },
                            )
                        }
                    }
                }
                // Boton flotante del asistente sobre todas las pantallas de la sesion iniciada (se oculta si el servidor no lo
                // tiene o no debe verse). Su estado vive aqui, por encima de la navegacion; con otra sesion o empresa se recrea.
                // Con «ver como» el servidor rechaza el asistente: el boton no se muestra.
                if (currentSession != null && !currentSession.mustChangePassword && !currentSession.twoFactorSetupRequired && currentSession.viewAs == null) {
                    AssistantFloatingHost(
                        serverUrl = clientConfiguration?.serverUrl,
                        session = currentSession,
                        openRequest = assistantOpenRequest,
                        openConversationId = assistantOpenConversation,
                        onOpenServerSettings = {
                            navController.navigate("module/server-assistant") {
                                launchSingleTop = true
                            }
                        },
                    )
                }
                // Bloquea toda la app hasta que el administrador cambie su contrasena inicial.
                if (currentSession != null && currentSession.mustChangePassword) {
                    ForcedPasswordChangeScreen(
                        serverUrl = clientConfiguration?.serverUrl,
                        accessToken = currentSession.accessToken,
                        onLogout = ::requestLogout,
                    )
                }
                // Despues del cambio de contrasena, bloquea la app hasta que el administrador active la verificacion en dos pasos
                // cuando el dueno del servidor se la exige.
                if (currentSession != null && currentSession.twoFactorSetupRequired && !currentSession.mustChangePassword) {
                    TwoFactorSetupRequiredScreen(
                        serverUrl = clientConfiguration?.serverUrl,
                        session = currentSession,
                        onLogout = ::requestLogout,
                    )
                }
            }
            }
        }

        // Mientras se observa a otro usuario no se muestran los dialogos obligatorios de su cuenta (perfil, codigos de recuperacion,
        // avisos de dos pasos): taparian la banda con «Salir» y su guardado se rechaza por solo lectura.
        // Usuarios creados antes de que nombre y correo fueran obligatorios los completan antes de seguir.
        currentSession?.takeIf { !it.profileComplete && it.viewAs == null }?.let { incomplete ->
            ProfileDialog(
                serverUrl = clientConfiguration?.serverUrl,
                session = incomplete,
                required = true,
                onSaved = { profile -> SessionStore.update { it.copy(displayName = profile.displayName, email = profile.email, profileComplete = profile.profileComplete) } },
                onDismiss = {},
                onLogout = ::requestLogout,
            )
        }

        // Aviso de que el segundo paso se hizo con un codigo de recuperacion (cuantos quedan).
        currentSession?.takeIf { it.recoveryCodeUsed && it.viewAs == null }?.let { used ->
            val clear = { SessionStore.update { it.copy(recoveryCodeUsed = false, recoveryCodesLeft = null, lastRecoveryCodeUsed = false) } }
            if (used.lastRecoveryCodeUsed || used.recoveryCodesLeft == 0) {
                LastRecoveryCodeDialog(serverUrl = clientConfiguration?.serverUrl, session = used, onDismiss = { clear() })
            } else {
                RecoveryCodeUsedDialog(codesLeft = used.recoveryCodesLeft, onDismiss = { clear() })
            }
        }

        // El servidor exige haber iniciado sesion con el codigo de dos pasos para cambiar de empresa o volver al servidor.
        val reauthMessage by CompanySwitch.reauthRequired.collectAsState()
        reauthMessage?.let { message ->
            AlertDialog(
                onDismissRequest = { CompanySwitch.clearReauthRequired() },
                title = { Text(tr("Vuelve a iniciar sesión")) },
                text = { Text(message) },
                confirmButton = {
                    TextButton(onClick = {
                        CompanySwitch.clearReauthRequired()
                        logout()
                    }) { Text(tr("Cerrar sesión e iniciar de nuevo")) }
                },
                dismissButton = { TextButton(onClick = { CompanySwitch.clearReauthRequired() }) { Text(tr("Cancelar")) } },
            )
        }

        // Selector de «Ver como otro usuario».
        if (viewAsDialog && currentSession != null && !observing) {
            ViewAsDialog(serverUrl = clientConfiguration?.serverUrl, session = currentSession, onDismiss = { viewAsDialog = false })
        }

        // La observacion termino sola (caduco o el servidor la cerro): se volvio a la sesion de origen.
        val viewAsEnded by SessionStore.viewAsEnded.collectAsState()
        if (viewAsEnded && currentSession != null) {
            AlertDialog(
                onDismissRequest = { SessionStore.acknowledgeViewAsEnded() },
                title = { Text(tr("La observación terminó")) },
                text = { Text(tr("Has vuelto a tu sesión.")) },
                confirmButton = { TextButton(onClick = { SessionStore.acknowledgeViewAsEnded() }) { Text(tr("Entendido")) } },
            )
        }

        // Recuperacion por correo: la verificacion en dos pasos quedo desactivada y/o se cancelo una recuperacion en curso.
        currentSession?.takeIf { (it.twoFactorDisabled || it.emailRecoveryCancelled) && it.viewAs == null }?.let { notice ->
            TwoFactorNoticeDialog(
                twoFactorDisabled = notice.twoFactorDisabled,
                emailRecoveryCancelled = notice.emailRecoveryCancelled,
                onDismiss = { SessionStore.update { it.copy(twoFactorDisabled = false, emailRecoveryCancelled = false) } },
            )
        }

        // Va al final para quedar encima del dialogo de perfil obligatorio.
        if (confirmingLogout && currentSession != null) {
            ConfirmDialog(
                title = tr("Cerrar sesión"),
                message = tr("Se cerrará tu sesión en este dispositivo y tendrás que volver a iniciar sesión. Los cambios que no hayas guardado se perderán."),
                confirmLabel = tr("Cerrar sesión"),
                onConfirm = {
                    confirmingLogout = false
                    logout()
                },
                onDismiss = { confirmingLogout = false },
            )
        }
    }
}

// Pantallas nativas del servidor: solo existen para sesiones del nivel servidor y segun sus permisos.
private val ServerOnlyScreens = setOf("server-modules", "server-staff", "server-logs", "server-update", "server-admins", "server-audit", "server-assistant")

@Composable
// Regresa al dashboard en cuanto se muestra; sustituye a una pantalla a la que la sesion ya no tiene acceso.
private fun ReturnToDashboardEffect(onReturn: () -> Unit) {
    LaunchedEffect(Unit) { onReturn() }
}

@Composable
// Abre el panel del asistente en cuanto se muestra y sale de la ruta.
private fun OpenAssistantEffect(onOpen: () -> Unit, onDone: () -> Unit) {
    LaunchedEffect(Unit) {
        onOpen()
        onDone()
    }
}

// Convierte ids de modulo en titulos legibles para las pantallas internas.
private fun String.toModuleTitle(): String = when (this) {
    "empresa" -> tr("Empresa")
    "server-modules" -> tr("Módulos del servidor")
    "server-staff" -> tr("Empresa del servidor")
    "server-logs" -> tr("Errores del servidor")
    "server-update" -> tr("Actualizar servidor")
    "server-admins" -> tr("Administradores del servidor")
    "server-audit" -> tr("Registro de auditoría")
    "company-activity" -> tr("Registro de actividad")
    "assistant" -> tr("Asistente")
    "server-assistant" -> tr("Asistente del servidor")
    "clientes" -> tr("Clientes")
    else -> replace("-", " ")
        .replace("_", " ")
        .split(" ")
        .filter { it.isNotBlank() }
        .joinToString(" ") { segment ->
            segment.replaceFirstChar { char -> char.uppercase() }
        }
}
