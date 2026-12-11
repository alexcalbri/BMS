// Calculadora de impuestos de ventas: funcion pura, sin base de datos. Redondeo por linea; los totales son la suma de las lineas.
// Recibe solo las tasas vigentes de cada linea (una tasa desactivada o exonerada simplemente no se pasa).

package com.ideasdeveloper.bms.server.money

import com.ideasdeveloper.bms.server.i18n.tr
import java.math.BigDecimal
import java.math.RoundingMode

/** Una tasa vigente: [percent] en porcentaje (7 = 7 %). */
data class TaxRateRef(val code: String, val name: String, val percent: BigDecimal)

/** Una linea: [unitPrice] x [quantity] menos [discount] (monto de descuento de la linea completa, no por unidad). */
data class TaxableLine(
    val key: String,
    val unitPrice: BigDecimal,
    val quantity: BigDecimal,
    val discount: BigDecimal = BigDecimal.ZERO,
    val rates: List<TaxRateRef>,
)

data class TaxAmount(val code: String, val name: String, val percent: BigDecimal, val base: BigDecimal, val amount: BigDecimal)

data class LineTax(val key: String, val net: BigDecimal, val taxes: List<TaxAmount>, val gross: BigDecimal)

data class TaxTotals(val lines: List<LineTax>, val byRate: List<TaxAmount>, val net: BigDecimal, val tax: BigDecimal, val gross: BigDecimal)

object TaxMath {
    private val Hundred = BigDecimal(100)

    // ── Calculo ──

    /**
     * Neto, impuestos y bruto de cada linea y sus totales. Con [pricesIncludeTax] el precio ya trae el impuesto: neto = bruto / (1 + suma de tasas)
     * y el ultimo impuesto de la linea absorbe el centavo de diferencia (neto + impuestos = bruto exacto). Los impuestos no son compuestos.
     * Una lista de tasas vacia es una linea sin impuesto.
     */
    fun compute(lines: List<TaxableLine>, pricesIncludeTax: Boolean, currency: String, rounding: RoundingMode = RoundingMode.HALF_UP): TaxTotals {
        val digits = Money.scale(currency)
        val results = lines.map { line -> computeLine(line, pricesIncludeTax, digits, rounding) }
        val byRate = LinkedHashMap<Pair<String, BigDecimal>, TaxAmount>()
        results.flatMap { it.taxes }.forEach { tax ->
            val id = tax.code to tax.percent.stripTrailingZeros()
            val before = byRate[id]
            byRate[id] = if (before == null) tax else before.copy(base = before.base + tax.base, amount = before.amount + tax.amount)
        }
        val zero = BigDecimal.ZERO.setScale(digits)
        val net = results.fold(zero) { sum, line -> sum + line.net }
        val gross = results.fold(zero) { sum, line -> sum + line.gross }
        return TaxTotals(results, byRate.values.toList(), net, gross - net, gross)
    }

    // ── Ayudas privadas ──

    private fun computeLine(line: TaxableLine, pricesIncludeTax: Boolean, digits: Int, rounding: RoundingMode): LineTax {
        if (line.rates.any { it.percent.signum() < 0 }) throw MoneyException(tr("La tasa de impuesto no puede ser negativa."))
        val amount = (line.unitPrice * line.quantity - line.discount).setScale(digits, rounding)
        val percentSum = line.rates.fold(BigDecimal.ZERO) { sum, rate -> sum + rate.percent }
        val net = if (pricesIncludeTax) (amount * Hundred).divide(Hundred + percentSum, digits, rounding) else amount
        val taxes = ArrayList<TaxAmount>(line.rates.size)
        var taxed = BigDecimal.ZERO.setScale(digits)
        line.rates.forEachIndexed { index, rate ->
            val tax = if (pricesIncludeTax && index == line.rates.lastIndex) amount - net - taxed else (net * rate.percent).divide(Hundred, digits, rounding)
            taxed += tax
            taxes += TaxAmount(rate.code, rate.name, rate.percent, net, tax)
        }
        return LineTax(line.key, net, taxes, net + taxed)
    }
}
