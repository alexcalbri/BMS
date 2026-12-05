package com.ideasdeveloper.bms.app.features.modules.ui

import com.ideasdeveloper.bms.ViewAsIds
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.features.modules.data.AutosaveReply
import com.ideasdeveloper.bms.ui.UiAutosaveFallback
import com.ideasdeveloper.bms.ui.UiAutosaveProtocol
import com.ideasdeveloper.bms.ui.UiField
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiFormSaved
import com.ideasdeveloper.bms.ui.UiNotice
import kotlin.random.Random

// Logica pura (sin Compose) del guardado automatico de formularios (UiForm.autosave; AUTOGUARDADO_CONTRATO.md §3): cuando se dispara
// cada campo, que se envia, como se fusiona la respuesta, que dice el pie y cuando preguntar «¿Descartar?». La app no tiene pruebas:
// toda decision va aqui, sin estado, para poder revisarla de un vistazo.

/** Cuando un campo pide guardar: [Debounced] al perder el foco o tras 1,5 s sin teclear; [Immediate] al cambiar; [Never] nunca. */
internal enum class AutosaveTrigger { Debounced, Immediate, Never }

internal fun triggerFor(fieldType: String): AutosaveTrigger = when (fieldType) {
    "password" -> AutosaveTrigger.Never
    "select", "dropdown", "boolean", "date", "datetime", "color", "files" -> AutosaveTrigger.Immediate
    // text, email, phone, url, number, textarea y los tipos que no conozca esta version.
    else -> AutosaveTrigger.Debounced
}

/** El campo se ve con los valores actuales (misma regla que el renderer: visibleWhen). */
internal fun isFieldVisible(field: UiField, values: Map<String, String>): Boolean =
    field.visibleWhen?.let { condition -> values[condition.key].orEmpty() in condition.values } ?: true

/** Requeridos visibles que siguen vacios (misma regla que el boton Guardar de ModuleForm). */
internal fun missingRequired(form: UiForm, values: Map<String, String>): List<UiField> =
    form.fields.filter { field ->
        isFieldVisible(field, values) && field.required && !field.readOnly && field.type != "password" && field.type != "boolean" &&
            values[field.key].orEmpty().isBlank()
    }

/** Claves cuyo valor difiere del ultimo sincronizado con el servidor (ausente = vacio). */
internal fun changedKeys(values: Map<String, String>, synced: Map<String, String>): Set<String> =
    (values.keys + synced.keys).filterTo(LinkedHashSet()) { values[it].orEmpty() != synced[it].orEmpty() }

/**
 * Claves que van en un parche de edicion: lo cambiado, sin los requeridos que quedaron vacios (se esperan a que se llenen) ni los
 * campos con un error de validacion pendiente (se reenvian cuando el usuario los toque).
 */
internal fun sendableKeys(form: UiForm, values: Map<String, String>, synced: Map<String, String>, errorKeys: Set<String>): Set<String> {
    val blank = missingRequired(form, values).mapTo(HashSet()) { it.key }
    return changedKeys(values, synced) - blank - errorKeys
}

/** Cuerpo de una edicion: solo [keys] mas `_base` con esos mismos campos tal como estaban sincronizados. */
internal fun buildEditBody(values: Map<String, String>, synced: Map<String, String>, keys: Set<String>): Map<String, String> =
    keys.associateWith { values[it].orEmpty() } +
        (UiAutosaveProtocol.Base to UiAutosaveProtocol.encodeBase(keys.associateWith { synced[it].orEmpty() }))

/** Cuerpo de una creacion: todos los valores (campos y claves extra) mas la clave de idempotencia. */
internal fun buildCreateBody(values: Map<String, String>, draftKey: String): Map<String, String> =
    values + (UiAutosaveProtocol.DraftKey to draftKey)

/**
 * Contexto con el que puede salir un envio del autoguardado: el vigente ([current], con el token renovado) solo si sigue siendo la
 * misma empresa y el mismo servidor que cuando se creo el controlador ([pinned]); null si cambiaron (el controlador abandona).
 */
internal fun sendContextOrNull(pinned: ModuleCallContext, current: ModuleCallContext): ModuleCallContext? =
    if (pinned.companyCode == current.companyCode && pinned.serverUrl == current.serverUrl) current else null

/** UUID v4 en texto: la clave de idempotencia de una creacion (se genera una vez por formulario). */
internal fun newDraftKey(random: Random = Random.Default): String {
    val bytes = random.nextBytes(16)
    bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x40).toByte()
    bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
    val hex = bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}"
}

/** Valores del formulario y valores sincronizados tras aplicar una respuesta del servidor. */
internal data class ServerMerge(val values: Map<String, String>, val synced: Map<String, String>)

/**
 * Aplica lo que respondio el servidor. [sent] son los valores del formulario al salir la peticion y [sentKeys] las claves que
 * viajaron. Lo enviado y aceptado pasa a ser lo sincronizado; los valores del servidor se escriben solo en las claves que el
 * usuario no toco desde que salio la peticion ni tiene cambios sin enviar; esas pasan a ser la nueva base sincronizada.
 */
internal fun mergeServerValues(
    current: Map<String, String>,
    sent: Map<String, String>,
    syncedBefore: Map<String, String>,
    sentKeys: Set<String>,
    server: Map<String, String>,
    conflicts: Map<String, String>,
): ServerMerge {
    val values = current.toMutableMap()
    val synced = syncedBefore.toMutableMap()
    sentKeys.forEach { key -> if (key !in conflicts) synced[key] = sent[key].orEmpty() }
    (server + conflicts).forEach { (key, serverValue) ->
        val touched = current[key].orEmpty() != sent[key].orEmpty()
        val pending = key !in sentKeys && sent[key].orEmpty() != syncedBefore[key].orEmpty()
        if (!touched && !pending) values[key] = serverValue
        synced[key] = serverValue
    }
    return ServerMerge(values, synced)
}

/** Que hacer con la respuesta de un guardado. */
internal sealed interface AutosaveOutcome {
    data class Applied(val saved: UiFormSaved) : AutosaveOutcome
    data class Invalid(val errors: Map<String, String>) : AutosaveOutcome

    // Se detiene el guardado automatico de este formulario y reaparece el boton Guardar.
    data class Stop(val message: String) : AutosaveOutcome

    // Sin conexion, 5xx o creacion en curso (423): se conservan los cambios y se reintenta.
    data object Retry : AutosaveOutcome
}

internal fun outcomeOf(reply: AutosaveReply): AutosaveOutcome = when (reply) {
    AutosaveReply.Offline -> AutosaveOutcome.Retry
    is AutosaveReply.Saved ->
        if (reply.status == 422 || reply.result.errors.isNotEmpty()) {
            AutosaveOutcome.Invalid(reply.result.errors.ifEmpty { mapOf("" to tr("No se pudo guardar.")) })
        } else {
            AutosaveOutcome.Applied(reply.result)
        }
    is AutosaveReply.Refused -> when {
        reply.status >= 500 || reply.status == 423 || reply.code == UiAutosaveProtocol.CodeBusy -> AutosaveOutcome.Retry
        reply.code == ViewAsIds.ReadOnly -> AutosaveOutcome.Stop(tr("Solo lectura"))
        reply.status == 404 -> AutosaveOutcome.Stop(reply.message?.takeIf { it.isNotBlank() } ?: tr("Ese registro ya no está disponible."))
        reply.status == 403 -> AutosaveOutcome.Stop(reply.message?.takeIf { it.isNotBlank() } ?: tr("No tienes permiso para esta acción."))
        else -> AutosaveOutcome.Stop(reply.message?.takeIf { it.isNotBlank() } ?: tr("No se pudo guardar."))
    }
}

/** Espera antes del reintento numero [attempt] (1, 2, ...) sin conexion: 2, 4, 8 y 16 s; despues cada 30 s. */
internal fun retryDelayMillis(attempt: Int): Long = when {
    attempt <= 1 -> 2_000L
    attempt == 2 -> 4_000L
    attempt == 3 -> 8_000L
    attempt == 4 -> 16_000L
    else -> 30_000L
}

/**
 * Hay que preguntar «¿Descartar lo escrito?» al salir: faltan requeridos o hay un error de validacion pendiente **y** el usuario
 * escribio algo distinto de lo sincronizado (en una alta sin crear, de los valores iniciales). Sin cambios sale sin preguntar.
 */
internal fun askDiscard(form: UiForm, values: Map<String, String>, synced: Map<String, String>, errors: Map<String, String>): Boolean {
    val blocked = errors.isNotEmpty() || missingRequired(form, values).isNotEmpty()
    return blocked && changedKeys(values, synced).isNotEmpty()
}

/** Estado observable de un formulario con guardado automatico; el pie se deduce de el y de los valores actuales. */
data class AutosaveState(
    val saving: Boolean = false,
    val offline: Boolean = false,
    // La ultima operacion termino bien y no hay cambios nuevos.
    val saved: Boolean = false,
    // Clave de campo -> mensaje de la ultima validacion rechazada; "" = error del formulario entero.
    val errors: Map<String, String> = emptyMap(),
    // Campo en conflicto -> valor que quedo en el servidor.
    val conflict: Pair<String, String>? = null,
    val notice: UiNotice? = null,
    // Mensaje de la parada (403/404...): el guardado automatico ya no esta activo.
    val stopped: String? = null,
)

/** Lo que dice el pie bajo el formulario. */
internal sealed interface AutosaveFooter {
    data object Empty : AutosaveFooter
    data object Saving : AutosaveFooter
    data object Saved : AutosaveFooter
    data object Offline : AutosaveFooter
    data class Missing(val labels: List<String>, val fallbacks: List<UiAutosaveFallback>) : AutosaveFooter
    data class Review(val labels: List<String>, val message: String?) : AutosaveFooter
    data class Conflict(val label: String, val value: String) : AutosaveFooter
    data class Notice(val text: String, val tone: String) : AutosaveFooter
    data class Stopped(val message: String) : AutosaveFooter
}

/**
 * Pie segun el estado. [missing] son los requeridos vacios y [edited] si hay cambios sin sincronizar: «Faltan» solo aparece cuando
 * el usuario ya escribio algo (una alta sin cambios deja el pie vacio). Solo se ofrecen los atajos de [fallbacks] cuyo campo falta.
 */
internal fun footer(
    state: AutosaveState,
    missing: List<UiField>,
    fallbacks: List<UiAutosaveFallback>,
    edited: Boolean,
    labelOf: (String) -> String,
): AutosaveFooter {
    state.stopped?.let { return AutosaveFooter.Stopped(it) }
    if (state.offline) return AutosaveFooter.Offline
    if (state.saving) return AutosaveFooter.Saving
    if (state.errors.isNotEmpty()) {
        return AutosaveFooter.Review(state.errors.keys.filter { it.isNotEmpty() }.map(labelOf), state.errors[""])
    }
    if (missing.isNotEmpty() && edited) {
        val keys = missing.mapTo(HashSet()) { it.key }
        return AutosaveFooter.Missing(missing.map { it.label }, fallbacks.filter { it.field in keys })
    }
    state.conflict?.let { return AutosaveFooter.Conflict(labelOf(it.first), it.second) }
    state.notice?.let { return AutosaveFooter.Notice(it.text, it.tone) }
    if (state.saved) return AutosaveFooter.Saved
    return AutosaveFooter.Empty
}

/** Resultado de vaciar un formulario al salir (flush). */
enum class FlushResult {
    // Todo guardado (o nada que guardar).
    Clean,

    // Quedan requeridos vacios o errores de validacion y el usuario escribio algo: preguntar «¿Descartar?».
    Blocked,

    // No se pudo guardar (sin conexion, rechazo o tiempo agotado): preguntar si sale perdiendo los cambios.
    Failed,
}
