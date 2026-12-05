package com.ideasdeveloper.bms.app.features.viewas.data

import com.ideasdeveloper.bms.ViewAsIds
import com.ideasdeveloper.bms.ViewAsTarget
import com.ideasdeveloper.bms.app.core.company.CompanyIdentityStore
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.session.SessionStore
import com.ideasdeveloper.bms.app.features.company.data.CompanySwitch
import com.ideasdeveloper.bms.app.features.company.data.loadCompanyIdentity
import com.ideasdeveloper.bms.app.features.viewas.observedCompanyCode
import com.ideasdeveloper.bms.app.features.viewas.observedIdentityFallback

/**
 * Entrar y salir de una observacion. Los dos pasos van por el mismo camino serializado que el cambio de empresa
 * ([CompanySwitch.exclusive]): un solo cambio de sesion a la vez y sin que el 401 de un token que se deja cierre la sesion.
 * La sesion de origen queda en memoria en [SessionStore]; la observacion nunca se guarda en el almacenamiento persistente.
 */
internal object ViewAsFlow {

    /** Devuelve null si entro, o el mensaje de error para mostrar. [serverCompany] (y su nombre) solo con una sesion de servidor. */
    suspend fun start(serverUrl: String, target: ViewAsTarget, serverCompany: String?, serverCompanyName: String? = null): String? = CompanySwitch.exclusive { current ->
        val session = current ?: return@exclusive tr("La sesion ya no esta activa.")
        if (session.viewAs != null) return@exclusive tr("Ya estas viendo como otro usuario.")
        try {
            val next = ViewAsApi(serverUrl).use { api -> api.start(session.accessToken, session.companyCode, serverCompany, target.userId) }
            // Un servidor que no marca la observacion devolveria una sesion normal del otro usuario: no se usa.
            if (next.viewAs == null) return@exclusive tr("El servidor no admite ver como otro usuario.")
            // Marca de la empresa observada si es otra: la misma carga del perfil que el cambio de empresa, con el token de origen (aun
            // vigente) por si el usuario observado no puede leer el perfil. Si falla, la observacion sigue con la marca anterior.
            // Si el perfil no se lee con ninguno de los dos tokens, igual se muestra el nombre de la empresa (nunca el del servidor).
            val observedCompany = observedCompanyCode(next.companyCode, serverCompany)
            val observedIdentity = if (observedCompany != null && observedCompany != session.companyCode) {
                loadCompanyIdentity(serverUrl, session.accessToken, observedCompany)
                    ?: loadCompanyIdentity(serverUrl, next.accessToken, observedCompany)
                    ?: observedIdentityFallback(observedCompany, serverCompanyName, CompanyIdentityStore.current())
            } else null
            SessionStore.enterObservation(next, observedIdentity)
            null
        } catch (exception: ViewAsException) {
            val message = exception.message ?: tr("No se pudo abrir la vista de ese usuario.")
            if (exception.code == ViewAsIds.TwoFactorReauthRequired) CompanySwitch.requestReauth(message)
            message
        }
    }

    /** Sale de la observacion. Falso si no habia sesion de origen: la sesion se cerro y hay que ir al inicio de sesion. */
    suspend fun exit(serverUrl: String?): Boolean = CompanySwitch.exclusive { current ->
        if (serverUrl != null && current?.viewAs != null) {
            ViewAsApi(serverUrl).use { api -> api.exit(current.accessToken, current.companyCode) }
        }
        SessionStore.leaveObservation(ended = false)
    }

    /** Una observacion restaurada al abrir la app: si el servidor ya no la tiene activa se cierra la sesion; si no, se toma su caducidad real. */
    suspend fun verifyRestored(serverUrl: String) {
        val current = SessionStore.session.value ?: return
        if (current.viewAs == null) return
        val status = try {
            ViewAsApi(serverUrl).use { api -> api.status(current.accessToken, current.companyCode) }
        } catch (_: ViewAsException) {
            return
        }
        val info = status.viewAs
        if (status.active && info != null) SessionStore.adoptObservation(info) else SessionStore.expire()
    }
}
