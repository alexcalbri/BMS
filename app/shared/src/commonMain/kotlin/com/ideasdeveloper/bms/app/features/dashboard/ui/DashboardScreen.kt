package com.ideasdeveloper.bms.app.features.dashboard.ui

import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.layout.AdaptiveLayout
import com.ideasdeveloper.bms.app.core.layout.ContentWidth
import com.ideasdeveloper.bms.app.core.layout.contentWidth
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.core.theme.accentButtonColors
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ideasdeveloper.bms.app.core.company.CompanyIdentityStore
import com.ideasdeveloper.bms.app.features.company.data.CompanyApi
import com.ideasdeveloper.bms.app.features.company.data.CompanySwitch
import com.ideasdeveloper.bms.app.features.company.data.OwnedCompany
import com.ideasdeveloper.bms.app.features.company.data.CompanyException
import com.ideasdeveloper.bms.app.features.company.data.SwitchTargetsResponse
import com.ideasdeveloper.bms.app.core.company.serverIdentity
import com.ideasdeveloper.bms.app.features.shell.ui.TopBarMenuItem
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.ideasdeveloper.bms.app.core.version.ClientVersion
import com.ideasdeveloper.bms.app.features.auth.data.LoginResponse
import com.ideasdeveloper.bms.app.features.auth.data.ServerPermission
import com.ideasdeveloper.bms.app.features.auth.data.can
import com.ideasdeveloper.bms.app.features.auth.data.isServerLevel
import com.ideasdeveloper.bms.app.features.auth.data.isServerOwner
import com.ideasdeveloper.bms.app.features.shell.data.StartupProbes
import com.ideasdeveloper.bms.app.features.shell.ui.showsAllCompaniesHeader
import com.ideasdeveloper.bms.app.features.shell.ui.AuthenticatedScreen
import com.ideasdeveloper.bms.app.features.shell.ui.AuthenticatedTopBar
import com.ideasdeveloper.bms.app.features.shell.ui.toComposeColor
import com.ideasdeveloper.bms.navigation.NavRoute
import com.ideasdeveloper.bms.app.features.server.data.updateServerName

@Composable
// Renderiza el dashboard principal con las acciones disponibles para la sesion actual.
fun DashboardScreen(
    session: LoginResponse?,
    serverUrl: String?,
    onNavigateTo: (NavRoute) -> Unit,
    onLogout: () -> Unit,
    modifier: Modifier = Modifier,
    // La sesion paso a otra empresa del mismo business owner (la app recarga su configuracion).
    onCompanySwitched: () -> Unit = {},
    // El «Inicio» de la vista principal (SidebarHome): los modulos se abren desde la barra lateral y la administracion desde el menu de la cuenta.
    homeContent: @Composable () -> Unit,
    // La barra lateral muestra «Todas» (la sesion sigue siendo la de una empresa): el encabezado lo dice en lugar de nombrar esa empresa.
    viewingAll: Boolean = false,
) {
    // Carga la identidad visual de la empresa para pintar el dashboard; cambia al cambiar de empresa.
    val savedIdentity by CompanyIdentityStore.identity.collectAsState()
    val companyIdentity = savedIdentity ?: CompanyIdentityStore.current()
    val allCompaniesView = showsAllCompaniesHeader(viewingAll, observing = session?.viewAs != null)
    val headerName = if (allCompaniesView) tr("Todas las empresas") else companyIdentity.name
    val scope = rememberCoroutineScope()
    val companyCode = session?.companyCode
    // Pasar a otra empresa: el dueno, el administrador con permiso de entrar y el business owner (tambien dentro de una empresa a la que entro el servidor).
    val canSwitch = session.can(ServerPermission.CompaniesEnter) || (session?.role == "business_owner" && companyCode != null)
    val canRenameServer = session.can(ServerPermission.Settings)
    var targets by remember(session?.accessToken) { mutableStateOf<SwitchTargetsResponse?>(null) }
    var companyMessage by remember { mutableStateOf<String?>(null) }
    var switching by remember { mutableStateOf(false) }
    var renamingServer by remember { mutableStateOf(false) }

    LaunchedEffect(session?.accessToken, session?.serverPermissions) {
        val url = serverUrl ?: return@LaunchedEffect
        val active = session ?: return@LaunchedEffect
        if (!canSwitch && !canRenameServer) return@LaunchedEffect
        // El menu de la barra hace la misma consulta al abrir un modulo: StartupProbes la reutiliza unos segundos.
        targets = try {
            StartupProbes.switchTargets(url, active, companyCode)
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Throwable) {
            null
        }
        // Al volver al servidor se muestra el nombre que tiene ahora.
        if (companyCode == null) targets?.serverName?.let { CompanyIdentityStore.save(serverIdentity(it)) }
    }

    fun switchTo(target: OwnedCompany?) {
        val url = serverUrl ?: return
        val active = session ?: return
        switching = true
        companyMessage = tr("Entrando a {0}...", target?.name ?: targets?.serverName ?: tr("el servidor"))
        scope.launch {
            val failure = CompanySwitch.switchTo(url, active, target)
            switching = false
            companyMessage = failure
            if (failure == null) onCompanySwitched()
        }
    }

    val titleMenu = targets?.takeIf { !switching }?.let { options ->
        val items = buildList {
            if (canSwitch) {
                options.serverName?.let { name ->
                    add(TopBarMenuItem(name, caption = tr("Servidor"), current = companyCode == null) { switchTo(null) })
                }
                options.companies.forEach { company ->
                    add(TopBarMenuItem(company.name, caption = company.code, current = company.code == companyCode) { switchTo(company) })
                }
            }
            if (canRenameServer && session.isServerLevel && companyCode == null) add(TopBarMenuItem(tr("Cambiar nombre del servidor...")) { renamingServer = true })
        }
        // Una sola empresa sin servidor no tiene a donde cambiar.
        items.takeIf { it.count { item -> !item.current } > 0 }
    }.orEmpty()

    if (renamingServer) {
        ServerNameDialog(
            current = companyIdentity.name,
            onSave = { name ->
                val url = serverUrl ?: return@ServerNameDialog
                val active = session ?: return@ServerNameDialog
                scope.launch {
                    companyMessage = try {
                        val api = CompanyApi(url)
                        val saved = try { api.updateServerName(active.accessToken, name) } finally { api.close() }
                        CompanyIdentityStore.save(serverIdentity(saved.name))
                        StartupProbes.forgetSwitchTargets()
                        targets = targets?.copy(serverName = saved.name)
                        renamingServer = false
                        null
                    } catch (exception: CompanyException) {
                        exception.message
                    }
                }
            },
            onDismiss = { renamingServer = false },
        )
    }
    val colors = AppTheme.colors
    val primaryColor = colors.accent
    var versionNotice by remember { mutableStateOf<String?>(null) }
    var coreUpdateAvailable by remember { mutableStateOf(false) }

    LaunchedEffect(serverUrl, session?.role, session?.serverPermissions) {
        if (session.isServerLevel && !serverUrl.isNullOrBlank()) {
            // El servidor solo da las novedades de Core y modulos a quien las pide con su sesion.
            val version = StartupProbes.version(serverUrl, session)
            // El aviso de actualizaciones y su boton son para quien puede actualizar el Core.
            if (!session.can(ServerPermission.CoreUpdate)) return@LaunchedEffect
            val notices = buildList {
                version?.latestCoreVersion?.takeIf { it.isNotBlank() && it != version.coreVersion }?.let { add("Core $it") }
                version?.latestAppVersion?.takeIf { it.isNotBlank() && it != ClientVersion }?.let { add("App $it") }
                version?.moduleUpdates
                    ?.takeIf { it.isNotEmpty() }
                    ?.joinToString { update -> "${update.displayName} ${update.latestVersion}" }
                    ?.let { add(tr("Módulos: {0}", it)) }
            }
            coreUpdateAvailable = version?.latestCoreVersion?.let { isNewerVersion(it, version.coreVersion) } == true
            versionNotice = notices.takeIf { it.isNotEmpty() }?.joinToString(prefix = tr("Actualizaciones disponibles: "))
        }
    }

    // Renderiza el fondo principal con los colores configurados para la empresa.
    AuthenticatedScreen(
        modifier = modifier.background(colors.screenBrush),
        topBar = {
            // Renderiza la barra superior autenticada con acceso a ajustes y cierre de sesion.
            AuthenticatedTopBar(
                title = headerName,
                subtitle = tr("Dashboard principal"),
                primaryColor = primaryColor,
                onSettings = { onNavigateTo(NavRoute.Settings) },
                onLogout = onLogout,
                titleMenu = titleMenu,
            )
        },
    ) {

        Column(
            modifier = Modifier
                .contentWidth(ContentWidth.Max, 0.9f)
                .padding(horizontal = if (AdaptiveLayout.roomy) AdaptiveLayout.screenPadding else 0.dp)
                .align(Alignment.Center)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = tr("Panel de control"),
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                color = AppTheme.colors.onScreen,
            )

            Text(
                text = headerName,
                fontSize = 16.sp,
                color = AppTheme.colors.onScreenMuted,
                modifier = Modifier.padding(vertical = 8.dp).padding(bottom = 24.dp)
            )

            if (session?.serverOwnerAccess == true && !allCompaniesView) {
                Text(
                    text = tr("Entraste como dueño del servidor: lo que hagas aquí queda a nombre del business owner de la empresa."),
                    color = AppTheme.colors.onScreen,
                    modifier = Modifier.padding(bottom = 16.dp),
                )
            }

            companyMessage?.let {
                Text(
                    text = it,
                    color = AppTheme.colors.onScreen,
                    modifier = Modifier.padding(bottom = 16.dp),
                )
            }

            versionNotice?.let {
                Row(
                    modifier = Modifier.padding(bottom = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = it,
                        color = AppTheme.colors.onScreen,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    // Lleva a la pantalla que actualiza el Core del servidor.
                    if (coreUpdateAvailable) {
                        Button(
                            onClick = { onNavigateTo(NavRoute.Module("server-update")) },
                            colors = accentButtonColors(),
                        ) { Text(tr("Actualizar")) }
                    }
                }
            }

            homeContent()

            Spacer(modifier = Modifier.height(40.dp))
        }
    }
}

// Verdadero si [latest] es un X.Y.Z valido estrictamente mayor que [current] (comparacion numerica).
private fun isNewerVersion(latest: String, current: String): Boolean {
    fun parts(value: String): List<Int>? {
        val numbers = value.trim().split('.').map { it.toIntOrNull() ?: return null }
        return numbers.takeIf { it.size == 3 && it.all { n -> n >= 0 } }
    }
    val newer = parts(latest) ?: return false
    val old = parts(current) ?: return false
    for (i in 0..2) {
        if (newer[i] != old[i]) return newer[i] > old[i]
    }
    return false
}

@Composable
private fun ServerNameDialog(current: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Nombre del servidor")) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(80) },
                label = { Text(tr("Nombre")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { TextButton(onClick = { onSave(name) }, enabled = name.isNotBlank()) { Text(tr("Guardar")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancelar")) } },
    )
}
