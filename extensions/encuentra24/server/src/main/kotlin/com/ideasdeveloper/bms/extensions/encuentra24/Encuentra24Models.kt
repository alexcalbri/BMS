package com.ideasdeveloper.bms.extensions.encuentra24

import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import java.time.Instant

/** Ajustes de Encuentra24 (la API key llega ya abierta). Los guarda esta extension en ext_encuentra24__settings; el CRM solo los muestra. */
data class CrmEncuentra24Settings(
    val enabled: Boolean,
    val apiKey: String?,
    val slug: String?,
    val lastSync: Instant?,
    val lastResult: String,
    val lastError: String,
) {
    val ready get() = enabled && !apiKey.isNullOrBlank() && !slug.isNullOrBlank()

    // Nunca imprimir la API key (este objeto puede acabar en logs).
    override fun toString(): String =
        "CrmEncuentra24Settings(enabled=$enabled, apiKey=${if (apiKey.isNullOrBlank()) "null" else "***"}, slug=$slug, lastSync=$lastSync, lastResult=$lastResult, lastError=$lastError)"

    companion object {
        // Lo que se ve sin ajustes guardados: todo apagado.
        val Disabled = CrmEncuentra24Settings(enabled = false, apiKey = null, slug = null, lastSync = null, lastResult = "", lastError = "")

        /** Los valores del formulario de Integraciones; la API key sale enmascarada. */
        fun formValues(settings: CrmEncuentra24Settings) = mapOf(
            "enabled" to settings.enabled.toString(),
            "apiKey" to CrmHost.maskSecret(settings.apiKey),
            "slug" to settings.slug.orEmpty(),
        )
    }
}

/** Lo que dejo una importacion de Encuentra24. */
data class CrmEncuentra24SyncResult(val imported: Int, val existing: Int, val withoutContact: Int, val spam: Int, val failed: Int, val firstError: String = "") {
    override fun toString() = "$imported importados, $existing ya existentes, $withoutContact sin contacto, $spam spam, $failed con error" +
        if (firstError.isNotEmpty()) " (primer error: $firstError)" else ""
}

class CrmEncuentra24Exception(message: String) : Exception(message)
