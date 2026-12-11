// Precio de un producto en un momento dado: tasas vigentes, precio unitario (neto, con impuesto, normal y de hoy) y conversion de lo tecleado a neto.
// El catalogo guarda el neto (4 decimales); aqui se calcula lo que se cobra. Las tasas vigentes son las activas sin una exoneracion que cubra la fecha local.

package com.ideasdeveloper.bms.modules.pos.catalog

import com.ideasdeveloper.bms.modules.pos.api.PosValidationException
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.money.Money
import com.ideasdeveloper.bms.server.money.TaxMath
import com.ideasdeveloper.bms.server.money.TaxRateRef
import com.ideasdeveloper.bms.server.money.TaxableLine
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Connection
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * El precio de una unidad. [net] va con 4 decimales; [gross], [normalGross] y [saleUnit] con los de la moneda.
 * [rates] son las tasas vigentes y [exemptRates] las normales del producto que hoy no se cobran (apagadas o exoneradas).
 * [gross] = neto + tasas vigentes (lo que paga el cliente, igual a lo que da TaxMath); [normalGross] = neto + todas las tasas normales (el precio de menu).
 * [saleUnit] es el precio unitario que recibe `TaxMath.compute`: [gross] cuando los precios incluyen impuesto, o el neto redondeado cuando no.
 */
data class UnitPrice(
    val net: BigDecimal,
    val gross: BigDecimal,
    val rates: List<TaxRateRef>,
    val normalGross: BigDecimal,
    val exemptRates: List<TaxRateRef>,
    val pricesIncludeTax: Boolean,
    val saleUnit: BigDecimal,
)

object PosPricing {
    const val NetScale = 4

    private val Hundred = BigDecimal(100)

    // ── Tasas vigentes ──

    /** Las tasas de [rateIds] que se cobran en el instante [at]: activas y sin exoneracion (no cancelada) que cubra su fecha local. */
    fun activeRates(tenant: Connection, rateIds: List<UUID>, at: Instant): List<TaxRateRef> =
        activeRates(tenant, rateIds, localDate(ZoneId.of(pricingSettings(tenant).timeZone), at))

    private fun activeRates(tenant: Connection, rateIds: List<UUID>, day: LocalDate): List<TaxRateRef> {
        if (rateIds.isEmpty()) return emptyList()
        return tenant.prepareStatement(
            "SELECT r.code, r.name, r.percent FROM pos_tax_rates r WHERE r.id = ANY(?) AND r.active AND NOT EXISTS " +
                "(SELECT 1 FROM pos_tax_exemptions e WHERE e.tax_rate_id = r.id AND NOT e.cancelled AND ? BETWEEN e.starts_on AND e.ends_on) " +
                "ORDER BY r.sort_order, r.code"
        ).use { query ->
            query.setArray(1, tenant.createArrayOf("uuid", rateIds.toTypedArray()))
            query.setObject(2, day)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(TaxRateRef(rows.getString(1), rows.getString(2), rows.getBigDecimal(3))) } }
        }
    }

    // ── Precio unitario ──

    /**
     * El precio de [productId] (con [variantId] si tiene variantes activas y [modifierIds] elegidos) en el instante [at].
     * La variante reemplaza al precio del producto; los modificadores suman su diferencia neta; todo usa las tasas del producto.
     */
    fun unitPrice(tenant: Connection, productId: UUID, variantId: UUID?, modifierIds: List<UUID>, at: Instant): UnitPrice {
        val settings = pricingSettings(tenant)
        val product = loadProduct(tenant, productId)
        val net = (variantPrice(tenant, productId, variantId) ?: product.priceNet) + modifiersDelta(tenant, productId, modifierIds)
        if (net.signum() < 0) throw PosValidationException(tr("El precio no puede ser negativo."))
        val normal = normalRates(tenant, productId)
        val inForce = activeRates(tenant, normal.map { it.first }, localDate(ZoneId.of(settings.timeZone), at))
        val inForceCodes = inForce.map { it.code }.toSet()
        val exempt = normal.map { it.second }.filter { it.code !in inForceCodes }
        val digits = Money.scale(settings.currency)
        val netScaled = net.setScale(NetScale, RoundingMode.HALF_UP)
        val include = settings.pricesIncludeTax
        return UnitPrice(
            net = netScaled,
            gross = grossOf(netScaled, inForce, include, settings.currency),
            rates = inForce,
            normalGross = grossOf(netScaled, normal.map { it.second }, include, settings.currency),
            exemptRates = exempt,
            pricesIncludeTax = include,
            saleUnit = if (include) withRates(netScaled, inForce, digits) else netScaled.setScale(digits, RoundingMode.HALF_UP),
        )
    }

    // ── Lo tecleado ──

    /**
     * El neto (4 decimales) de lo que alguien tecleo. Con precios con impuesto, [entered] es el precio final y se divide por 1 + suma de las tasas
     * NORMALES del producto ([normalRates], esten vigentes o no); asi, con el neto a 4 decimales, el precio con impuesto vuelve a dar lo tecleado.
     */
    fun netFromEntered(entered: BigDecimal, normalRates: List<TaxRateRef>, pricesIncludeTax: Boolean): BigDecimal {
        if (entered.signum() < 0) throw PosValidationException(tr("El precio no puede ser negativo."))
        if (!pricesIncludeTax) return entered.setScale(NetScale, RoundingMode.HALF_UP)
        val percent = normalRates.fold(BigDecimal.ZERO) { sum, rate -> sum + rate.percent }
        return (entered * Hundred).divide(Hundred + percent, NetScale, RoundingMode.HALF_UP)
    }

    /** El precio de menu que se muestra de un neto: con impuesto (tasas normales) o el neto, segun el ajuste. */
    fun shownPrice(net: BigDecimal, normalRates: List<TaxRateRef>, pricesIncludeTax: Boolean, currency: String): BigDecimal {
        val digits = Money.scale(currency)
        return if (pricesIncludeTax) withRates(net, normalRates, digits) else net.setScale(digits, RoundingMode.HALF_UP)
    }

    /** El dia local de [at] en la zona [zone]. */
    fun localDate(zone: ZoneId, at: Instant): LocalDate = at.atZone(zone).toLocalDate()

    // ── Ayudas privadas ──

    internal class PricingSettings(val currency: String, val pricesIncludeTax: Boolean, val timeZone: String)

    private class ProductRow(val priceNet: BigDecimal)

    // Lo que paga el cliente por [net] con [rates]: con precios con impuesto, neto x (1 + tasas); sin ellos, lo que da TaxMath sobre el neto de la moneda.
    private fun grossOf(net: BigDecimal, rates: List<TaxRateRef>, pricesIncludeTax: Boolean, currency: String): BigDecimal {
        val digits = Money.scale(currency)
        if (pricesIncludeTax) return withRates(net, rates, digits)
        return TaxMath.compute(listOf(TaxableLine("unit", net.setScale(digits, RoundingMode.HALF_UP), BigDecimal.ONE, rates = rates)), false, currency).gross
    }

    private fun withRates(net: BigDecimal, rates: List<TaxRateRef>, digits: Int): BigDecimal {
        val percent = rates.fold(BigDecimal.ZERO) { sum, rate -> sum + rate.percent }
        return (net * (Hundred + percent)).divide(Hundred, digits, RoundingMode.HALF_UP)
    }

    internal fun pricingSettings(tenant: Connection): PricingSettings =
        tenant.prepareStatement("SELECT currency, prices_include_tax, time_zone FROM pos_settings WHERE id = 1").use { query ->
            query.executeQuery().use { rows ->
                if (!rows.next()) throw PosValidationException(tr("El punto de venta no esta configurado."))
                PricingSettings(rows.getString(1).trim(), rows.getBoolean(2), rows.getString(3))
            }
        }

    private fun loadProduct(tenant: Connection, productId: UUID): ProductRow =
        tenant.prepareStatement("SELECT price_net FROM pos_products WHERE id = ?").use { query ->
            query.setObject(1, productId)
            query.executeQuery().use { rows ->
                if (!rows.next()) throw PosValidationException(tr("El producto no existe."))
                ProductRow(rows.getBigDecimal(1))
            }
        }

    // La variante pedida (debe ser del producto y estar activa); sin variante pedida, un producto con variantes activas la exige.
    private fun variantPrice(tenant: Connection, productId: UUID, variantId: UUID?): BigDecimal? {
        if (variantId == null) {
            val required = tenant.prepareStatement("SELECT EXISTS (SELECT 1 FROM pos_product_variants WHERE product_id = ? AND active)").use { query ->
                query.setObject(1, productId)
                query.executeQuery().use { it.next(); it.getBoolean(1) }
            }
            if (required) throw PosValidationException(tr("Elige una variante del producto."))
            return null
        }
        return tenant.prepareStatement("SELECT price_net FROM pos_product_variants WHERE id = ? AND product_id = ? AND active").use { query ->
            query.setObject(1, variantId)
            query.setObject(2, productId)
            query.executeQuery().use { rows ->
                if (!rows.next()) throw PosValidationException(tr("La variante no es de este producto."))
                rows.getBigDecimal(1)
            }
        }
    }

    // La suma de las diferencias netas (un modificador repetido suma cada vez); cada uno debe ser de un grupo del producto.
    private fun modifiersDelta(tenant: Connection, productId: UUID, modifierIds: List<UUID>): BigDecimal {
        if (modifierIds.isEmpty()) return BigDecimal.ZERO
        val deltas = tenant.prepareStatement(
            "SELECT m.id, m.price_delta_net FROM pos_modifiers m JOIN pos_product_modifier_groups pg ON pg.group_id = m.group_id AND pg.product_id = ? WHERE m.id = ANY(?)"
        ).use { query ->
            query.setObject(1, productId)
            query.setArray(2, tenant.createArrayOf("uuid", modifierIds.distinct().toTypedArray()))
            query.executeQuery().use { rows -> buildMap { while (rows.next()) put(rows.getObject(1, UUID::class.java), rows.getBigDecimal(2)) } }
        }
        return modifierIds.fold(BigDecimal.ZERO) { sum, id -> sum + (deltas[id] ?: throw PosValidationException(tr("Un modificador no es de este producto."))) }
    }

    // Las tasas NORMALES del producto (activas o no), en orden estable: id y referencia.
    private fun normalRates(tenant: Connection, productId: UUID): List<Pair<UUID, TaxRateRef>> =
        tenant.prepareStatement(
            "SELECT r.id, r.code, r.name, r.percent FROM pos_product_taxes pt JOIN pos_tax_rates r ON r.id = pt.tax_rate_id WHERE pt.product_id = ? ORDER BY r.sort_order, r.code"
        ).use { query ->
            query.setObject(1, productId)
            query.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.getObject(1, UUID::class.java) to TaxRateRef(rows.getString(2), rows.getString(3), rows.getBigDecimal(4))) }
            }
        }
}
