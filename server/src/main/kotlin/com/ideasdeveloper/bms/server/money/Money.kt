// Dinero: lectura, validacion y formato de montos por moneda (version generica del manejo de dinero de los modulos).
// Siempre BigDecimal con la escala de la moneda (USD 2, JPY 0); nunca Double.

package com.ideasdeveloper.bms.server.money

import com.ideasdeveloper.bms.server.i18n.tr
import java.math.BigDecimal
import java.math.RoundingMode

/** Un monto o una moneda que no son validos; el mensaje se puede mostrar a la persona. */
class MoneyException(message: String) : RuntimeException(message)

object Money {
    /** Tope por defecto de un monto (numeric(14,2)). */
    val Max: BigDecimal = BigDecimal("999999999999.99")

    private val CurrencyPattern = Regex("^[A-Z]{3}$")

    // ── Moneda ──

    /** Moneda de 3 letras en mayusculas ("usd" -> "USD") o [MoneyException]. */
    fun currency(text: String?): String {
        val code = text?.trim()?.uppercase().orEmpty()
        if (!CurrencyPattern.matches(code)) throw MoneyException(tr("La moneda debe ser un código de 3 letras, por ejemplo USD."))
        return code
    }

    /** Decimales de la moneda ("USD" 2, "JPY" 0); 2 si no se conoce. */
    fun scale(currency: String): Int {
        val digits = try {
            java.util.Currency.getInstance(currency.trim().uppercase()).defaultFractionDigits
        } catch (_: IllegalArgumentException) {
            -1
        }
        return if (digits < 0) 2 else digits
    }

    // ── Lectura y validacion ──

    /**
     * Lee un monto escrito por una persona: acepta punto o coma decimal y separadores de miles ("1,234.50", "1.234,50", "12,5").
     * Un solo punto es decimal; varios puntos son miles; una sola coma seguida de 3 digitos es miles ("1,234" = 1234), con 1 o 2 es decimal.
     * Devuelve null si [text] esta en blanco; si no, el monto ya validado por [check] y con la escala de la moneda.
     */
    fun parse(text: String?, currency: String, allowNegative: Boolean = false, max: BigDecimal = Max): BigDecimal? {
        val raw = text?.trim().orEmpty().replace(" ", "")
        if (raw.isEmpty()) return null
        val negative = raw.startsWith("-")
        val unsigned = raw.removePrefix("-")
        val normalized = normalize(unsigned)
        if (!Regex("^\\d+(\\.\\d+)?$").matches(normalized)) throw MoneyException(tr("El monto '{0}' no es válido.", text?.trim()))
        val value = BigDecimal(normalized)
        return check(if (negative) value.negate() else value, currency, allowNegative, max)
    }

    /** Verifica el rango y los decimales de la moneda y devuelve el monto con su escala. */
    fun check(amount: BigDecimal, currency: String, allowNegative: Boolean = false, max: BigDecimal = Max): BigDecimal {
        val digits = scale(currency)
        if (amount.signum() < 0 && !allowNegative) throw MoneyException(tr("El monto no puede ser negativo."))
        if (amount.signum() != 0 && amount.stripTrailingZeros().scale() > digits) {
            throw MoneyException(if (digits == 0) tr("El monto no admite decimales.") else tr("El monto admite hasta {0} decimales.", digits))
        }
        val scaled = amount.setScale(digits, RoundingMode.HALF_UP)
        if (scaled.abs() > max) throw MoneyException(tr("El monto supera el máximo de {0}.", grouped(max.setScale(digits, RoundingMode.DOWN), digits)))
        return scaled
    }

    // ── Formato ──

    /** "USD 1,234.50" (con la escala de la moneda; "JPY 1,235" sin decimales). */
    fun format(amount: BigDecimal, currency: String): String {
        val digits = scale(currency)
        val rounded = amount.setScale(digits, RoundingMode.HALF_UP)
        return "$currency ${if (rounded.signum() < 0) "-" else ""}${grouped(rounded.abs(), digits)}"
    }

    // ── Ayudas privadas ──

    private fun grouped(amount: BigDecimal, digits: Int): String {
        val plain = amount.setScale(digits, RoundingMode.HALF_UP).toPlainString()
        val whole = plain.substringBefore('.').reversed().chunked(3).joinToString(",").reversed()
        return if (digits == 0) whole else "$whole.${plain.substringAfter('.')}"
    }

    private fun normalize(raw: String): String {
        val lastDot = raw.lastIndexOf('.')
        val lastComma = raw.lastIndexOf(',')
        return when {
            lastDot >= 0 && lastComma >= 0 -> {
                val decimal = if (lastDot > lastComma) '.' else ','
                val thousands = if (decimal == '.') ',' else '.'
                raw.replace(thousands.toString(), "").replace(decimal, '.')
            }
            lastComma >= 0 -> {
                val single = raw.indexOf(',') == lastComma
                val after = raw.length - lastComma - 1
                if (single && after != 3) raw.replace(',', '.') else raw.replace(",", "")
            }
            raw.indexOf('.') != lastDot -> raw.replace(".", "")
            else -> raw
        }
    }
}
