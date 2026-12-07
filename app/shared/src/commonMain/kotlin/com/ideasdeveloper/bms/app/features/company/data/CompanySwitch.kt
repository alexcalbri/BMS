package com.ideasdeveloper.bms.app.features.company.data

import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.company.CompanyIdentity
import com.ideasdeveloper.bms.app.core.company.CompanyIdentityStore
import com.ideasdeveloper.bms.app.core.company.serverIdentity
import com.ideasdeveloper.bms.app.core.config.ClientConfiguration
import com.ideasdeveloper.bms.app.core.config.ClientConfigurationStore
import com.ideasdeveloper.bms.app.core.session.PersistentSessionStore
import com.ideasdeveloper.bms.app.core.session.SessionStore
import com.ideasdeveloper.bms.app.features.auth.data.LoginResponse
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Cambia la sesion a otra empresa o, con [target] null, al servidor, sin volver a iniciar sesion.
 * El business owner elige entre sus empresas vinculadas; el dueno del servidor entre todas.
 */
object CompanySwitch {
    // Mensaje del servidor cuando el cambio exige haber iniciado sesion con el codigo de dos pasos (403
    // TWO_FACTOR_REAUTH_REQUIRED). App() lo muestra en un dialogo con "Cerrar sesion e iniciar de nuevo".
    private val _reauthRequired = MutableStateFlow<String?>(null)
    val reauthRequired: StateFlow<String?> = _reauthRequired.asStateFlow()

    // Otras pantallas (p. ej. desactivar la verificacion de otra persona) usan el mismo dialogo de volver a iniciar sesion.
    fun requestReauth(message: String) {
        _reauthRequired.value = message
    }

    fun clearReauthRequired() {
        _reauthRequired.value = null
    }

    // Un solo cambio a la vez en toda la app: el cambio revoca el token anterior, asi que dos en paralelo (o uno con un token ya
    // reemplazado) dejarian la sesion guardada con un token invalido o con el de otra empresa.
    private val gate = Mutex()

    /**
     * Devuelve null si cambio, o el mensaje de error para mostrar. Los cambios se hacen de uno en uno y siempre con la sesion
     * vigente (la de [SessionStore]; [session] solo vale si la tienda esta vacia). Una vez enviado el cambio no se cancela: el
     * token nuevo se guarda siempre, porque el anterior ya esta revocado en el servidor.
     */
    suspend fun switchTo(serverUrl: String, session: LoginResponse, target: OwnedCompany?): String? = gate.withLock {
        val current = SessionStore.session.value ?: session
        // Ya se esta en esa empresa (un cambio anterior en cola la dejo asi): no hay nada que hacer.
        if (target?.code == current.companyCode) return@withLock null
        SessionStore.holdExpiryForSwitch()
        try {
            withContext(NonCancellable) { perform(serverUrl, current, target) }
        } finally {
            SessionStore.releaseExpiryForSwitch()
        }
    }

    /**
     * Ejecuta [block] con el mismo cuidado que un cambio de empresa: de uno en uno con los cambios de empresa, sin cancelarse una vez
     * empezado y sin que el 401 de un token que se deja cierre la sesion. Lo usa «ver como otro usuario» al entrar y al salir.
     * [block] recibe la sesion vigente de [SessionStore].
     */
    suspend fun <T> exclusive(block: suspend (current: LoginResponse?) -> T): T = gate.withLock {
        SessionStore.holdExpiryForSwitch()
        try {
            withContext(NonCancellable) { block(SessionStore.session.value) }
        } finally {
            SessionStore.releaseExpiryForSwitch()
        }
    }

    private suspend fun perform(serverUrl: String, session: LoginResponse, target: OwnedCompany?): String? = try {
        CompanyApi(serverUrl).use { api ->
            val next = api.switchCompany(session.accessToken, session.companyCode, target?.code)
            // La nueva sesion se guarda igual que la anterior: recordada solo si el usuario lo pidio al entrar. Es la misma persona
            // (aunque el userId sea el de la base de la otra empresa), asi que no abre un inicio de sesion nuevo.
            SessionStore.save(next, keepSignedIn = PersistentSessionStore.load() != null, newSignIn = false)
            ClientConfigurationStore.save(ClientConfiguration(serverUrl = serverUrl, companyCode = target?.code))
            CompanyIdentityStore.save(
                if (target == null) serverIdentity(next.serverName)
                else api.companyIdentityOrNull(next.accessToken, target.code)
                    ?: CompanyIdentityStore.current().copy(id = target.code, code = target.code, name = target.name)
            )
        }
        null
    } catch (exception: CompanyException) {
        val message = exception.message ?: tr("No se pudo cambiar de empresa.")
        if (exception.code == "TWO_FACTOR_REAUTH_REQUIRED") _reauthRequired.value = message
        message
    }
}

// Identidad visual (colores y logo) de la empresa [companyCode] segun su perfil; null si no se pudo leer. La usan el cambio de empresa
// y «ver como otro usuario», para que las dos cargas de marca sean la misma.
internal suspend fun CompanyApi.companyIdentityOrNull(accessToken: String, companyCode: String): CompanyIdentity? =
    runCatching { companyProfile(accessToken, companyCode) }.getOrNull()?.let { profile ->
        CompanyIdentity(profile.code, profile.code, profile.name, profile.logoUrl, profile.primaryColor, profile.secondaryColor, profile.accentColor)
    }

internal suspend fun loadCompanyIdentity(serverUrl: String, accessToken: String, companyCode: String): CompanyIdentity? =
    runCatching { CompanyApi(serverUrl).use { api -> api.companyIdentityOrNull(accessToken, companyCode) } }.getOrNull()

private suspend inline fun <T> CompanyApi.use(block: (CompanyApi) -> T): T = try {
    block(this)
} finally {
    close()
}
