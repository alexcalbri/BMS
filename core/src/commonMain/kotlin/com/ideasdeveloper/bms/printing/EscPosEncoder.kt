package com.ideasdeveloper.bms.printing

/*
 * Convierte un TicketDocument en bytes ESC/POS: ESC @ (inicio), ESC t (página de códigos), ESC a (alineación), ESC E (negrita),
 * GS ! (tamaño doble), GS ( k (QR), ESC p (cajón) y GS V 66 (corte). Código común puro: se prueba en el servidor y lo usa la app.
 */
object EscPosEncoder {
    const val MaxCopies = 3
    private const val ESC = 0x1B
    private const val GS = 0x1D
    private const val LF = 0x0A

    /** El ticket en bytes para una impresora de [columns] caracteres y la página [codepage]; [copies] (1 a 3) copias seguidas. */
    fun encode(doc: TicketDocument, columns: Int, codepage: TicketCodepage, copies: Int = 1): ByteArray {
        val laid = TicketLayout.layout(doc, columns)
        val out = Bytes()
        out.add(ESC, 0x40)
        out.add(ESC, 0x74, codepage.escPosTable)
        repeat(copies.coerceIn(1, MaxCopies)) { copy ->
            var align = TicketAlign.Left
            var bold = false
            var double = false
            fun setAlign(value: String) {
                if (value != align) out.add(ESC, 0x61, alignCode(value)).also { align = value }
            }
            for (line in laid) {
                when (line) {
                    is LaidText -> {
                        setAlign(line.align)
                        if (line.bold != bold) out.add(ESC, 0x45, if (line.bold) 1 else 0).also { bold = line.bold }
                        if (line.double != double) out.add(GS, 0x21, if (line.double) 0x11 else 0).also { double = line.double }
                        out.add(codepage.encode(line.text))
                        out.add(LF)
                    }
                    is LaidFeed -> repeat(line.lines) { out.add(LF) }
                    is LaidQr -> {
                        setAlign(TicketAlign.Center)
                        qr(out, line.data)
                    }
                }
            }
            // Cada copia empieza con los ajustes de fábrica.
            setAlign(TicketAlign.Left)
            if (bold) out.add(ESC, 0x45, 0)
            if (double) out.add(GS, 0x21, 0)
            // El cajón se abre una sola vez, con la primera copia.
            if (doc.openDrawer && copy == 0) out.add(ESC, 0x70, 0, 25, 250)
            if (doc.cut) out.add(GS, 0x56, 66, 0) else if (copy < copies.coerceIn(1, MaxCopies) - 1) repeat(3) { out.add(LF) }
        }
        return out.toByteArray()
    }

    // ── Ayudas ──

    private fun alignCode(align: String) = when (align) {
        TicketAlign.Center -> 1
        TicketAlign.Right -> 2
        else -> 0
    }

    // Modelo 2, módulo de 6 puntos, corrección L; los datos van en UTF-8.
    private fun qr(out: Bytes, data: String) {
        val payload = data.encodeToByteArray()
        val length = payload.size + 3
        out.add(GS, 0x28, 0x6B, 4, 0, 0x31, 0x41, 0x32, 0)
        out.add(GS, 0x28, 0x6B, 3, 0, 0x31, 0x43, 6)
        out.add(GS, 0x28, 0x6B, 3, 0, 0x31, 0x45, 0x30)
        out.add(GS, 0x28, 0x6B, length and 0xFF, length shr 8, 0x31, 0x50, 0x30)
        out.add(payload)
        out.add(GS, 0x28, 0x6B, 3, 0, 0x31, 0x51, 0x30)
        out.add(LF)
    }

    private class Bytes {
        private val list = ArrayList<Byte>()
        fun add(vararg values: Int) { values.forEach { list += it.toByte() } }
        fun add(values: ByteArray) { values.forEach { list += it } }
        fun toByteArray(): ByteArray = list.toByteArray()
    }
}
