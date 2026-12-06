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

// Pantalla de administracion de empresa o servidor (no es un modulo de negocio): tarjeta del inicio en la rejilla antigua
// y entrada del menu de la cuenta cuando hay barra lateral.
internal data class AdminEntry(val title: String, val description: String, val iconText: String, val moduleId: String)

// Entradas del menu de la cuenta cuando la barra lateral esta lista; nulo = no hay (servidor antiguo o sin barra).
internal class AdminMenu(val entries: List<AdminEntry>, val onOpen: (String) -> Unit)

internal val LocalAdminMenu = compositionLocalOf<AdminMenu?> { null }

/** Las entradas de administracion que la sesion puede usar; mismas condiciones y permisos de siempre. */
internal fun adminEntries(
    session: LoginResponse?,
    serverAdminsSupported: Boolean,
    assistantSupported: Boolean,
    translationSupported: Boolean,
    activityLogAvailable: Boolean,
): List<AdminEntry> = buildList {
    val canSeeEmpresa = session?.role == "business_owner" || session.can(ServerPermission.CompaniesView)
    if (canSeeEmpresa) {
        add(AdminEntry(tr("Empresa"), tr("Administra la configuración base de la empresa"), "E", "empresa"))
    }
    if (session.can(ServerPermission.ModulesView) || session.can(ServerPermission.ExtensionsInstall)) {
        add(AdminEntry(tr("Módulos del servidor"), tr("Administra los módulos instalados en este servidor"), "M", "server-modules"))
    }
    if (session.can(ServerPermission.Workspace)) {
        add(AdminEntry(tr("Empresa del servidor"), tr("Configura la empresa del servidor y su personal sin crear una empresa"), "S", "server-staff"))
    }
    if (session.can(ServerPermission.LogsView)) {
        add(AdminEntry(tr("Errores del servidor"), tr("Consulta los errores recientes del servidor para diagnosticar fallos"), "!", "server-logs"))
    }
    if (session.can(ServerPermission.CoreUpdate)) {
        add(AdminEntry(tr("Actualizar servidor"), tr("Actualiza el Core y la webapp del servidor desde la app"), "U", "server-update"))
    }
    // Administradores y auditoria existen desde el Core 0.11.0; los administradores solo los gestiona el dueno.
    if (serverAdminsSupported && session.isServerOwner) {
        add(AdminEntry(tr("Administradores del servidor"), tr("Crea administradores con permisos limitados y elige a qué empresas llegan"), "A", "server-admins"))
    }
    if (serverAdminsSupported && session.can(ServerPermission.AuditView)) {
        add(AdminEntry(tr("Registro de auditoría"), tr("Consulta quién hizo qué en el servidor y en las empresas"), "R", "server-audit"))
    }
    if (assistantSupported && session.can(ServerPermission.AssistantManage)) {
        add(AdminEntry(tr("Asistente del servidor"), tr("Activa el asistente, su clave, modelo, límites y uso por empresa"), "IA", "server-assistant"))
    }
    // El traductor del servidor con presupuesto mensual y cuota por empresa existe desde el Core 0.26.0.
    if (translationSupported && session.can(ServerPermission.TranslationManage)) {
        add(AdminEntry(tr("Traductor del servidor"), tr("Clave del traductor, presupuesto mensual y cuota de cada empresa"), "T", "server-translation"))
    }
    if (activityLogAvailable) {
        add(AdminEntry(tr("Registro de actividad"), tr("Consulta quién hizo qué y cuándo en la empresa"), "L", "company-activity"))
    }
}

/** Lo que el servidor admite (Core, registro de actividad) y las entradas resultantes; solo consulta con [enabled]. */
@Composable
internal fun rememberAdminEntries(serverUrl: String?, session: LoginResponse?, enabled: Boolean): List<AdminEntry> {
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
    return adminEntries(session, serverAdminsSupported, assistantSupported, translationSupported, activityLogAvailable)
}
