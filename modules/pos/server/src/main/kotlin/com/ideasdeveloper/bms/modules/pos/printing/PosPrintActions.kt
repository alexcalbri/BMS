// Rutas de impresion del Punto de venta: el trabajo de prueba de cada destino (recibo o comanda) y el informe de la app sobre lo que paso con cada ticket.
// El servidor solo describe el ticket; nunca se conecta a una impresora. Ambas rutas piden `pos.view`.

package com.ideasdeveloper.bms.modules.pos.printing

import com.ideasdeveloper.bms.modules.pos.PosGuards
import com.ideasdeveloper.bms.modules.pos.api.Actor
import com.ideasdeveloper.bms.modules.pos.api.PosModule
import com.ideasdeveloper.bms.modules.pos.api.PosValidationException
import com.ideasdeveloper.bms.modules.pos.settings.PosSettingsService
import com.ideasdeveloper.bms.modules.pos.settings.PosTaxService
import com.ideasdeveloper.bms.modules.pos.settings.TaxStatus
import com.ideasdeveloper.bms.printing.TicketDocument
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.money.Money
import com.ideasdeveloper.bms.server.money.TaxMath
import com.ideasdeveloper.bms.server.money.TaxRateRef
import com.ideasdeveloper.bms.server.money.TaxableLine
import com.ideasdeveloper.bms.ui.UiPrintJob
import com.ideasdeveloper.bms.ui.UiPrintOutcomes
import com.ideasdeveloper.bms.ui.UiPrintReport
import com.ideasdeveloper.bms.ui.UiPrintResult
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Connection
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object PosPrintActions {
    const val ReportRoute = "/modules/pos/print/report"
    const val TestRoute = "/modules/pos/print/test"

    private const val MaxReportResults = 50
    private const val MaxJobIdLength = 120
    private val Outcomes = setOf(UiPrintOutcomes.Sent, UiPrintOutcomes.NoPrinter, UiPrintOutcomes.Failed, UiPrintOutcomes.Browser)
    private val ErrorCode = Regex("^[a-z][a-z0-9_]{0,31}$")
    private val Hundred = BigDecimal(100)
    private val Stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    // ── Prueba ──

    /**
     * El trabajo de prueba del destino [target]: `receipt` da un recibo de prueba con las tasas de hoy de la empresa (con la linea de impuesto exonerado si la
     * tasa por defecto esta apagada o exonerada) y `station:<id>` una comanda de prueba de esa estacion activa. No guarda nada.
     */
    fun test(tenant: Connection, actor: Actor, target: String, at: Instant = Instant.now()): UiPrintResult {
        PosGuards.require(actor, PosModule.View)
        val document = when {
            target == PosPrintTargets.Receipt -> testReceipt(tenant, at)
            else -> {
                val stationId = PosPrintTargets.stationOf(target) ?: throw PosValidationException(tr("El destino de impresion no existe."))
                val station = PosSettingsService.listStations(tenant, includeInactive = false).firstOrNull { it.id == stationId }
                    ?: throw PosValidationException(tr("El destino de impresion no existe."))
                testKitchen(tenant, station.name, at)
            }
        }
        return UiPrintResult(
            jobs = listOf(UiPrintJob("test:$target", target, document)),
            reportRoute = ReportRoute,
        )
    }

    // ── Informe ──

    /**
     * Lo que la app cuenta de cada trabajo: se valida (cantidad, largo del id, resultado conocido y codigo de error corto) y se devuelve cuantos resultados llegaron.
     * El paso de ventas guardara por ticket si salio o quedo sin imprimir; en el paso 1 solo hay pruebas y no se guarda nada (nunca texto libre).
     */
    fun report(actor: Actor, report: UiPrintReport): Int {
        PosGuards.require(actor, PosModule.View)
        if (report.results.size > MaxReportResults) throw PosValidationException(tr("El informe de impresion trae demasiados resultados."))
        report.results.forEach { outcome ->
            if (outcome.jobId.isEmpty() || outcome.jobId.length > MaxJobIdLength || outcome.outcome !in Outcomes || (outcome.errorCode != null && !ErrorCode.matches(outcome.errorCode.orEmpty()))) {
                throw PosValidationException(tr("El informe de impresion no es valido."))
            }
        }
        return report.results.size
    }

    // ── Ayudas privadas ──

    private data class Sample(val key: String, val label: String, val quantity: Int, val unitNet: BigDecimal)

    private fun testReceipt(tenant: Connection, at: Instant): TicketDocument {
        val settings = PosSettingsService.settings(tenant)
        val currency = settings.currency
        val digits = Money.scale(currency)
        val rate = PosTaxService.listRates(tenant, at).let { all -> all.firstOrNull { it.isDefault } ?: all.firstOrNull() }
        val normal = listOfNotNull(rate).map { TaxRateRef(it.code, it.name, it.percent) }
        val inForce = if (rate != null && rate.status == TaxStatus.Active) normal else emptyList()
        val exempt = normal - inForce.toSet()

        val burger = Sample("burger", tr("Hamburguesa de prueba"), 2, BigDecimal("10.00"))
        val cheese = Sample("cheese", tr("Queso extra"), 2, BigDecimal("1.00"))
        val soda = Sample("soda", tr("Refresco de prueba"), 1, BigDecimal("2.50"))
        val samples = listOf(burger, cheese, soda)
        val include = settings.pricesIncludeTax
        // Como en una venta: con precios con impuesto el precio unitario es neto + tasas vigentes; sin ellos, el neto.
        val lines = samples.map { sample ->
            val unit = if (include) withRates(sample.unitNet, inForce, digits) else sample.unitNet.setScale(digits, RoundingMode.HALF_UP)
            TaxableLine(sample.key, unit, BigDecimal(sample.quantity), rates = inForce)
        }
        val totals = TaxMath.compute(lines, include, currency)
        val byKey = totals.lines.associateBy { it.key }
        val exemptPercent = exempt.fold(BigDecimal.ZERO) { sum, it -> sum + it.percent }
        // El impuesto no cobrado se calcula por linea (neto x tasas exoneradas, redondeado) y no se suma al total.
        val exemptTax = totals.lines.fold(BigDecimal.ZERO) { sum, line -> sum + (line.net * exemptPercent).divide(Hundred, digits, RoundingMode.HALF_UP) }
        val burgerLine = byKey.getValue(burger.key)
        val items = listOf(
            ReceiptItem(burger.quantity, burger.label, burgerLine.gross, listOf(ReceiptModifier(cheese.label, byKey.getValue(cheese.key).gross))),
            ReceiptItem(soda.quantity, soda.label, byKey.getValue(soda.key).gross),
        )
        val data = ReceiptData(
            businessName = null,
            number = "R-TEST",
            issuedAt = stamp(settings.timeZone, at),
            currency = currency,
            items = items,
            subtotalNet = totals.net,
            taxes = totals.byRate.map { ReceiptTax(it.name, it.amount) },
            exemptTax = exemptTax,
            serviceCharge = null,
            serviceChargePercent = null,
            total = totals.gross,
            tips = settings.tipSuggestions.map { percent -> ReceiptTip(percent, (totals.net * percent).divide(Hundred, digits, RoundingMode.HALF_UP)) },
            title = tr("Recibo de prueba"),
        )
        return PosTickets.receipt(data)
    }

    private fun testKitchen(tenant: Connection, stationName: String, at: Instant): TicketDocument {
        val settings = PosSettingsService.settings(tenant)
        return PosTickets.kitchen(
            stationName = stationName,
            orderNumber = "C-TEST",
            issuedAt = stamp(settings.timeZone, at),
            table = "5",
            waiter = null,
            items = listOf(
                KitchenLine(2, tr("Hamburguesa de prueba"), listOf(tr("Queso extra"), tr("Sin cebolla"))),
                KitchenLine(1, tr("Refresco de prueba")),
            ),
            title = tr("Comanda de prueba"),
        )
    }

    private fun withRates(net: BigDecimal, rates: List<TaxRateRef>, digits: Int): BigDecimal {
        val percent = rates.fold(BigDecimal.ZERO) { sum, rate -> sum + rate.percent }
        return (net * (Hundred + percent)).divide(Hundred, digits, RoundingMode.HALF_UP)
    }

    private fun stamp(timeZone: String, at: Instant): String = Stamp.format(at.atZone(ZoneId.of(timeZone)))
}
