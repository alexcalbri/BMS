package com.ideasdeveloper.bms.app.core.platform

import com.ideasdeveloper.bms.printing.LaidFeed
import com.ideasdeveloper.bms.printing.LaidQr
import com.ideasdeveloper.bms.printing.LaidText
import com.ideasdeveloper.bms.printing.TicketAlign
import com.ideasdeveloper.bms.printing.TicketDocument
import com.ideasdeveloper.bms.printing.TicketLayout

// Impresión por el diálogo del navegador (web): arma el HTML monoespaciado de los tickets con TicketLayout y lo manda a imprimir.

// ── Por plataforma ──

// Imprime [html] con el diálogo del navegador; devuelve false si la plataforma no lo tiene (todas menos la web).
expect fun printHtml(html: String): Boolean

// Verdadero si esta plataforma imprime con el diálogo del navegador (solo la web).
expect val supportsBrowserPrint: Boolean

// ── HTML del ticket ──

// Ancho en caracteres con que se dibuja en el navegador (el navegador no conoce la impresora).
const val BrowserTicketColumns = 42

// Un documento HTML con todos los tickets, uno por página. El texto del ticket siempre se escapa: nunca entra como HTML.
fun ticketsToHtml(documents: List<TicketDocument>, columns: Int = BrowserTicketColumns): String {
    val body = StringBuilder()
    documents.forEach { document ->
        body.append("<section class=\"t\">")
        TicketLayout.layout(document, columns).forEach { line ->
            when (line) {
                is LaidText -> {
                    val classes = buildString {
                        append(
                            when (line.align) {
                                TicketAlign.Center -> "c"
                                TicketAlign.Right -> "r"
                                else -> "l"
                            },
                        )
                        if (line.bold) append(" b")
                        if (line.double) append(" d")
                    }
                    body.append("<div class=\"").append(classes).append("\">").append(escapeHtml(line.text).ifEmpty { "&nbsp;" }).append("</div>")
                }
                is LaidQr -> body.append("<div class=\"c\">[QR] ").append(escapeHtml(line.data)).append("</div>")
                is LaidFeed -> repeat(line.lines) { body.append("<div>&nbsp;</div>") }
            }
        }
        body.append("</section>")
    }
    return "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><style>$TicketCss</style></head><body>$body</body></html>"
}

// Escapa los cinco caracteres con significado en HTML.
fun escapeHtml(text: String): String = buildString(text.length + 16) {
    for (c in text) {
        when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(c)
        }
    }
}

private val TicketCss = """
    @page { margin: 4mm; }
    body { margin: 0; font-family: "Courier New", monospace; font-size: 12px; color: #000; background: #fff; }
    .t { width: ${BrowserTicketColumns}ch; white-space: pre; page-break-after: always; }
    .t:last-child { page-break-after: auto; }
    .l { text-align: left; } .c { text-align: center; } .r { text-align: right; }
    .b { font-weight: bold; } .d { font-size: 24px; }
""".trimIndent()
