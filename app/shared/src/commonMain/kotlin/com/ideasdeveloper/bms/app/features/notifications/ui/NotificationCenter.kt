package com.ideasdeveloper.bms.app.features.notifications.ui

import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.features.notifications.data.NotificationApi
import com.ideasdeveloper.bms.app.features.notifications.data.NotificationException
import com.ideasdeveloper.bms.app.features.notifications.data.NotificationItem
import com.ideasdeveloper.bms.app.features.notifications.data.NotificationPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

// Estado de las notificaciones del usuario conectado, compartido por todas las pantallas (cada una
// tiene su campana): asi el contador no parte de cero al cambiar de pantalla.
data class NotificationState(
    val items: List<NotificationItem> = emptyList(),
    val unread: Int = 0,
    val hasMore: Boolean = false,
    // Ya se trajeron del servidor al menos una vez.
    val loaded: Boolean = false,
    val loadingMore: Boolean = false,
    val error: String? = null,
)

// Con que sesion se consulta: el cliente del servidor, el token y la empresa (o el espacio del servidor).
class NotificationSession(val api: NotificationApi, val accessToken: String, val companyCode: String) {
    internal val key: String get() = "$companyCode/$accessToken"
}

/**
 * Notificaciones del usuario conectado. Todo el estado mutable (cliente, dueno de los datos, generacion
 * y flujos) se cambia solo con [lock] tomado, nunca durante una llamada de red; las respuestas que llegan
 * despues de un cambio local (marcar como leida, cerrar sesion) se descartan por [generation] para que el
 * contador no parpadee.
 */
object NotificationCenter {
    // Cada cuanto se actualiza mientras la app esta abierta.
    const val RefreshSeconds = 60L

    // Cuantas se piden por pagina; "Ver mas" pide la siguiente. El servidor admite hasta MaxPage.
    const val PageSize = 30
    private const val MaxPage = 100

    // Cada pantalla tiene su campana y todas comparten este estado: al navegar o cambiar de sesion varias piden a la vez.
    // Una actualizacion automatica no se repite si la ultima de la misma sesion empezo hace menos de esto.
    private val MinRefreshGap = 5.seconds

    private val _state = MutableStateFlow(NotificationState())
    val state = _state.asStateFlow()

    private val lock = Mutex()

    // Las llamadas que no deben cortarse al cambiar de pantalla (marcar como leida antes de navegar).
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var api: NotificationApi? = null
    private var apiServerUrl: String? = null

    // Usuario y empresa de los datos en pantalla: si cambian (otra empresa, otra sesion) se parte de cero.
    private var owner: String? = null

    // Sube con cada cambio local; una respuesta pedida antes de ese cambio ya no vale.
    private var generation = 0L

    // La actualizacion en curso (y de que sesion es) y cuando termino bien la ultima de [owner]; se cambian con [lock] tomado.
    private var inFlight: CompletableDeferred<Boolean>? = null
    private var inFlightOwner: String? = null
    private var lastDone: TimeMark? = null

    /**
     * La sesion de consulta. Es idempotente: mientras el servidor sea el mismo se reutiliza el cliente HTTP,
     * que solo se cierra en [clear] (al cerrar sesion de verdad), nunca porque una campana salga de pantalla.
     */
    suspend fun session(serverUrl: String, accessToken: String, companyCode: String): NotificationSession = lock.withLock {
        var client = api
        if (client == null || apiServerUrl != serverUrl) {
            client?.close()
            client = NotificationApi(serverUrl)
            api = client
            apiServerUrl = serverUrl
        }
        NotificationSession(client, accessToken, companyCode)
    }

    // Trae las mas nuevas (al menos una pagina, o las ya cargadas) y el contador. Con [force] falso (la actualizacion automatica
    // de la campana) no se repite lo que otra campana de la misma sesion acaba de pedir: si hay una en curso se espera a ella y,
    // si termino bien, vale; si termino hace menos de [MinRefreshGap], tambien. Abrir el panel o recuperarse de un fallo piden
    // con [force] verdadero.
    suspend fun refresh(session: NotificationSession, force: Boolean = true) {
        var pending: CompletableDeferred<Boolean>? = null
        var mine: CompletableDeferred<Boolean>? = null
        var started = 0L
        var size = PageSize
        lock.withLock {
            adopt(session)
            if (!force) {
                val running = inFlight
                if (running != null && inFlightOwner == session.key) {
                    pending = running
                } else if (lastDone?.let { it.elapsedNow() < MinRefreshGap } == true) {
                    return
                }
            }
            if (pending == null) {
                mine = CompletableDeferred<Boolean>().also {
                    inFlight = it
                    inFlightOwner = session.key
                }
                started = generation
                size = _state.value.items.size.coerceIn(PageSize, MaxPage)
            }
        }
        pending?.let { running ->
            // Si la otra se cancelo (su campana salio de pantalla) o fallo, se pide de nuevo.
            if (running.await()) return
            return refresh(session, force = true)
        }
        val request = mine ?: return
        var done = false
        try {
            val page = session.api.list(session.accessToken, session.companyCode, limit = size)
            lock.withLock {
                if (generation == started && owner == session.key) {
                    _state.update { it.copy(items = page.items, unread = page.unread, hasMore = page.hasMore, loaded = true, error = null) }
                }
            }
            done = true
        } catch (failure: NotificationException) {
            lock.withLock { if (generation == started) _state.update { it.copy(error = failure.message) } }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Throwable) {
            // Un fallo de transporte que no llego envuelto (en Kotlin/JS un fetch fallido es un Error): sin datos por ahora, nunca se escapa a la pantalla.
            lock.withLock { if (generation == started) _state.update { it.copy(error = tr("No se pudo comunicar con el servidor.")) } }
        } finally {
            // Tambien al cancelarse: quien esperaba esta respuesta tiene que poder pedirla el mismo.
            withContext(NonCancellable) {
                lock.withLock {
                    if (inFlight === request) inFlight = null
                    if (done && owner == session.key) lastDone = TimeSource.Monotonic.markNow()
                }
                request.complete(done)
            }
        }
    }

    // "Ver mas": agrega la pagina siguiente a las ya cargadas.
    suspend fun loadMore(session: NotificationSession) {
        val (started, offset) = lock.withLock {
            if (_state.value.loadingMore || !_state.value.hasMore || owner != session.key) return
            _state.update { it.copy(loadingMore = true) }
            generation to _state.value.items.size
        }
        try {
            val page: NotificationPage = session.api.list(session.accessToken, session.companyCode, limit = PageSize, offset = offset)
            lock.withLock {
                if (owner != session.key) return
                _state.update { current ->
                    // Por si llegaron nuevas mientras tanto, no se repite ninguna.
                    val known = current.items.mapTo(HashSet()) { it.id }
                    val appended = page.items.filter { it.id !in known }
                    if (generation == started) {
                        current.copy(items = current.items + appended, hasMore = page.hasMore, unread = page.unread, loadingMore = false)
                    } else {
                        current.copy(items = current.items + appended, hasMore = page.hasMore, loadingMore = false)
                    }
                }
            }
        } catch (failure: NotificationException) {
            lock.withLock { _state.update { it.copy(loadingMore = false, error = failure.message) } }
        }
    }

    // Marca una como leida de inmediato en pantalla y confirma con el servidor.
    suspend fun markRead(session: NotificationSession, id: String) {
        val mine = lock.withLock {
            val item = _state.value.items.firstOrNull { it.id == id } ?: return
            if (item.read) return
            generation++
            _state.update { current ->
                current.copy(
                    items = current.items.map { if (it.id == id) it.copy(read = true) else it },
                    unread = (current.unread - 1).coerceAtLeast(0),
                )
            }
            generation
        }
        try {
            val change = session.api.markRead(session.accessToken, session.companyCode, id)
            lock.withLock { if (generation == mine) _state.update { it.copy(unread = change.unread) } }
        } catch (failure: NotificationException) {
            refresh(session)
        }
    }

    // Igual que [markRead] pero sobrevive a la pantalla que lo pidio.
    fun markReadInBackground(session: NotificationSession, id: String) {
        scope.launch { markRead(session, id) }
    }

    suspend fun markAllRead(session: NotificationSession) {
        lock.withLock {
            generation++
            _state.update { current -> current.copy(items = current.items.map { it.copy(read = true) }, unread = 0) }
        }
        try {
            session.api.markAllRead(session.accessToken, session.companyCode)
        } catch (failure: NotificationException) {
            refresh(session)
        }
    }

    // Al cerrar sesion no queda nada del usuario anterior; es lo unico que cierra el cliente HTTP.
    suspend fun clear() {
        lock.withLock {
            generation++
            _state.value = NotificationState()
            owner = null
            lastDone = null
            api?.close()
            api = null
            apiServerUrl = null
        }
    }

    // Con [lock] tomado: si la sesion es otra (otra empresa u otro usuario) se parte de cero.
    private fun adopt(session: NotificationSession) {
        if (owner != session.key) {
            owner = session.key
            lastDone = null
            generation++
            _state.value = NotificationState()
        }
    }
}

// "ahora", "hace 5 min", "hace 3 h", "hace 2 d"... a partir de los segundos transcurridos.
fun relativeAge(seconds: Long): String {
    val minutes = seconds / 60
    val hours = minutes / 60
    val days = hours / 24
    return when {
        seconds < 60 -> tr("ahora")
        minutes < 60 -> tr("hace {0} min", minutes)
        hours < 24 -> tr("hace {0} h", hours)
        days < 30 -> tr("hace {0} d", days)
        days / 30 == 1L -> tr("hace 1 mes")
        else -> tr("hace {0} meses", days / 30)
    }
}
