package com.ideasdeveloper.bms.app.features.modules.ui

import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.theme.accentButtonColors
import com.ideasdeveloper.bms.app.core.version.ClientVersion
import com.ideasdeveloper.bms.app.core.version.isAppOlderThan
import androidx.compose.foundation.layout.widthIn
import com.ideasdeveloper.bms.app.core.layout.AdaptiveLayout
import com.ideasdeveloper.bms.app.core.layout.ContentWidth
import com.ideasdeveloper.bms.app.core.layout.contentWidth
import com.ideasdeveloper.bms.app.features.shell.ui.CollapsibleSection
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.ideasdeveloper.bms.app.core.ui.CopyableCode
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import com.ideasdeveloper.bms.app.core.ui.DateFieldPicker
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ideasdeveloper.bms.app.core.company.CompanyIdentityStore
import com.ideasdeveloper.bms.app.features.company.data.CompanyException
import com.ideasdeveloper.bms.app.features.company.data.CompanySwitch
import com.ideasdeveloper.bms.app.features.company.data.OwnedCompany
import com.ideasdeveloper.bms.app.features.company.data.SwitchTargetsResponse
import com.ideasdeveloper.bms.app.features.auth.data.LoginResponse
import com.ideasdeveloper.bms.app.features.auth.data.ServerPermission
import com.ideasdeveloper.bms.app.features.auth.data.can
import com.ideasdeveloper.bms.app.features.modules.data.CreateCustomerFieldRequest
import com.ideasdeveloper.bms.app.features.modules.data.CreateCustomerRequest
import com.ideasdeveloper.bms.app.features.modules.data.CustomerFieldResponse
import com.ideasdeveloper.bms.app.features.modules.data.CustomerResponse
import com.ideasdeveloper.bms.app.features.modules.data.ModuleApi
import com.ideasdeveloper.bms.app.features.modules.data.ModuleDefinition
import com.ideasdeveloper.bms.app.features.modules.data.ModuleException
import com.ideasdeveloper.bms.app.features.shell.data.StartupProbes
import com.ideasdeveloper.bms.app.features.shell.ui.AuthenticatedScreen
import com.ideasdeveloper.bms.app.features.shell.ui.AuthenticatedTopBar
import com.ideasdeveloper.bms.app.features.shell.ui.ClosableView
import com.ideasdeveloper.bms.app.features.shell.ui.TopBarMenuItem
import com.ideasdeveloper.bms.app.features.shell.ui.toComposeColor
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ideasdeveloper.bms.ui.ModuleUiEntry
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiOpenModule
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import com.ideasdeveloper.bms.app.features.customers.ui.CustomerServerDrivenContent

@Composable
// Renderiza un modulo generico usando metadata servida por el backend.
fun ServerDrivenModuleScreen(
    moduleId: String,
    serverUrl: String?,
    session: LoginResponse?,
    fallbackTitle: String,
    onSettings: () -> Unit,
    onLogout: () -> Unit,
    onReturnToDashboard: () -> Unit,
    onCompanySwitched: () -> Unit,
    modifier: Modifier = Modifier,
    // Abre una pantalla de otro modulo (UiOpenModule), por ejemplo el lead del CRM de un cliente.
    onOpenModule: (UiOpenModule) -> Unit = {},
    // Abre la pantalla nativa de extensiones de un modulo (entrada de su Configuracion).
    onOpenExtensions: (String) -> Unit = {},
    onOpenPrinters: () -> Unit = {},
) {
    val companyIdentity = remember { CompanyIdentityStore.current() }
    // Pantalla pedida por otro modulo al abrir este (ModuleDeepLinks).
    val deepLink = remember(moduleId) { ModuleDeepLinks.take(moduleId) }
    val colors = AppTheme.colors
    val primaryColor = colors.accent
    var metadata by remember(moduleId) { mutableStateOf<ModuleDefinition?>(null) }
    var error by remember(moduleId) { mutableStateOf<String?>(null) }
    var loading by remember(moduleId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val switchCompanyCode = session?.companyCode
    val canSwitchCompany = session.can(ServerPermission.CompaniesEnter) ||
        (session?.role == "business_owner" && switchCompanyCode != null)
    var switchTargets by remember(serverUrl, session?.accessToken, switchCompanyCode) {
        mutableStateOf<SwitchTargetsResponse?>(null)
    }
    var switchMessage by remember { mutableStateOf<String?>(null) }
    var switchingCompany by remember { mutableStateOf(false) }

    LaunchedEffect(serverUrl, session?.accessToken, switchCompanyCode, canSwitchCompany) {
        switchTargets = null
        switchMessage = null
        if (!canSwitchCompany) return@LaunchedEffect
        val activeServerUrl = serverUrl ?: return@LaunchedEffect
        val activeSession = session ?: return@LaunchedEffect
        try {
            // El panel pide lo mismo a la vez: StartupProbes lo hace una sola vez.
            switchTargets = StartupProbes.switchTargets(activeServerUrl, activeSession, switchCompanyCode)
        } catch (exception: CompanyException) {
            switchMessage = exception.message ?: tr("No se pudieron cargar las empresas.")
        }
    }

    fun switchTo(target: OwnedCompany?) {
        val activeServerUrl = serverUrl ?: return
        val activeSession = session ?: return
        switchingCompany = true
        switchMessage = tr("Entrando a {0}...", target?.name ?: switchTargets?.serverName ?: tr("el servidor"))
        scope.launch {
            val failure = CompanySwitch.switchTo(activeServerUrl, activeSession, target)
            switchingCompany = false
            switchMessage = failure
            if (failure == null) {
                onCompanySwitched()
                // La pantalla abierta era de la empresa anterior: al inicio de la nueva.
                onReturnToDashboard()
            }
        }
    }

    val titleMenu = switchTargets?.takeIf { !switchingCompany }?.let { targets ->
        buildList {
            targets.serverName?.let { name ->
                add(TopBarMenuItem(name, caption = tr("Servidor"), current = switchCompanyCode == null) { switchTo(null) })
            }
            targets.companies.forEach { company ->
                add(TopBarMenuItem(company.name, caption = company.code, current = company.code == switchCompanyCode) { switchTo(company) })
            }
        }.takeIf { items -> items.any { !it.current } }
    }.orEmpty()

    LaunchedEffect(moduleId, serverUrl) {
        val activeServerUrl = serverUrl
        if (activeServerUrl == null) {
            error = tr("No hay URL de servidor configurada.")
            return@LaunchedEffect
        }
        loading = true
        error = null
        try {
            metadata = ModuleApi(activeServerUrl).use { it.metadata(moduleId) }
        } catch (exception: ModuleException) {
            error = exception.message
        } finally {
            loading = false
        }
    }

    val definition = metadata
    val ui = definition?.ui
    // El server_owner usa los modulos en el espacio del servidor.
    val companyCode = session?.companyCode ?: session?.workspaceCompanyCode
    val callContext = remember(serverUrl, session?.accessToken, companyCode) {
        if (serverUrl != null && session != null && companyCode != null) ModuleCallContext(serverUrl, session.accessToken, companyCode) else null
    }

    // Un modulo de empresa abierto sin empresa (la sesion paso al servidor): no hay nada que mostrar aqui, se vuelve al panel.
    LaunchedEffect(ui != null, companyCode == null) {
        if (ui != null && companyCode == null) onReturnToDashboard()
    }

    // El modulo pide una app mas nueva que esta: se avisa en lugar de mostrar su interfaz.
    val appTooOld = remember(definition?.minAppVersion) { isAppOlderThan(definition?.minAppVersion) }
    if (definition != null && appTooOld) {
        AuthenticatedScreen(
            modifier = modifier.background(colors.screenBrush),
            topBar = {
                AuthenticatedTopBar(
                    title = definition.displayName,
                    subtitle = switchMessage ?: definition.description,
                    primaryColor = primaryColor,
                    onReturnToDashboard = onReturnToDashboard,
                    onSettings = onSettings,
                    onLogout = onLogout,
                    titleMenu = titleMenu,
                )
            },
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(16.dp)
                    .contentWidth(ContentWidth.Max, 0.9f)
                    .background(colors.surface, RoundedCornerShape(18.dp))
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = tr("Este módulo necesita la app {0} o superior. Tu app es {1}. Actualiza la app.", definition.minAppVersion, ClientVersion),
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.text,
                )
                Button(onClick = onReturnToDashboard, colors = accentButtonColors()) {
                    Text(tr("Volver al inicio"))
                }
            }
        }
        return
    }

    if (ui != null && callContext != null && (ui.type == "native" || ui.type == "web")) {
        // Los modulos con interfaz propia ocupan toda la pantalla debajo de la barra superior.
        AuthenticatedScreen(
            modifier = modifier.background(colors.screenBrush),
            topBar = {
                AuthenticatedTopBar(
                    title = definition?.displayName ?: fallbackTitle,
                    subtitle = switchMessage ?: definition?.description,
                    primaryColor = primaryColor,
                    onReturnToDashboard = onReturnToDashboard,
                    onSettings = onSettings,
                    onLogout = onLogout,
                    titleMenu = titleMenu,
                )
            },
        ) {
            // El modulo se muestra como un panel con la X en su esquina superior derecha.
            ClosableView(
                onClose = onReturnToDashboard,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxHeight()
                    // Todo el ancho menos el margen: el pipeline muestra tantas etapas como quepan.
                    .fillMaxWidth()
                    .padding(
                        start = if (AdaptiveLayout.roomy) 12.dp else 16.dp,
                        end = if (AdaptiveLayout.roomy) 12.dp else 16.dp,
                        bottom = if (AdaptiveLayout.roomy) 12.dp else 16.dp,
                    ),
            ) {
                val panel = Modifier.fillMaxSize().clip(RoundedCornerShape(18.dp))
                if (ui.type == "native") {
                    NativeModuleHost(ui, callContext, primaryColor, panel, initial = deepLink, onOpenModule = onOpenModule, onOpenExtensions = onOpenExtensions, onOpenPrinters = onOpenPrinters)
                } else {
                    // Los navegadores embebidos se dibujan encima de Compose: se deja aire para que no tapen la X.
                    WebModuleHost(moduleId, callContext, primaryColor, Modifier.padding(top = 20.dp).then(panel))
                }
            }
        }
        return
    }

    AuthenticatedScreen(
        modifier = modifier.background(colors.screenBrush),
        topBar = {
            AuthenticatedTopBar(
                title = metadata?.displayName ?: fallbackTitle,
                subtitle = switchMessage ?: metadata?.views?.firstOrNull()?.title,
                primaryColor = primaryColor,
                onReturnToDashboard = onReturnToDashboard,
                onSettings = onSettings,
                onLogout = onLogout,
                titleMenu = titleMenu,
            )
        },
    ) {
        // La vista empieza debajo de la barra superior y lleva la X en su esquina superior derecha.
        ClosableView(
            onClose = onReturnToDashboard,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(bottom = 16.dp)
                .contentWidth(ContentWidth.Max, 0.9f),
        ) {
            // Clientes dibuja una lista larga: la LazyColumn hace el desplazamiento, sin scroll exterior anidado.
            val customersList = !loading && error == null && metadata != null && moduleId == "clientes"
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (customersList) Modifier else Modifier.verticalScroll(rememberScrollState())),
                color = AppTheme.colors.surface,
                shape = MaterialTheme.shapes.medium,
            ) {
                if (customersList) CustomerServerDrivenContent(
                    serverUrl = serverUrl,
                    session = session,
                    primaryColor = primaryColor,
                    onOpenModule = onOpenModule,
                    onReturnToDashboard = onReturnToDashboard,
                    // "Abrir ficha" desde otro modulo (el lead del CRM) abre la ficha del cliente.
                    initialProfileId = deepLink?.takeIf { it.screen == "customer" }?.params?.get("id"),
                ) else Column(
                    modifier = Modifier.padding(AdaptiveLayout.screenPadding - 2.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    when {
                        loading -> CircularProgressIndicator(color = AppTheme.colors.accentText)
                        error != null -> Text(error.orEmpty(), color = AppTheme.colors.danger)
                        metadata != null && ui != null && callContext == null -> Text(
                            tr("Este módulo requiere iniciar sesión en una empresa."),
                            color = AppTheme.colors.danger,
                        )
                        metadata != null && ui != null -> Text(
                            tr("Este módulo usa un tipo de interfaz ({0}) que esta versión de la app no conoce.", ui.type),
                            color = AppTheme.colors.muted,
                        )
                        metadata != null -> {
                            Text(metadata?.description.orEmpty(), color = AppTheme.colors.text, fontWeight = FontWeight.SemiBold)
                            Text(tr("Este módulo no declara una interfaz para la app."), color = AppTheme.colors.muted)
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = onReturnToDashboard,
                        colors = accentButtonColors(),
                    ) {
                        Text(tr("Volver al panel"))
                    }
                }
            }
        }
    }
}

private suspend inline fun <T> ModuleApi.use(block: suspend (ModuleApi) -> T): T {
    return try {
        block(this)
    } finally {
        close()
    }
}
