package com.ideasdeveloper.bms.app.features.printing

import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.platform.PrintSendError
import com.ideasdeveloper.bms.app.core.platform.PrintSendResult
import com.ideasdeveloper.bms.app.core.platform.PrinterAddress
import com.ideasdeveloper.bms.app.core.platform.printHtml
import com.ideasdeveloper.bms.app.core.platform.sendRaw
import com.ideasdeveloper.bms.app.core.platform.supportedPrinterKinds
import com.ideasdeveloper.bms.app.core.platform.ticketsToHtml
import com.ideasdeveloper.bms.app.core.printing.DevicePrinterConfig
import com.ideasdeveloper.bms.app.core.printing.DevicePrinters
import com.ideasdeveloper.bms.app.features.modules.data.ModuleApi
import com.ideasdeveloper.bms.app.features.modules.data.ModuleException
import com.ideasdeveloper.bms.app.features.printing.data.PrintTargetsCache
import com.ideasdeveloper.bms.printing.EscPosEncoder
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiPrint
import com.ideasdeveloper.bms.ui.UiPrintJob
import com.ideasdeveloper.bms.ui.UiPrintOutcome
import com.ideasdeveloper.bms.ui.UiPrintOutcomes
import com.ideasdeveloper.bms.ui.UiPrintReport
import com.ideasdeveloper.bms.ui.UiPrintTargets
import com.ideasdeveloper.bms.ui.UiScreen
import com.ideasdeveloper.bms.ui.UiTone
import kotlinx.coroutines.CancellationException

// Ejecuta una acción de impresión: pide los trabajos al módulo, los manda a la impresora de este equipo (o al diálogo del navegador),
// cuenta el resultado al módulo y arma el aviso final. El servidor nunca se conecta a una impresora.

// ── Resultado ──

// Cómo salió cada trabajo; las listas llevan las claves de destino del módulo, sin repetir.
data class PrintRunSummary(
    val outcomes: List<UiPrintOutcome>,
    val sent: List<String> = emptyList(),
    val missing: List<String> = emptyList(),
    val failed: List<String> = emptyList(),
    val browser: Boolean = false,
    // La plataforma no tiene cómo imprimir (ni impresoras ni diálogo del navegador).
    val unavailable: Boolean = false,
)

// Lo que el host muestra al terminar. [attention]: algo no salió y hay que avisar con un diálogo; [canConfigure]: puede abrir las impresoras.
data class PrintActionOutcome(
    val screen: UiScreen?,
    val notice: UiNotice?,
    val attention: Boolean,
    val canConfigure: Boolean,
)

// ── Público ──

object PrintRunner {
    // Tope de trabajos por acción: un módulo no puede inundar la impresora.
    private const val MaxJobs = 20

    /**
     * Manda los [jobs] de un módulo. El destino de cada uno se busca como `<moduleId>.<destino>` en [config]. Con [kinds] vacío
     * (web) todos van en un solo diálogo del navegador. [send] y [browser] se pueden sustituir en pruebas.
     */
    suspend fun execute(
        jobs: List<UiPrintJob>,
        moduleId: String,
        config: DevicePrinterConfig,
        kinds: Set<String> = supportedPrinterKinds,
        send: suspend (PrinterAddress, ByteArray) -> PrintSendResult = { address, bytes -> sendRaw(address, bytes) },
        browser: (String) -> Boolean = { html -> printHtml(html) },
    ): PrintRunSummary {
        val limited = jobs.take(MaxJobs)
        if (limited.isEmpty()) return PrintRunSummary(emptyList())
        if (kinds.isEmpty()) return runInBrowser(limited, browser)

        val outcomes = mutableListOf<UiPrintOutcome>()
        val sent = linkedSetOf<String>()
        val missing = linkedSetOf<String>()
        val failed = linkedSetOf<String>()
        for (job in limited) {
            val printer = DevicePrinters.resolve(config, DevicePrinters.globalKey(moduleId, job.target))
            if (printer == null) {
                outcomes += UiPrintOutcome(job.id, UiPrintOutcomes.NoPrinter)
                missing += job.target
                continue
            }
            val address = printer.address()
            if (address == null || printer.kind !in kinds) {
                outcomes += UiPrintOutcome(job.id, UiPrintOutcomes.Failed, ErrorSystem)
                failed += job.target
                continue
            }
            // El cajón solo se abre si el ticket lo pide y la impresora lo tiene.
            val document = job.document.copy(openDrawer = job.document.openDrawer && printer.drawer)
            val bytes = EscPosEncoder.encode(document, printer.columns, printer.codepageValue(), job.copies.coerceIn(1, EscPosEncoder.MaxCopies))
            when (val result = send(address, bytes)) {
                PrintSendResult.Sent -> {
                    outcomes += UiPrintOutcome(job.id, UiPrintOutcomes.Sent)
                    sent += job.target
                }
                is PrintSendResult.Failed -> {
                    outcomes += UiPrintOutcome(job.id, UiPrintOutcomes.Failed, errorCode(result.error))
                    failed += job.target
                }
            }
        }
        return PrintRunSummary(outcomes, sent.toList(), missing.toList(), failed.toList())
    }

    // Texto del aviso final y su tono. [labels]: nombre visible por destino; sin él se usa la clave del destino.
    fun notice(summary: PrintRunSummary, labels: (String) -> String): UiNotice? {
        if (summary.outcomes.isEmpty()) return null
        if (summary.unavailable) return UiNotice(tr("Este equipo todavía no puede imprimir."), UiTone.Warning)
        if (summary.browser) return UiNotice(tr("Enviado al diálogo de impresión del navegador."), UiTone.Info)
        val parts = buildList {
            if (summary.sent.isNotEmpty()) add(tr("Enviado a {0}.", summary.sent.joinToString(", ", transform = labels)))
            if (summary.missing.isNotEmpty()) add(tr("Sin impresora para {0} en este equipo.", summary.missing.joinToString(", ", transform = labels)))
            if (summary.failed.isNotEmpty()) add(tr("No se pudo imprimir en {0}.", summary.failed.joinToString(", ", transform = labels)))
        }
        val tone = when {
            summary.failed.isNotEmpty() -> UiTone.Danger
            summary.missing.isNotEmpty() -> UiTone.Warning
            else -> UiTone.Success
        }
        return UiNotice(parts.joinToString(" "), tone)
    }

    // ── Ayudas ──

    // Todos los trabajos (con sus copias) en un solo documento HTML y un solo diálogo.
    private fun runInBrowser(jobs: List<UiPrintJob>, browser: (String) -> Boolean): PrintRunSummary {
        val documents = jobs.flatMap { job -> List(job.copies.coerceIn(1, EscPosEncoder.MaxCopies)) { job.document } }
        return if (browser(ticketsToHtml(documents))) {
            PrintRunSummary(jobs.map { UiPrintOutcome(it.id, UiPrintOutcomes.Browser) }, browser = true)
        } else {
            PrintRunSummary(jobs.map { UiPrintOutcome(it.id, UiPrintOutcomes.NoPrinter) }, missing = jobs.map { it.target }.distinct(), unavailable = true)
        }
    }

    private const val ErrorSystem = "system_error"

    // Códigos que se cuentan al módulo: nunca texto libre.
    private fun errorCode(error: PrintSendError): String = when (error) {
        PrintSendError.Timeout -> "timeout"
        PrintSendError.Refused -> "refused"
        PrintSendError.Unreachable -> "unreachable"
        PrintSendError.NotAllowed -> "not_allowed"
        PrintSendError.SystemError -> ErrorSystem
        PrintSendError.Unsupported -> "unsupported"
    }
}

// ── Acción completa ──

/**
 * Ejecuta una [UiPrint]: pide los trabajos, imprime, informa al módulo si pidió [com.ideasdeveloper.bms.ui.UiPrintResult.reportRoute]
 * y devuelve lo que el host debe mostrar. Un error del servidor al pedir los trabajos sale como [ModuleException].
 */
suspend fun runPrintAction(
    api: ModuleApi,
    serverUrl: String,
    accessToken: String,
    companyCode: String,
    action: UiPrint,
    formValues: Map<String, String>?,
): PrintActionOutcome {
    val result = api.printJobs(accessToken, companyCode, action, formValues)
    val moduleId = moduleIdOf(action.route)
    val summary = PrintRunner.execute(result.jobs, moduleId, DevicePrinters.load(serverUrl, companyCode))

    // El informe es de mejor esfuerzo: si falla, se avisa pero lo impreso ya salió.
    var reportScreen: UiScreen? = null
    var reportFailed = false
    val reportRoute = result.reportRoute
    if (reportRoute != null && summary.outcomes.isNotEmpty()) {
        try {
            reportScreen = api.printReport(accessToken, companyCode, reportRoute, UiPrintReport(summary.outcomes))
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: ModuleException) {
            reportFailed = true
        }
    }

    // Los nombres de los destinos y el permiso salen de la lista del servidor; sin ella se usan las claves.
    val targets = if (summary.outcomes.isEmpty()) null else PrintTargetsCache.get(serverUrl, accessToken, companyCode)
    val printNotice = PrintRunner.notice(summary) { key -> labelOf(targets, moduleId, key) }
    val reportNotice = if (reportFailed) UiNotice(tr("No se pudo avisar al módulo del resultado de la impresión."), UiTone.Warning) else null
    val attention = summary.missing.isNotEmpty() || summary.failed.isNotEmpty()
    return PrintActionOutcome(
        screen = reportScreen ?: result.screen,
        notice = mergeNotices(listOfNotNull(result.notice, printNotice, reportNotice)),
        attention = attention,
        canConfigure = targets?.canConfigure == true && supportedPrinterKinds.isNotEmpty(),
    )
}

// ── Ayudas ──

// `/modules/<id>/...` -> `<id>`; el Core no conoce los módulos, solo toma el segmento de la ruta.
private fun moduleIdOf(route: String): String = route.removePrefix("/modules/").substringBefore('/')

private fun labelOf(targets: UiPrintTargets?, moduleId: String, key: String): String =
    targets?.groups?.firstOrNull { it.moduleId == moduleId }?.targets?.firstOrNull { it.key == key }?.label ?: key

// Un solo aviso: los textos en líneas y el tono más grave.
private fun mergeNotices(notices: List<UiNotice>): UiNotice? {
    if (notices.isEmpty()) return null
    val order = listOf(UiTone.Danger, UiTone.Warning, UiTone.Success, UiTone.Info, UiTone.Neutral)
    val tone = notices.minByOrNull { order.indexOf(it.tone).let { index -> if (index < 0) order.size else index } }?.tone ?: UiTone.Info
    return UiNotice(notices.joinToString("\n") { it.text }, tone)
}
