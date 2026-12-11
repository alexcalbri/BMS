// Tickets del Punto de venta como documentos neutros del Core (TicketDocument): el recibo y la comanda de cocina o barra.
// Reciben datos ya calculados (el paso de ventas los reutiliza): aqui solo se decide como se dibujan, no cuanto se cobra.

package com.ideasdeveloper.bms.modules.pos.printing

import com.ideasdeveloper.bms.printing.TicketAlign
import com.ideasdeveloper.bms.printing.TicketColumns
import com.ideasdeveloper.bms.printing.TicketDocument
import com.ideasdeveloper.bms.printing.TicketFeed
import com.ideasdeveloper.bms.printing.TicketLine
import com.ideasdeveloper.bms.printing.TicketSeparator
import com.ideasdeveloper.bms.printing.TicketSize
import com.ideasdeveloper.bms.printing.TicketText
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.money.Money
import java.math.BigDecimal
import java.math.RoundingMode

// ── Datos del recibo ──

/** Un modificador de una linea con su precio con impuesto. */
data class ReceiptModifier(val name: String, val gross: BigDecimal)

/** Una linea del recibo: [gross] es el total de la linea CON impuesto (LineTax.gross). */
data class ReceiptItem(val quantity: Int, val name: String, val gross: BigDecimal, val modifiers: List<ReceiptModifier> = emptyList())

/** Lo cobrado por una tasa vigente. [name] ya trae el porcentaje cuando la persona lo escribio asi ("ITBMS 7 %"). */
data class ReceiptTax(val name: String, val amount: BigDecimal)

/** Una propina sugerida: el porcentaje y lo que seria en dinero. */
data class ReceiptTip(val percent: BigDecimal, val amount: BigDecimal)

/**
 * Todo lo que el recibo muestra, ya calculado. [subtotalNet] es la suma de los netos; [exemptTax] es el impuesto que NO se cobro por una tasa apagada o exonerada
 * (informativo: no entra en [total]; cero = no se imprime); [serviceCharge] es nulo cuando no hay cargo por servicio.
 */
data class ReceiptData(
    val businessName: String?,
    val number: String,
    val issuedAt: String,
    val currency: String,
    val items: List<ReceiptItem>,
    val subtotalNet: BigDecimal,
    val taxes: List<ReceiptTax>,
    val exemptTax: BigDecimal,
    val serviceCharge: BigDecimal?,
    val serviceChargePercent: BigDecimal?,
    val total: BigDecimal,
    val tips: List<ReceiptTip> = emptyList(),
    val table: String? = null,
    val server: String? = null,
    val title: String? = null,
)

// ── Datos de la comanda ──

/** Una linea de la comanda: sin precios. [note] es la nota libre del pedido. */
data class KitchenLine(val quantity: Int, val name: String, val modifiers: List<String> = emptyList(), val note: String? = null)

object PosTickets {
    // ── Recibo ──

    /**
     * El recibo: cada linea con su precio con impuesto y, al final, Subtotal (sin impuestos), un renglon por tasa, el impuesto exonerado
     * (solo informativo), el cargo por servicio si hay, el Total, las propinas sugeridas y la leyenda de documento no fiscal.
     */
    fun receipt(data: ReceiptData): TicketDocument {
        val lines = mutableListOf<TicketLine>()
        data.businessName?.takeIf { it.isNotBlank() }?.let { lines += TicketText(it.trim(), TicketAlign.Center, bold = true, size = TicketSize.Double) }
        lines += TicketText(data.title ?: tr("Recibo {0}", data.number), TicketAlign.Center, bold = true)
        lines += TicketText(data.issuedAt, TicketAlign.Center)
        data.table?.takeIf { it.isNotBlank() }?.let { lines += TicketText(tr("Mesa: {0}", it.trim())) }
        data.server?.takeIf { it.isNotBlank() }?.let { lines += TicketText(tr("Atendio: {0}", it.trim())) }
        lines += TicketText(tr("Moneda: {0}", data.currency))
        lines += TicketSeparator("-")
        data.items.forEach { item ->
            lines += TicketColumns("${item.quantity} x ${item.name}", plain(item.gross, data.currency))
            item.modifiers.forEach { modifier -> lines += TicketColumns("+ ${modifier.name}", plain(modifier.gross, data.currency)) }
        }
        lines += TicketSeparator("-")
        lines += TicketColumns(tr("Subtotal (sin impuestos)"), plain(data.subtotalNet, data.currency))
        data.taxes.forEach { tax -> lines += TicketColumns(tax.name, plain(tax.amount, data.currency)) }
        // Informativo: lo que el cliente se ahorro por una tasa apagada o exonerada. No se suma al total.
        if (data.exemptTax.signum() > 0) lines += TicketColumns(tr("Impuesto exonerado"), plain(data.exemptTax, data.currency))
        data.serviceCharge?.takeIf { it.signum() > 0 }?.let { charge ->
            val label = data.serviceChargePercent?.let { tr("Cargo por servicio ({0} %)", percent(it)) } ?: tr("Cargo por servicio")
            lines += TicketColumns(label, plain(charge, data.currency))
        }
        lines += TicketSeparator("=")
        lines += TicketColumns(tr("Total"), plain(data.total, data.currency), bold = true)
        if (data.tips.isNotEmpty()) {
            lines += TicketSeparator("-")
            lines += TicketText(tr("Propinas sugeridas"))
            data.tips.forEach { tip -> lines += TicketColumns("${percent(tip.percent)} %", plain(tip.amount, data.currency)) }
        }
        lines += TicketSeparator("-")
        lines += TicketText(tr("Documento no fiscal"), TicketAlign.Center)
        lines += TicketFeed(2)
        return TicketDocument(lines)
    }

    // ── Comanda ──

    /** La comanda de una estacion: letra grande, cantidades y modificadores, sin precios. */
    fun kitchen(stationName: String, orderNumber: String, issuedAt: String, table: String?, waiter: String?, items: List<KitchenLine>, title: String? = null): TicketDocument {
        val lines = mutableListOf<TicketLine>()
        lines += TicketText(stationName.trim(), TicketAlign.Center, bold = true, size = TicketSize.Double)
        lines += TicketText(title ?: tr("Comanda {0}", orderNumber), TicketAlign.Center, bold = true)
        lines += TicketText(issuedAt, TicketAlign.Center)
        table?.takeIf { it.isNotBlank() }?.let { lines += TicketText(tr("Mesa: {0}", it.trim()), bold = true) }
        waiter?.takeIf { it.isNotBlank() }?.let { lines += TicketText(tr("Atendio: {0}", it.trim())) }
        lines += TicketSeparator("=")
        items.forEach { item ->
            lines += TicketText("${item.quantity} x ${item.name}", bold = true, size = TicketSize.Double)
            item.modifiers.forEach { modifier -> lines += TicketText("+ $modifier", bold = true) }
            item.note?.takeIf { it.isNotBlank() }?.let { lines += TicketText("* ${it.trim()}") }
            lines += TicketSeparator("-")
        }
        lines += TicketFeed(2)
        return TicketDocument(lines)
    }

    // ── Formato ──

    /** El monto con los decimales de la moneda y sin simbolo (la moneda sale una vez en el encabezado). */
    fun plain(amount: BigDecimal, currency: String): String = amount.setScale(Money.scale(currency), RoundingMode.HALF_UP).toPlainString()

    /** El porcentaje sin ceros de sobra: 7 -> "7", 7.50 -> "7.5". */
    fun percent(value: BigDecimal): String = value.stripTrailingZeros().toPlainString()
}
