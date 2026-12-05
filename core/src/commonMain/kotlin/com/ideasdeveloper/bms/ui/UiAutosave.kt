package com.ideasdeveloper.bms.ui

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/**
 * Guardado automático de un UiForm (Core 0.22.0, app 0.19.0). La app envía [save] con la cabecera
 * [UiAutosaveProtocol.Header] y el servidor responde UiFormSaved (nunca UiScreen). Apps viejas lo ignoran
 * y siguen con UiForm.submit, que el servidor SIEMPRE sigue enviando.
 */
@Serializable
data class UiAutosave(
    // Ruta, parámetros y formId a los que se envía cada guardado (método POST).
    val save: UiRequest,
    // "create": aún no hay registro; se envía todo cuando están los requeridos. "edit": se envía el parche.
    val mode: String = UiAutosaveMode.Edit,
    // Aviso de "el usuario salió del formulario" (sin esperar respuesta). Solo tras una creación.
    val done: UiRequest? = null,
    // Atajos para completar un requerido pendiente (p. ej. «Usar correo genérico»).
    val fallbacks: List<UiAutosaveFallback>? = null,
)

object UiAutosaveMode {
    const val Create = "create"
    const val Edit = "edit"
}

/** En el pie, junto a «Faltan: [field]», un enlace [label] que escribe [set] en el formulario y guarda al instante. */
@Serializable
data class UiAutosaveFallback(val field: String, val label: String, val set: Map<String, String>)

/** Respuesta de un guardado automático. */
@Serializable
data class UiFormSaved(
    // true si se escribió algo (alta o cambio).
    val saved: Boolean,
    // Valores normalizados del formulario tras guardar (todos los campos que el servidor conoce).
    val values: Map<String, String> = emptyMap(),
    // Clave de campo -> mensaje. La clave "" es un error del formulario entero.
    val errors: Map<String, String> = emptyMap(),
    // Campos que otra persona cambió desde _base: clave -> valor que quedó en el servidor (el del parche NO se aplicó).
    val conflicts: Map<String, String> = emptyMap(),
    // Destino de los próximos guardados; null = el mismo de antes.
    val autosave: UiAutosave? = null,
    // Dónde vive ahora el registro (tras crear).
    val location: UiNavigate? = null,
    // Aviso discreto opcional (se muestra en el pie, no como banner).
    val notice: UiNotice? = null,
)

object UiAutosaveProtocol {
    const val Header = "X-Ui-Autosave"          // valor "1"
    const val DraftKey = "_draftKey"            // UUID v4 en texto, solo en mode=create
    const val Base = "_base"                    // JSON de un objeto {clave: valor} codificado COMO TEXTO
    const val CodeGone = "UI_AUTOSAVE_GONE"     // 404: el registro ya no existe o ya no se ve
    const val CodeBusy = "UI_AUTOSAVE_BUSY"     // 423: la creación con esa _draftKey sigue en curso
    const val CodeKeyTaken = "UI_AUTOSAVE_KEY_TAKEN" // 409: la _draftKey es de otro usuario o módulo
    const val DebounceMillis = 1500L

    private val map = MapSerializer(String.serializer(), String.serializer())
    fun encodeBase(base: Map<String, String>): String = UiJson.encodeToString(map, base)
    fun decodeBase(text: String?): Map<String, String> =
        text?.takeIf { it.isNotBlank() }?.let { runCatching { UiJson.decodeFromString(map, it) }.getOrNull() }.orEmpty()
    // Claves reservadas (empiezan por "_"): nunca son campos.
    fun fieldsOf(body: Map<String, String>): Map<String, String> = body.filterKeys { !it.startsWith("_") }

    /**
     * Aplica [patch] sobre [current]. Un campo está en conflicto si el servidor cambió desde [base]
     * (current != base) y el parche trae otro valor (patch != current). [ignore]: claves sin control de conflicto.
     */
    fun merge(current: Map<String, String>, patch: Map<String, String>, base: Map<String, String>, ignore: Set<String> = emptySet()): UiAutosaveMerge {
        val conflicts = patch.filter { (k, v) -> k !in ignore && k in base && current[k].orEmpty() != base[k].orEmpty() && v != current[k].orEmpty() }
            .mapValues { current[it.key].orEmpty() }
        return UiAutosaveMerge(current + patch.filterKeys { it !in conflicts }, conflicts)
    }
}

data class UiAutosaveMerge(val values: Map<String, String>, val conflicts: Map<String, String>)

/** El formulario [formId] dentro de [nodes] (recorre columnas, filas, rejillas y tarjetas). */
fun findUiForm(nodes: List<UiNode>, formId: String): UiForm? {
    nodes.forEach { node ->
        when (node) {
            is UiForm -> if (node.id == formId) return node
            is UiColumn -> findUiForm(node.children, formId)?.let { return it }
            is UiRow -> findUiForm(node.children, formId)?.let { return it }
            is UiGrid -> findUiForm(node.children, formId)?.let { return it }
            is UiCard -> findUiForm(node.children + node.actions, formId)?.let { return it }
            else -> Unit
        }
    }
    return null
}
