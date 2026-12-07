package com.ideasdeveloper.bms.app.features.shell.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.features.shell.data.HomeSummariesApi
import com.ideasdeveloper.bms.app.features.shell.data.HomeSummariesLoad
import com.ideasdeveloper.bms.app.features.shell.data.HomeSummariesSave
import com.ideasdeveloper.bms.app.features.shell.data.SidebarQuery
import com.ideasdeveloper.bms.ui.UiHomeSummaries
import kotlinx.coroutines.delay

internal enum class HomeSummariesPhase {
    Loading,
    Ready,

    // El servidor es anterior al Core 0.20.0 (404 sin ?company=): no hay resumenes que dar.
    Unsupported,
    Failed,
}

/** Estado de los resumenes de la vista principal: lo ultimo que dio el servidor para la empresa o «Todas» elegida en la barra lateral. */
@Stable
internal class HomeSummariesController {
    var phase by mutableStateOf(HomeSummariesPhase.Loading)
        private set
    var summaries by mutableStateOf<UiHomeSummaries?>(null)
        private set
    var errorMessage by mutableStateOf<String?>(null)
        private set

    /** Pide los resumenes. Con datos ya a la vista no los quita mientras llegan los nuevos (salvo que cambie de empresa a «Todas»). */
    // Cada carga lleva su numero: solo la ultima aplica su resultado (una respuesta tardia de otra empresa se descarta).
    private val epoch = LoadEpoch()

    /** Quita lo que hubiera a la vista (de otra empresa u observacion) y vuelve a «cargando»; no cancela cargas en curso, que se descartan solas al llegar otra. */
    fun clear() {
        summaries = null
        errorMessage = null
        phase = HomeSummariesPhase.Loading
    }

    suspend fun load(link: SidebarConnection, query: SidebarQuery) {
        val ticket = epoch.bump()
        if (phase != HomeSummariesPhase.Ready) phase = HomeSummariesPhase.Loading
        val api = try {
            HomeSummariesApi(link.serverUrl)
        } catch (_: IllegalArgumentException) {
            fail(tr("No se pudieron cargar los resúmenes."))
            return
        }
        // Un 429 (ya hay una peticion igual en curso en el servidor) se reintenta en silencio tras 1 s, hasta dos veces; la espera se
        // cancela con la corrutina. Solo si sigue fallando se muestra el error.
        val result = try {
            var current = api.load(link.accessToken, link.companyCode, query)
            var retries = 0
            while (current is HomeSummariesLoad.Busy && retries < BusyRetries) {
                retries++
                delay(BusyRetryDelayMillis)
                if (!epoch.isCurrent(ticket)) break
                current = api.load(link.accessToken, link.companyCode, query)
            }
            current
        } finally {
            // Tambien al cancelarse durante la espera del reintento.
            api.close()
        }
        if (!epoch.isCurrent(ticket)) return
        when (result) {
            is HomeSummariesLoad.Busy -> fail(result.message)
            is HomeSummariesLoad.Loaded -> {
                summaries = result.summaries
                errorMessage = null
                phase = HomeSummariesPhase.Ready
            }
            // Con la empresa elegida ya no disponible se trata como error (la barra lateral vuelve a la de la sesion por su lado).
            HomeSummariesLoad.NotFound -> if (query == SidebarQuery.Default) {
                summaries = null
                phase = HomeSummariesPhase.Unsupported
            } else {
                fail(tr("No se pudieron cargar los resúmenes."))
            }
            is HomeSummariesLoad.Failed -> fail(result.message)
        }
    }

    private companion object {
        const val BusyRetries = 2
        const val BusyRetryDelayMillis = 1_000L
    }

    private fun fail(message: String) {
        errorMessage = message
        phase = HomeSummariesPhase.Failed
    }

    /** Guarda la eleccion; devuelve el mensaje de error o nulo si se guardo. */
    suspend fun save(link: SidebarConnection, ids: List<String>): String? {
        val api = try {
            HomeSummariesApi(link.serverUrl)
        } catch (_: IllegalArgumentException) {
            return tr("No se pudo guardar la elección.")
        }
        val result = try {
            api.saveSelection(link.accessToken, link.companyCode, ids)
        } finally {
            api.close()
        }
        return when (result) {
            HomeSummariesSave.Saved -> null
            HomeSummariesSave.TooMany -> tr("Hay demasiados resúmenes elegidos. Quita alguno e inténtalo de nuevo.")
            is HomeSummariesSave.Failed -> result.message
        }
    }
}
