package com.ideasdeveloper.bms.printing

/*
 * Páginas de códigos de las impresoras de tickets para el español, con tabla propia (sin depender de la JVM, para que sirva igual en
 * todas las plataformas). Un carácter que la página no tiene sale como «?»; en ascii se quitan los acentos.
 */
enum class TicketCodepage(val key: String, val escPosTable: Int) {
    // ESC t 19.
    Cp858("cp858", 19),

    // ESC t 2: igual que la 858 pero sin el euro, que sale como «EUR».
    Cp850("cp850", 2),

    // ESC t 0 (PC437): solo los 128 caracteres ascii.
    Ascii("ascii", 0);

    /** Los bytes de [text] en esta página. Los saltos de línea se respetan; cualquier otro control sale como «?». */
    fun encode(text: String): ByteArray {
        val out = ArrayList<Byte>(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            // Un carácter fuera del plano básico (emoji) ocupa dos unidades y es un solo «?».
            val pair = c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()
            i += if (pair) 2 else 1
            when {
                pair -> out += QUESTION
                c == '\n' -> out += 0x0A
                c in ' '..'~' -> out += c.code.toByte()
                else -> appendOther(out, c)
            }
        }
        return out.toByteArray()
    }

    private fun appendOther(out: MutableList<Byte>, c: Char) {
        if (this == Ascii) {
            val plain = Plain[c]
            if (plain != null) plain.forEach { out += it.code.toByte() } else out += QUESTION
            return
        }
        if (c == '€') {
            if (this == Cp858) out += 0xD5.toByte() else "EUR".forEach { out += it.code.toByte() }
            return
        }
        out += Upper[c]?.toByte() ?: QUESTION
    }

    companion object {
        private const val QUESTION: Byte = 0x3F

        /** La página con esa clave (cp858, cp850, ascii); otra clave da cp858. */
        fun fromKey(key: String?): TicketCodepage = entries.firstOrNull { it.key == key } ?: Cp858

        // Parte alta común a CP858 y CP850.
        private val Upper: Map<Char, Int> = mapOf(
            'á' to 0xA0, 'é' to 0x82, 'í' to 0xA1, 'ó' to 0xA2, 'ú' to 0xA3,
            'Á' to 0xB5, 'É' to 0x90, 'Í' to 0xD6, 'Ó' to 0xE0, 'Ú' to 0xE9,
            'ñ' to 0xA4, 'Ñ' to 0xA5, 'ü' to 0x81, 'Ü' to 0x9A,
            '¿' to 0xA8, '¡' to 0xAD, 'º' to 0xA7, 'ª' to 0xA6, '°' to 0xF8,
            'ç' to 0x87, 'Ç' to 0x80,
        )

        // Equivalentes en ascii.
        private val Plain: Map<Char, String> = mapOf(
            'á' to "a", 'é' to "e", 'í' to "i", 'ó' to "o", 'ú' to "u", 'ü' to "u",
            'Á' to "A", 'É' to "E", 'Í' to "I", 'Ó' to "O", 'Ú' to "U", 'Ü' to "U",
            'ñ' to "n", 'Ñ' to "N", 'ç' to "c", 'Ç' to "C",
            '¿' to "?", '¡' to "!", 'º' to "o", 'ª' to "a", '°' to "o", '€' to "EUR",
        )
    }
}
