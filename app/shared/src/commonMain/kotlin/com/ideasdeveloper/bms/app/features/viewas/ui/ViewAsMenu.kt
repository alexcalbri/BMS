package com.ideasdeveloper.bms.app.features.viewas.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import com.ideasdeveloper.bms.app.features.auth.data.LoginResponse
import com.ideasdeveloper.bms.app.features.viewas.ViewAsEntryKind
import com.ideasdeveloper.bms.app.features.viewas.data.ViewAsApi
import com.ideasdeveloper.bms.app.features.viewas.data.ViewAsException
import com.ideasdeveloper.bms.app.features.viewas.data.use
import com.ideasdeveloper.bms.app.features.viewas.viewAsEntryKind

/** Lo que el menu de la cuenta necesita saber de «ver como»: si se esta observando y si puede empezar una observacion ([onStart] abre el selector). */
internal class ViewAsMenu(val observing: Boolean, val canStart: Boolean, val onStart: () -> Unit)

/** Nulo fuera de la app autenticada; lo pone App por encima de la navegacion para que todas las barras superiores lo lean. */
internal val LocalViewAsMenu = staticCompositionLocalOf<ViewAsMenu?> { null }

/**
 * Decide si la sesion ve la entrada «Ver como otro usuario». Servidor: por su permiso. Empresa: el permiso no viaja en la sesion, asi
 * que se pregunta una vez por sesion al servidor (sin permiso responde 403 y no hay entrada; sin usuarios que ver tampoco).
 */
@Composable
internal fun rememberViewAsMenu(serverUrl: String?, session: LoginResponse?, onStart: () -> Unit): ViewAsMenu {
    val kind = viewAsEntryKind(session)
    val token = session?.accessToken
    var confirmed by remember(serverUrl, token) { mutableStateOf(false) }
    LaunchedEffect(kind, serverUrl, token) {
        confirmed = false
        if (kind != ViewAsEntryKind.Company) return@LaunchedEffect
        val url = serverUrl ?: return@LaunchedEffect
        val active = session ?: return@LaunchedEffect
        try {
            confirmed = ViewAsApi(url).use { api -> api.targets(active.accessToken, active.companyCode).targets.isNotEmpty() }
        } catch (_: ViewAsException) {
            // Sin permiso o sin servidor: no hay entrada.
        }
    }
    val canStart = kind == ViewAsEntryKind.Server || (kind == ViewAsEntryKind.Company && confirmed)
    val observing = session?.viewAs != null
    val start by rememberUpdatedState(onStart)
    return remember(canStart, observing) { ViewAsMenu(observing, canStart) { start() } }
}
