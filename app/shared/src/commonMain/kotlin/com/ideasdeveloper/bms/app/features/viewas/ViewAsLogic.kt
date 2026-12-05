package com.ideasdeveloper.bms.app.features.viewas

import com.ideasdeveloper.bms.ViewAsIds
import com.ideasdeveloper.bms.ViewAsTarget
import com.ideasdeveloper.bms.app.core.company.CompanyIdentity
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.features.auth.data.LoginResponse
import com.ideasdeveloper.bms.app.features.auth.data.ServerPermission
import com.ideasdeveloper.bms.app.features.auth.data.can
import com.ideasdeveloper.bms.app.features.auth.data.isServerLevel
import com.ideasdeveloper.bms.ui.UiAction
import com.ideasdeveloper.bms.ui.UiRequest

// Logica pura (sin Compose) de «ver como otro usuario» (VER_COMO_DISENO.md): quien puede empezar, que se muestra durante la
// observacion, la cuenta atras y los mensajes de los errores del servidor.

/** Como puede empezar la sesion una observacion: [None] no puede; [Company] a un usuario de su empresa; [Server] elige antes la empresa. */
internal enum class ViewAsEntryKind { None, Company, Server }

/**
 * Que entrada mostrar en el menu de la cuenta segun la sesion. Una sesion de empresa solo puede si tiene el permiso de empresa, que la
 * app no conoce: [Company] es una candidata y la confirma el servidor (la lista de usuarios; sin permiso responde 403).
 * Nunca dentro de una observacion ni mientras hay un bloqueo pendiente (cambio de contrasena, dos pasos).
 */
internal fun viewAsEntryKind(session: LoginResponse?): ViewAsEntryKind {
    if (session == null || session.viewAs != null || session.mustChangePassword || session.twoFactorSetupRequired) return ViewAsEntryKind.None
    if (session.isServerLevel) return if (session.can(ServerPermission.CompaniesViewAs)) ViewAsEntryKind.Server else ViewAsEntryKind.None
    return if (session.companyCode != null) ViewAsEntryKind.Company else ViewAsEntryKind.None
}

/** Lo que muestra el menu de la cuenta y el resto de la app segun se observe o no. Durante la observacion solo se quita lo que el servidor rechaza. */
internal data class ViewAsVisibility(
    val assistantButton: Boolean,
    val adminEntries: Boolean,
    val settings: Boolean,
    val logout: Boolean,
    val startEntry: Boolean,
)

internal fun viewAsVisibility(observing: Boolean, canStart: Boolean): ViewAsVisibility = ViewAsVisibility(
    assistantButton = !observing,
    adminEntries = !observing,
    settings = !observing,
    // Cerrar sesion dejaria la sesion de origen abierta sin salida: se sale con el boton del aviso.
    logout = !observing,
    startEntry = canStart && !observing,
)

/** Durante una observacion los controles nativos que escriben se ocultan (el servidor ya rechaza cualquier escritura con 403). */
internal fun viewAsReadOnly(session: LoginResponse?): Boolean = session?.viewAs != null

/**
 * Durante una observacion, una accion de modulo que escribe (una peticion que no es GET: guardar, borrar, mover...) no se ofrece: el
 * servidor la rechazaria con 403. Las acciones que solo leen (abrir una pantalla, filtrar, descargar) siguen como siempre.
 */
internal fun viewAsBlocksAction(session: LoginResponse?, action: UiAction): Boolean =
    viewAsReadOnly(session) && action is UiRequest && !action.method.equals("GET", ignoreCase = true)

/** Empresa observada: la de la sesion del observado o, si el servidor no la marca, la que se eligio al empezar desde el servidor. */
internal fun observedCompanyCode(observedSessionCompany: String?, chosenServerCompany: String?): String? =
    observedSessionCompany ?: chosenServerCompany

/** Marca minima de la empresa observada cuando su perfil no se pudo leer: su nombre (o su codigo) sobre los colores de [base]. */
internal fun observedIdentityFallback(code: String, name: String?, base: CompanyIdentity): CompanyIdentity =
    base.copy(id = code, code = code, name = name?.takeIf { it.isNotBlank() } ?: code)

/** Minutos que quedan, redondeados hacia arriba (1 hasta el ultimo segundo); 0 sin dato o ya vencida. */
internal fun viewAsMinutesLeft(remainingSeconds: Long?): Int {
    val seconds = remainingSeconds ?: return 0
    if (seconds <= 0) return 0
    return ((seconds + 59) / 60).toInt()
}

/** La observacion ya caduco segun el reloj local. */
internal fun viewAsExpired(remainingSeconds: Long?): Boolean = remainingSeconds != null && remainingSeconds <= 0

/** Texto del aviso permanente. */
internal fun viewAsBannerText(targetName: String, remainingSeconds: Long?): String {
    val minutes = viewAsMinutesLeft(remainingSeconds)
    return if (minutes <= 1) tr("Viendo como {0} · solo lectura · queda menos de 1 min", targetName)
    else tr("Viendo como {0} · solo lectura · quedan {1} min", targetName, minutes)
}

/** Usuarios que coinciden con [query] (nombre o usuario, sin distinguir mayusculas); vacio = todos. */
internal fun filterViewAsTargets(targets: List<ViewAsTarget>, query: String): List<ViewAsTarget> {
    val needle = query.trim().lowercase()
    if (needle.isEmpty()) return targets
    return targets.filter { it.name.lowercase().contains(needle) || it.username.lowercase().contains(needle) }
}

/** Mensaje breve y neutro de los rechazos propios de una observacion; null si el codigo es otro. */
internal fun viewAsErrorMessage(code: String?): String? = when (code) {
    ViewAsIds.ReadOnly -> tr("Solo lectura: estas viendo como otro usuario.")
    ViewAsIds.Unavailable -> tr("No disponible mientras ves como otro usuario")
    else -> null
}
