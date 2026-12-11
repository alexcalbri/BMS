package com.ideasdeveloper.bms.printing

/*
 * Maquetado del ticket neutro en columnas de texto: ajusta las palabras al ancho y alinea las dos columnas. Lo usan el codificador
 * ESC/POS, el HTML del navegador y las pruebas, así que los tres imprimen el mismo ticket.
 */

/** Una línea ya maquetada. */
sealed interface LaidLine

/** Texto de una sola línea física, sin relleno: [align] lo aplica quien dibuja ([TicketLayout.plainText] rellena con espacios). */
data class LaidText(val text: String, val align: String = TicketAlign.Left, val bold: Boolean = false, val double: Boolean = false) : LaidLine

data class LaidQr(val data: String) : LaidLine

data class LaidFeed(val lines: Int) : LaidLine

object TicketLayout {
    const val MinColumns = 16
    const val MaxColumns = 96
    const val MaxQrChars = 300
    const val MaxFeed = 20

    // ── Público ──

    /** Las líneas físicas del documento para una impresora de [columns] caracteres de ancho; las líneas desconocidas no salen. */
    fun layout(doc: TicketDocument, columns: Int): List<LaidLine> {
        val width = columns.coerceIn(MinColumns, MaxColumns)
        val out = mutableListOf<LaidLine>()
        for (line in doc.lines) {
            when (line) {
                is TicketText -> {
                    val double = line.size == TicketSize.Double
                    val align = if (line.align == TicketAlign.Center || line.align == TicketAlign.Right) line.align else TicketAlign.Left
                    wrap(line.text, if (double) maxOf(width / 2, 1) else width).forEach { out += LaidText(it, align, line.bold, double) }
                }
                is TicketColumns -> columnsLines(line.left, line.right, width).forEach { out += LaidText(it, TicketAlign.Left, line.bold) }
                is TicketSeparator -> out += LaidText((line.char.firstOrNull { it >= ' ' } ?: '-').toString().repeat(width))
                is TicketFeed -> out += LaidFeed(line.lines.coerceIn(0, MaxFeed))
                is TicketQr -> line.data.take(MaxQrChars).takeIf { it.isNotEmpty() }?.let { out += LaidQr(it) }
                is TicketUnknownLine -> Unit
            }
        }
        return out
    }

    /** El ticket como texto plano, con el alineado hecho con espacios (sin espacios al final de la línea). */
    fun plainText(doc: TicketDocument, columns: Int): String {
        val width = columns.coerceIn(MinColumns, MaxColumns)
        return layout(doc, width).flatMap { line ->
            when (line) {
                is LaidText -> {
                    val w = if (line.double) maxOf(width / 2, 1) else width
                    listOf(
                        when (line.align) {
                            TicketAlign.Center -> " ".repeat(maxOf((w - line.text.length) / 2, 0)) + line.text
                            TicketAlign.Right -> line.text.padStart(w)
                            else -> line.text
                        },
                    )
                }
                is LaidQr -> listOf("[QR] ${line.data}")
                is LaidFeed -> List(line.lines) { "" }
            }
        }.joinToString("\n")
    }

    // ── Ayudas ──

    // Ajusta [text] a [width] por palabras; una palabra más larga que el ancho se parte. Un salto de línea del texto es un párrafo nuevo.
    private fun wrap(text: String, width: Int): List<String> {
        val result = mutableListOf<String>()
        for (paragraph in text.replace("\r", "").split('\n')) {
            var current = ""
            for (word in paragraph.split(' ').filter { it.isNotEmpty() }) {
                var rest = word
                if (current.isNotEmpty() && current.length + 1 + rest.length <= width) {
                    current += " $rest"
                    continue
                }
                if (current.isNotEmpty()) result += current.also { current = "" }
                while (rest.length > width) {
                    result += rest.take(width)
                    rest = rest.drop(width)
                }
                current = rest
            }
            result += current
        }
        // Un texto vacío (o solo espacios) sale como una línea en blanco; los párrafos vacíos del final no.
        return if (result.all { it.isEmpty() }) listOf("") else result
    }

    // [left] a la izquierda y [right] pegado a la derecha en la primera línea; si [left] no cabe, sigue en las líneas de abajo.
    private fun columnsLines(left: String, right: String, width: Int): List<String> {
        val r = right.replace('\n', ' ').trim()
        if (r.length >= width - 1) return wrap(left, width).filter { it.isNotEmpty() } + r.take(width).padStart(width)
        val leftWidth = width - r.length - 1
        val parts = wrap(left.replace('\n', ' '), leftWidth)
        val first = parts.first().padEnd(leftWidth) + " " + r
        return listOf(first) + parts.drop(1)
    }
}
