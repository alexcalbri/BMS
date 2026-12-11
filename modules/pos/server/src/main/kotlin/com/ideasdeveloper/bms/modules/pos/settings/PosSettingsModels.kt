// Datos de los ajustes del Punto de venta: tasas de impuesto y exoneraciones, ajustes generales y estaciones de preparacion.

package com.ideasdeveloper.bms.modules.pos.settings

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

// ── Impuestos ──

/** Como esta una tasa hoy: cobrandose, apagada a mano o exonerada por fechas. */
enum class TaxStatus { Active, Off, Exempt }

/** [status] es el de hoy; [exemptUntil] es el ultimo dia de la exoneracion (encadenando las que se siguen sin hueco) cuando [status] es [TaxStatus.Exempt]. */
data class PosTaxRate(
    val id: UUID,
    val code: String,
    val name: String,
    val percent: BigDecimal,
    val active: Boolean,
    val isDefault: Boolean,
    val sortOrder: Int,
    val status: TaxStatus = if (active) TaxStatus.Active else TaxStatus.Off,
    val exemptUntil: LocalDate? = null,
)

data class TaxRateInput(val code: String, val name: String, val percent: BigDecimal, val isDefault: Boolean = false, val sortOrder: Int? = null)

data class PosTaxExemption(
    val id: UUID,
    val taxRateId: UUID,
    val startsOn: LocalDate,
    val endsOn: LocalDate,
    val label: String,
    val cancelled: Boolean,
    val createdBy: UUID?,
    val createdAt: Instant,
)

// ── Ajustes generales ──

data class PosSettings(
    val currency: String,
    val pricesIncludeTax: Boolean,
    val timeZone: String,
    val serviceChargePercent: BigDecimal,
    val serviceChargeTaxable: Boolean,
    val tipSuggestions: List<BigDecimal>,
)

// ── Estaciones ──

data class PosStation(val id: UUID, val name: String, val active: Boolean, val sortOrder: Int)
