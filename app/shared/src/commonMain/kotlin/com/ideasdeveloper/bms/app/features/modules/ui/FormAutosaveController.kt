package com.ideasdeveloper.bms.app.features.modules.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ideasdeveloper.bms.app.features.modules.data.AutosaveReply
import com.ideasdeveloper.bms.app.features.modules.data.ModuleApi
import com.ideasdeveloper.bms.ui.UiAutosave
import com.ideasdeveloper.bms.ui.UiAutosaveFallback
import com.ideasdeveloper.bms.ui.UiAutosaveMode
import com.ideasdeveloper.bms.ui.UiAutosaveProtocol
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiNavigate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Ambito que sobrevive al host: termina un guardado en vuelo y avisa `done` cuando el host ya se destruyo. */
internal object AutosaveBackground {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
}

// Lo que sale en una peticion: el cuerpo, las claves que viajan y los valores del formulario en ese momento.
private class AutosavePlan(val body: Map<String, String>, val keys: Set<String>, val snapshot: Map<String, String>)

/**
 * Estado y cola del guardado automatico de UN formulario (AUTOGUARDADO_CONTRATO.md §3). Un solo guardado en vuelo: lo que cambia
 * mientras vuela se envia, con los valores mas recientes, al terminar. Las decisiones puras viven en FormAutosaveLogic.kt.
 *
 * [values] lee los valores actuales del formulario; [applyValues] escribe los que devuelve el servidor (sin disparar otro guardado);
 * [applyLocation] recibe el nuevo `location`; [call] da la sesion vigente (solo se usa su token; la empresa y el servidor quedan fijados al crear). Corre en [scope] (el del host).
 */
@Stable
class FormAutosaveController(
    val form: UiForm,
    autosave: UiAutosave,
    private val values: () -> Map<String, String>,
    private val applyValues: (Map<String, String>) -> Unit,
    private val applyLocation: (UiNavigate) -> Unit,
    private val call: () -> ModuleCallContext,
    private val scope: CoroutineScope,
) {
    // Empresa y servidor a los que pertenece este formulario: se fijan al crear el controlador y nada sale hacia otros.
    private val pinned: ModuleCallContext = call()

    /** Destino de los guardados; la respuesta puede reemplazarlo (tras crear pasa a edicion). */
    var destination by mutableStateOf(autosave)
        private set
    var state by mutableStateOf(AutosaveState())
        private set

    /** Ultimos valores que el servidor tiene; la base de los parches. */
    var synced by mutableStateOf(form.values)
        private set

    /** Con el guardado automatico detenido (403, 404...) vuelve el boton Guardar. */
    val active: Boolean get() = state.stopped == null

    private val draftKey = newDraftKey()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var job: Job? = null
    private var debounce: Job? = null
    private var created = false
    private var doneSent = false
    private var abandoned = false

    // Tras release() el host ya no existe: se trabaja con una copia de los valores, y nada toca el formulario.
    private var released = false
    private var frozenValues: Map<String, String>? = null

    fun currentValues(): Map<String, String> = frozenValues ?: values()

    // Sesion con la que enviar: la vigente solo si sigue siendo la misma empresa y servidor. Si no, abandona sin enviar ni preguntar.
    private fun session(): ModuleCallContext? {
        if (abandoned) return null
        sendContextOrNull(pinned, call())?.let { return it }
        abandoned = true
        debounce?.cancel()
        if (state.saving) state = state.copy(saving = false)
        return null
    }

    private fun writeValues(next: Map<String, String>) {
        if (released) frozenValues = next else applyValues(next)
    }

    private fun fieldType(key: String): String = form.fields.firstOrNull { it.key == key }?.type ?: "text"

    /** El usuario cambio el campo [key]. */
    fun onChanged(key: String) {
        if (!active || released) return
        var next = state.copy(saved = false, conflict = null, notice = null)
        // Tocar un campo con error (o cualquier campo si el error es del formulario entero) permite reenviar.
        if (next.errors.isNotEmpty() && (key in next.errors || "" in next.errors)) next = next.copy(errors = emptyMap())
        state = next
        when (triggerFor(fieldType(key))) {
            AutosaveTrigger.Never -> Unit
            AutosaveTrigger.Immediate -> {
                debounce?.cancel()
                requestSave()
            }
            AutosaveTrigger.Debounced -> {
                debounce?.cancel()
                debounce = scope.launch {
                    delay(UiAutosaveProtocol.DebounceMillis)
                    requestSave()
                }
            }
        }
    }

    /** Un campo perdio el foco: guarda ya lo pendiente sin esperar al temporizador. */
    fun onFocusLost() {
        if (!active || released) return
        debounce?.cancel()
        requestSave()
    }

    /** Atajo del pie (p. ej. «Usar correo genérico»): escribe sus valores y guarda al instante. */
    fun applyFallback(fallback: UiAutosaveFallback) {
        if (!active || released) return
        debounce?.cancel()
        state = state.copy(saved = false, conflict = null, notice = null, errors = emptyMap())
        applyValues(currentValues() + fallback.set)
        requestSave()
    }

    private fun requestSave() {
        if (!active || abandoned) return
        val running = job
        if (running != null && running.isActive) {
            // Hay un guardado en vuelo (o esperando un reintento): se acumula y se atiende al terminar, o ya si estaba sin conexion.
            wake.trySend(Unit)
            return
        }
        job = scope.launch { drain(Int.MAX_VALUE) }
    }

    // Que se enviaria ahora con [current]; null si no hay nada que enviar.
    private fun plan(current: Map<String, String>): AutosavePlan? {
        if (destination.mode == UiAutosaveMode.Create) {
            // Solo se crea cuando el usuario escribio algo y no falta ningun requerido visible.
            if (changedKeys(current, synced).isEmpty()) return null
            if (missingRequired(form, current).isNotEmpty() || state.errors.isNotEmpty()) return null
            return AutosavePlan(buildCreateBody(current, draftKey), current.keys, current)
        }
        val keys = sendableKeys(form, current, synced, state.errors.keys)
        if (keys.isEmpty()) return null
        return AutosavePlan(buildEditBody(current, synced, keys), keys, current)
    }

    // Envia lo pendiente hasta que no quede nada; sin conexion espera 2, 4, 8, 16 s y luego 30 s (o un cambio nuevo).
    private suspend fun drain(maxRetries: Int) {
        while (wake.tryReceive().isSuccess) { /* senales viejas */ }
        var retries = 0
        var sends = 0
        while (active && !abandoned) {
            val plan = plan(currentValues()) ?: break
            if (++sends > MaxSendsPerRun) break
            val link = session() ?: break
            state = state.copy(saving = true, offline = false)
            val reply = try {
                val api = ModuleApi(link.serverUrl)
                try {
                    api.autosave(link.accessToken, link.companyCode, destination.save, plan.body)
                } finally {
                    api.close()
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: Exception) {
                AutosaveReply.Offline
            }
            when (val outcome = outcomeOf(reply)) {
                is AutosaveOutcome.Applied -> {
                    retries = 0
                    applySaved(plan, outcome)
                }
                is AutosaveOutcome.Invalid -> {
                    retries = 0
                    state = state.copy(saving = false, offline = false, saved = false, errors = outcome.errors, conflict = null, notice = null)
                }
                is AutosaveOutcome.Stop -> {
                    state = state.copy(saving = false, offline = false, stopped = outcome.message)
                    return
                }
                AutosaveOutcome.Retry -> {
                    state = state.copy(saving = false, offline = true)
                    if (++retries > maxRetries) return
                    withTimeoutOrNull(retryDelayMillis(retries)) { wake.receive() }
                }
            }
        }
        if (state.saving) state = state.copy(saving = false)
    }

    private fun applySaved(plan: AutosavePlan, outcome: AutosaveOutcome.Applied) {
        val saved = outcome.saved
        val merged = mergeServerValues(currentValues(), plan.snapshot, synced, plan.keys, saved.values, saved.conflicts)
        synced = merged.synced
        if (merged.values != currentValues()) writeValues(merged.values)
        if (destination.mode == UiAutosaveMode.Create && saved.saved) created = true
        saved.autosave?.let { destination = it }
        if (!released) saved.location?.let(applyLocation)
        state = state.copy(
            saving = false,
            offline = false,
            saved = true,
            errors = emptyMap(),
            conflict = saved.conflicts.entries.firstOrNull()?.let { it.key to it.value },
            notice = saved.notice,
        )
    }

    /** Hay algo que hacer antes de salir: un guardado en vuelo o por enviar, o una pregunta de descarte. */
    fun needsExitCheck(): Boolean {
        if (!active || abandoned) return false
        // Otra empresa u otro servidor: se abandona lo pendiente y no hay nada que preguntar.
        if (session() == null) return false
        val current = currentValues()
        return job?.isActive == true || debounce?.isActive == true || plan(current) != null || askDiscard(form, current, synced, state.errors)
    }

    /** Envia ya lo pendiente (cancela la espera) y espera a que termine; el llamador pone el limite de tiempo. */
    suspend fun flush(): FlushResult {
        debounce?.cancel()
        if (abandoned) return FlushResult.Clean
        if (!active) return FlushResult.Failed
        requestSave()
        job?.join()
        if (abandoned) return FlushResult.Clean
        val current = currentValues()
        return when {
            state.stopped != null || state.offline -> FlushResult.Failed
            // Quedan cambios que si se podian enviar y no salieron: no se guardaron.
            plan(current) != null -> FlushResult.Failed
            askDiscard(form, current, synced, state.errors) -> FlushResult.Blocked
            else -> FlushResult.Clean
        }
    }

    /** El usuario eligio salir perdiendo lo pendiente: no se intenta mas. */
    fun abandon() {
        abandoned = true
        debounce?.cancel()
        job?.cancel()
    }

    /** Sale del formulario sin destruir el host: avisa `done` (solo tras una creacion) sin esperar. */
    fun finish() {
        AutosaveBackground.scope.launch { sendDone() }
    }

    /**
     * El host se destruye (cambio de modulo, cierre): lo pendiente o en vuelo se termina en un ambito que lo sobrevive y despues
     * se avisa `done`. Ya no puede preguntar: lo incompleto se pierde.
     */
    fun release() {
        if (released) return
        debounce?.cancel()
        frozenValues = values()
        released = true
        val pending = active && !abandoned && plan(currentValues()) != null
        job?.cancel()
        job = null
        if (pending || (created && !doneSent)) {
            AutosaveBackground.scope.launch {
                if (pending) drain(DetachedRetries)
                sendDone()
            }
        }
    }

    private suspend fun sendDone() {
        val done = destination.done ?: return
        if (!created || doneSent) return
        val link = session() ?: return
        doneSent = true
        try {
            val api = ModuleApi(link.serverUrl)
            try {
                api.autosave(link.accessToken, link.companyCode, done, emptyMap())
            } finally {
                api.close()
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Exception) {
            // Es un aviso: si falla, el servidor lo da por hecho a los 2 minutos.
        }
    }

    private companion object {
        // Tope de envios seguidos de una tanda: evita un bucle si el servidor y la app no coinciden en lo guardado.
        const val MaxSendsPerRun = 20

        // Reintentos de un guardado terminado fuera del host (2, 4 y 8 s).
        const val DetachedRetries = 3
    }
}
