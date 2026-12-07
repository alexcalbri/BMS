package com.ideasdeveloper.bms.app.core.session

import com.ideasdeveloper.bms.ViewAsInfo
import com.ideasdeveloper.bms.app.core.company.CompanyIdentity
import com.ideasdeveloper.bms.app.core.company.CompanyIdentityStore
import com.ideasdeveloper.bms.app.core.i18n.AppLanguage
import com.ideasdeveloper.bms.app.features.auth.data.LoginResponse
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

object SessionStore {

    // Expone la sesion activa para que Compose reaccione a login y logout.
    private val _session = MutableStateFlow<LoginResponse?>(null)
    val session = _session.asStateFlow()

    // Se activa cuando la sesion vence (por tiempo o porque el servidor la rechazo) para avisar en el login.
    private val _expired = MutableStateFlow(false)
    val expired = _expired.asStateFlow()

    /**
     * Inicio de sesion en curso: [epoch] sube cuando entra alguien (login, restauracion al abrir la app) o se cierra la sesion, y NO
     * sube al cambiar de empresa (el servidor da otro userId pero es la misma persona), al renovar el token ni al ver como. [userId]
     * es el de la sesion con la que se inicio: sirve de clave de las preferencias locales durante todo el inicio de sesion. Van juntos
     * en un solo valor para que quien los lea nunca vea una epoca nueva con el usuario anterior.
     */
    data class SignIn(val epoch: Int, val userId: String)

    private val _signIn = MutableStateFlow(SignIn(0, ""))
    val signIn = _signIn.asStateFlow()

    // Abre un nuevo inicio de sesion (o ninguno, con [userId] vacio) y lo publica junto con la sesion.
    private fun startSignIn(userId: String) {
        _signIn.value = SignIn(_signIn.value.epoch + 1, userId)
    }

    // Momento (reloj monotono) en que vence el token de la sesion activa.
    private var expiresAt: TimeSource.Monotonic.ValueTimeMark? = null

    // Recupera la sesion persistida al iniciar la app.
    fun restore(): LoginResponse? {
        val restoredSession = PersistentSessionStore.load()
        discardOrigin()
        expiresAt = restoredSession?.let { TimeSource.Monotonic.markNow() + it.expiresInSeconds.seconds }
        startSignIn(restoredSession?.userId.orEmpty())
        _session.value = restoredSession
        return restoredSession
    }

    // Guarda la sesion en memoria y, si el usuario lo pidio, tambien en almacenamiento persistente.
    // [newSignIn] es falso cuando es la misma persona que cambia de empresa: no abre un inicio de sesion nuevo.
    fun save(response: LoginResponse, keepSignedIn: Boolean = false, newSignIn: Boolean = true) {
        discardOrigin()
        expiresAt = TimeSource.Monotonic.markNow() + response.expiresInSeconds.seconds
        _expired.value = false
        if (newSignIn) startSignIn(response.userId)
        _session.value = response
        // El idioma del servidor (usuario o empresa) manda sobre el del dispositivo.
        AppLanguage.applyServer(response.language, response.companyLanguage, response.userLanguage)
        if (keepSignedIn) {
            PersistentSessionStore.save(response)
        } else {
            PersistentSessionStore.clear()
        }
    }

    // Actualiza la sesion activa (p. ej. modulos del espacio del servidor) sin cambiar si estaba guardada.
    fun update(transform: (LoginResponse) -> LoginResponse) {
        val current = _session.value ?: return
        val updated = transform(current)
        _session.value = updated
        // Una observacion («ver como») nunca se guarda en el almacenamiento persistente.
        if (updated.viewAs == null && PersistentSessionStore.load() != null) PersistentSessionStore.save(updated)
    }

    // Tiempo que le queda a la sesion activa; null si no hay sesion.
    fun remaining(): Duration? = expiresAt?.let { -it.elapsedNow() }

    // Mientras hay un cambio de empresa en curso el token que se deja puede dar 401 a peticiones que ya iban en vuelo: no es una sesion vencida.
    private var switchHolds = 0

    fun holdExpiryForSwitch() {
        switchHolds++
    }

    fun releaseExpiryForSwitch() {
        if (switchHolds > 0) switchHolds--
    }

    // Un 401 de una peticion con [token]: solo vence la sesion si ese token sigue siendo el de la sesion activa y no hay un cambio de
    // empresa en curso. La respuesta tardia de una peticion con un token ya reemplazado (el cambio de empresa revoca el anterior) se ignora.
    fun expireToken(token: String) {
        if (switchHolds > 0) return
        if (_session.value?.accessToken != token) return
        expire()
    }

    // Cierra la sesion porque vencio; solo avisa si habia una sesion abierta. Si lo que vencio es una observacion («ver como») y
    // la sesion de origen sigue en memoria, se vuelve a ella con un aviso en lugar de ir al login.
    fun expire() {
        val current = _session.value ?: return
        if (current.viewAs != null && origin != null) {
            leaveObservation(ended = true)
            return
        }
        clear()
        _expired.value = true
    }

    // El login ya mostro el aviso de sesion vencida.
    fun acknowledgeExpired() {
        _expired.value = false
    }

    // --- Observacion de solo lectura («ver como otro usuario», VER_COMO_DISENO.md) ---

    // Sesion de origen mientras se observa: solo en memoria. La observacion nunca va al almacenamiento persistente, asi que un
    // reinicio de la app deja guardada la de origen y el usuario no queda atrapado en una vista de la que ya no puede salir.
    // [identity] es la marca (CompanyIdentityStore.identity, en memoria) que habia al entrar, para devolverla exacta al salir.
    private class ViewAsOrigin(
        val session: LoginResponse,
        val expiresAt: TimeSource.Monotonic.ValueTimeMark?,
        val identity: CompanyIdentity?,
    )

    private var origin: ViewAsOrigin? = null

    // Se activa cuando una observacion termino sola (caduco o el servidor la dio por terminada) y se volvio al origen.
    private val _viewAsEnded = MutableStateFlow(false)
    val viewAsEnded = _viewAsEnded.asStateFlow()

    // Pasa a la sesion de la observacion [observation] guardando la actual como origen. No toca el almacenamiento persistente.
    // [observedIdentity] es la marca de la empresa observada (null = se queda la actual); solo se muestra en memoria.
    // Solo se llama dentro del cambio serializado (CompanySwitch.exclusive).
    fun enterObservation(observation: LoginResponse, observedIdentity: CompanyIdentity? = null) {
        val current = _session.value
        if (current != null && current.viewAs == null) origin = ViewAsOrigin(current, expiresAt, CompanyIdentityStore.identity.value)
        if (observedIdentity != null) CompanyIdentityStore.showInMemory(observedIdentity)
        expiresAt = TimeSource.Monotonic.markNow() + observation.expiresInSeconds.seconds
        _expired.value = false
        _viewAsEnded.value = false
        _session.value = observation
        AppLanguage.applyServer(observation.language, observation.companyLanguage, observation.userLanguage)
    }

    // Vuelve a la sesion de origen; [ended] avisa de que la observacion termino sola. Devuelve falso si no habia origen en memoria:
    // entonces la sesion se cierra y quien llama lleva al inicio de sesion.
    fun leaveObservation(ended: Boolean): Boolean {
        val saved = origin
        origin = null
        if (saved == null) {
            clear()
            return false
        }
        expiresAt = saved.expiresAt
        CompanyIdentityStore.showInMemory(saved.identity)
        _session.value = saved.session
        AppLanguage.applyServer(saved.session.language, saved.session.companyLanguage, saved.session.userLanguage)
        if (ended) _viewAsEnded.value = true
        return true
    }

    // Una observacion restaurada (sin origen): el servidor dice cuanto le queda de verdad.
    fun adoptObservation(info: ViewAsInfo) {
        val current = _session.value ?: return
        if (current.viewAs == null) return
        expiresAt = TimeSource.Monotonic.markNow() + info.expiresInSeconds.seconds
        _session.value = current.copy(viewAs = info)
    }

    // Descarta el origen (la sesion cambia por otra o se cierra): la marca en memoria vuelve a la de origen para no dejar la observada.
    private fun discardOrigin() {
        origin?.let { CompanyIdentityStore.showInMemory(it.identity) }
        origin = null
    }

    fun acknowledgeViewAsEnded() {
        _viewAsEnded.value = false
    }

    // Elimina cualquier sesion local antes de volver al login.
    fun clear() {
        discardOrigin()
        expiresAt = null
        startSignIn("")
        _session.value = null
        PersistentSessionStore.clear()
    }
}

// Plataforma concreta para persistir la sesion en cada target de KMP.
expect object PersistentSessionStore {
    fun load(): LoginResponse?
    fun save(response: LoginResponse)
    fun clear()
}
