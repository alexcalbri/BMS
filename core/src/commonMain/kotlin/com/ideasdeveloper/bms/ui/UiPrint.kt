package com.ideasdeveloper.bms.ui

import com.ideasdeveloper.bms.printing.TicketDocument
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/*
 * Impresión pedida por un módulo (Core 0.29.0). El servidor no se conecta a ninguna impresora: describe el ticket (TicketDocument)
 * y la app lo codifica y lo envía a la impresora que ese equipo asignó al destino (UiPrintTargets). Una app anterior decodifica la
 * acción como UiUnknownAction y desactiva el control.
 */

/**
 * Llama a la ruta [route] del módulo; su respuesta es una [UiPrintResult] con los trabajos a imprimir (y, si quiere, un aviso
 * o la pantalla que sigue).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class UiPrint(
    val route: String,
    val method: String = "POST",
    val params: Map<String, String> = emptyMap(),
    override val formId: String? = null,
    @EncodeDefault override val type: String = "print",
) : UiAction

/** Un ticket para un destino. [id] es la referencia del módulo (hasta 120 caracteres); [copies] va de 1 a 3. */
@Serializable
data class UiPrintJob(
    val id: String,
    // Clave de destino del módulo (`UiPrintTarget.key`).
    val target: String,
    val document: TicketDocument,
    val copies: Int = 1,
)

/** Respuesta de la ruta de una [UiPrint]. [reportRoute]: ruta del módulo a la que la app envía el [UiPrintReport] al terminar. */
@Serializable
data class UiPrintResult(
    val jobs: List<UiPrintJob> = emptyList(),
    val notice: UiNotice? = null,
    val screen: UiScreen? = null,
    val reportRoute: String? = null,
)

/** Lo que la app cuenta al módulo de cada trabajo: solo códigos, nunca texto libre. */
@Serializable
data class UiPrintReport(val results: List<UiPrintOutcome>)

@Serializable
data class UiPrintOutcome(val jobId: String, val outcome: String, val errorCode: String? = null)

/** Valores de [UiPrintOutcome.outcome]. «sent» es que los bytes salieron, no que haya papel: la versión 1 no lee el estado de la impresora. */
object UiPrintOutcomes {
    const val Sent = "sent"
    const val NoPrinter = "no_printer"
    const val Failed = "failed"
    const val Browser = "browser"
}
