package com.ideasdeveloper.bms.app.features.shell.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.compositionLocalOf
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.version.isCoreAtLeast
import com.ideasdeveloper.bms.app.features.shell.data.StartupProbes
import com.ideasdeveloper.bms.app.features.auth.data.LoginResponse
import com.ideasdeveloper.bms.app.features.auth.data.ServerPermission
import com.ideasdeveloper.bms.app.features.auth.data.can
import com.ideasdeveloper.bms.app.features.auth.data.isServerLevel
import com.ideasdeveloper.bms.app.features.auth.data.isServerOwner
import com.ideasdeveloper.bms.ui.UiSidebarNode
import com.ideasdeveloper.bms.ui.UiSidebarNodeType

// Entrada del menu de la cuenta: una pantalla de administracion de empresa o servidor, o un modulo que el servidor manda a
// los ajustes ([module]: su nodo de UiSidebar.settings, Core 0.28.3; se abre como una funcion de la barra).
internal data class AdminEntry(val title: String, val moduleId: String, val module: UiSidebarNode? = null)

// Entradas del menu de la cuenta cuando la barra lateral esta lista; nulo = no hay (cargando, con error o sin barra).
internal class AdminMenu(val entries: List<AdminEntry>, val onOpen: (AdminEntry) -> Unit)

/**
 * Una entrada por cada modulo de ajustes de la empresa de la sesion que mando el servidor (UiSidebar.settings), con su nombre
 * ya traducido. Un servidor anterior no manda ninguno: el modulo sigue en la barra.
 */
internal fun settingsModuleEntries(settings: List<UiSidebarNode>, sessionCompany: String?): List<AdminEntry> =
    settings.filter { it.type == UiSidebarNodeType.Module && it.moduleId != null && it.children.isNotEmpty() && it.companyCode == sessionCompany }
        .distinctBy { it.moduleId }
        .map { node -> AdminEntry(node.label, node.moduleId!!, node) }
        .sortedBy { it.title.lowercase() }

internal val LocalAdminMenu = compositionLocalOf<AdminMenu?> { null }

/** Las entradas de administracion que la sesion puede usar; mismas condiciones y permisos de siempre. */
internal fun adminEntries(
    session: LoginResponse?,
    serverAdminsSupported: Boolean,
    assistantSupported: Boolean,
    translationSupported: Boolean,
    activityLogAvailable: Boolean,
    moduleEntries: List<AdminEntry> = emptyList(),
): List<AdminEntry> = buildList {
    val canSeeEmpresa = session?.role == "business_owner" || session.can(ServerPermission.CompaniesView)
    if (canSeeEmpresa) {
        add(AdminEntry(tr("Empresa"), "empresa"))
    }
    if (session.can(ServerPermission.ModulesView) || session.can(ServerPermission.ExtensionsInstall)) {
        add(AdminEntry(tr("Módulos del servidor"), "server-modules"))
    }
    if (session.can(ServerPermission.Workspace)) {
        add(AdminEntry(tr("Empresa del servidor"), "server-staff"))
    }
    if (session.can(ServerPermission.LogsView)) {
        add(AdminEntry(tr("Errores del servidor"), "server-logs"))
    }
    if (session.can(ServerPermission.CoreUpdate)) {
        add(AdminEntry(tr("Actualizar servidor"), "server-update"))
    }
    // Administradores y auditoria existen desde el Core 0.11.0; los administradores solo los gestiona el dueno.
    if (serverAdminsSupported && session.isServerOwner) {
        add(AdminEntry(tr("Administradores del servidor"), "server-admins"))
    }
    if (serverAdminsSupported && session.can(ServerPermission.AuditView)) {
        add(AdminEntry(tr("Registro de auditoría"), "server-audit"))
    }
    if (assistantSupported && session.can(ServerPermission.AssistantManage)) {
        add(AdminEntry(tr("Asistente del servidor"), "server-assistant"))
    }
    // El traductor del servidor con presupuesto mensual y cuota por empresa existe desde el Core 0.26.0.
    if (translationSupported && session.can(ServerPermission.TranslationManage)) {
        add(AdminEntry(tr("Traductor del servidor"), "server-translation"))
    }
    if (activityLogAvailable) {
        add(AdminEntry(tr("Registro de actividad"), "company-activity"))
    }
    // Los modulos van despues (el menu los separa); uno con el mismo titulo que una entrada del sistema no se agrega.
    val system = map { it.title.lowercase() }.toSet()
    addAll(moduleEntries.filter { it.title.lowercase() !in system })
}

/** Lo que el servidor admite (Core, registro de actividad) y las entradas resultantes; solo consulta con [enabled]. */
@Composable
internal fun rememberAdminEntries(serverUrl: String?, session: LoginResponse?, enabled: Boolean, moduleEntries: List<AdminEntry> = emptyList()): List<AdminEntry> {
    var serverAdminsSupported by remember { mutableStateOf(false) }
    var assistantSupported by remember { mutableStateOf(false) }
    var translationSupported by remember { mutableStateOf(false) }
    var activityLogAvailable by remember { mutableStateOf(false) }
    LaunchedEffect(enabled, serverUrl, session?.accessToken, session?.role, session?.companyCode) {
        activityLogAvailable = false
        val url = serverUrl ?: return@LaunchedEffect
        val active = session ?: return@LaunchedEffect
        if (!enabled) return@LaunchedEffect
        val code = active.companyCode
        if (code != null && !active.isServerLevel) {
            activityLogAvailable = StartupProbes.activityLogAvailable(url, active, code)
        }
    }
    LaunchedEffect(enabled, serverUrl, session?.role, session?.serverPermissions) {
        if (!enabled || serverUrl.isNullOrBlank() || session?.isServerLevel != true) return@LaunchedEffect
        val version = StartupProbes.version(serverUrl, session)
        serverAdminsSupported = version?.coreVersion?.let { isCoreAtLeast(it, 0, 11, 0) } == true
        assistantSupported = version?.coreVersion?.let { isCoreAtLeast(it, 0, 14, 0) } == true
        translationSupported = version?.coreVersion?.let { isCoreAtLeast(it, 0, 26, 0) } == true
    }
    return adminEntries(session, serverAdminsSupported, assistantSupported, translationSupported, activityLogAvailable, moduleEntries)
}
