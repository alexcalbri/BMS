// Tasas de impuesto del Punto de venta: alta y edicion, interruptor activa/apagada y exoneraciones por fechas (dia local segun la zona horaria de la empresa).
// Una tasa se cobra si esta activa y ninguna exoneracion no cancelada cubre el dia local de la venta. Los cambios no afectan ventas ya hechas.

package com.ideasdeveloper.bms.modules.pos.settings

import com.ideasdeveloper.bms.modules.pos.PosActivity
import com.ideasdeveloper.bms.modules.pos.PosGuards
import com.ideasdeveloper.bms.modules.pos.PosSql
import com.ideasdeveloper.bms.modules.pos.api.Actor
import com.ideasdeveloper.bms.modules.pos.api.PosModule
import com.ideasdeveloper.bms.modules.pos.api.PosValidationException
import com.ideasdeveloper.bms.modules.pos.catalog.PosLimits
import com.ideasdeveloper.bms.modules.pos.catalog.PosPricing
import com.ideasdeveloper.bms.modules.pos.catalog.PosText
import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.i18n.tr
import java.math.BigDecimal
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID

object PosTaxService {
    private const val MaxExemptionDays = 3660L
    private val CodePattern = Regex("^[A-Z0-9_]{1,16}$")
    private val MaxPercent = BigDecimal(100)

    // ── Lectura ──

    /** Las tasas con su estado de hoy (el dia local de [at]): activa, apagada o exonerada hasta una fecha. */
    fun listRates(tenant: Connection, at: Instant = Instant.now()): List<PosTaxRate> {
        val day = PosPricing.localDate(zoneOf(tenant), at)
        // Solo las vigentes o futuras: las que ya terminaron no cambian el estado de hoy (el historial completo es de listExemptions).
        val exemptions = loadExemptions(tenant, rateId = null, includeCancelled = false, endsFrom = day)
        return loadRates(tenant).map { rate ->
            val own = exemptions.filter { it.taxRateId == rate.id }
            when {
                !rate.active -> rate.copy(status = TaxStatus.Off)
                isInForce(rate, own, day) -> rate.copy(status = TaxStatus.Active)
                else -> rate.copy(status = TaxStatus.Exempt, exemptUntil = exemptUntil(own, day))
            }
        }
    }

    /** Las exoneraciones de una tasa (o de todas con [rateId] nulo), de la mas reciente a la mas antigua. */
    fun listExemptions(tenant: Connection, rateId: UUID? = null, includeCancelled: Boolean = false): List<PosTaxExemption> =
        loadExemptions(tenant, rateId, includeCancelled)

    /** La regla de la tasa vigente: activa y ninguna exoneracion no cancelada de [exemptions] cubre [day]. */
    fun isInForce(rate: PosTaxRate, exemptions: List<PosTaxExemption>, day: LocalDate): Boolean =
        rate.active && exemptions.none { it.taxRateId == rate.id && !it.cancelled && !day.isBefore(it.startsOn) && !day.isAfter(it.endsOn) }

    // ── Tasas ──

    /** Crea ([id] nulo) o edita una tasa. El codigo no cambia despues de creada. Solo una tasa es la de por defecto. */
    fun saveRate(tenant: Connection, actor: Actor, input: TaxRateInput, id: UUID? = null): PosTaxRate {
        PosGuards.write(actor, "guardar una tasa de impuesto", PosModule.SettingsManage)
        return PosSql.transaction(tenant) {
            PosSql.lockCompany(tenant)
            val name = input.name.trim()
            if (name.isEmpty() || name.length > 60) throw PosValidationException(tr("El nombre debe tener entre 1 y {0} caracteres.", 60))
            PosText.singleLine(name)
            val percent = percent(input.percent)
            val before = id?.let { loadRates(tenant).firstOrNull { rate -> rate.id == it } ?: throw PosValidationException(tr("La tasa no existe.")) }
            if (before != null && before.code != input.code.trim()) throw PosValidationException(tr("El codigo de la tasa no se puede cambiar."))
            val all = loadRates(tenant)
            val savedId = if (before == null) {
                val code = input.code.trim()
                if (!CodePattern.matches(code)) throw PosValidationException(tr("El codigo admite de 1 a 16 letras mayusculas, numeros o guion bajo."))
                if (all.any { it.code == code }) throw PosValidationException(tr("Ya hay una tasa con ese codigo."))
                PosLimits.taxRateRoom(all.size)
                // The first rate of a company is its default.
                val asDefault = input.isDefault || all.none { it.isDefault }
                if (asDefault) clearDefault(tenant, null)
                uniqueAsValidation { insertRate(tenant, code, name, percent, asDefault, input.sortOrder ?: ((all.maxOfOrNull { it.sortOrder } ?: -1) + 1)) }
            } else {
                if (before.isDefault && !input.isDefault) throw PosValidationException(tr("Debe haber una tasa por defecto: marca otra como predeterminada."))
                if (input.isDefault && !before.isDefault) clearDefault(tenant, before.id)
                uniqueAsValidation { updateRate(tenant, before.id, name, percent, input.isDefault, input.sortOrder ?: before.sortOrder) }
                before.id
            }
            val after = loadRates(tenant).first { it.id == savedId }
            if (before == null) {
                PosActivity.created(tenant, actor, PosActivity.TaxRate, savedId.toString(), after.code, "Creo la tasa ${after.name} (${after.code}).", rateValues(after), PosActivity.TaxRateLabels)
            } else {
                PosActivity.updated(
                    tenant, actor, PosActivity.TaxRate, savedId.toString(), after.code, "Edito la tasa ${after.name} (${after.code}).",
                    rateValues(before), rateValues(after), PosActivity.TaxRateLabels,
                )
            }
            after
        }
    }

    /** Enciende o apaga una tasa: las ventas nuevas dejan de cobrarla; los productos y las ventas pasadas no cambian. */
    fun setRateActive(tenant: Connection, actor: Actor, id: UUID, active: Boolean) {
        PosGuards.write(actor, "activar o desactivar una tasa de impuesto", PosModule.SettingsManage)
        PosSql.transaction(tenant) {
            val rate = loadRates(tenant).firstOrNull { it.id == id } ?: throw PosValidationException(tr("La tasa no existe."))
            if (rate.active == active) return@transaction
            tenant.prepareStatement("UPDATE pos_tax_rates SET active = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?").use { update ->
                update.setBoolean(1, active)
                update.setObject(2, id)
                update.executeUpdate()
            }
            PosActivity.write(
                tenant, actor, PosActivity.TaxRate, id.toString(), rate.code, if (active) ActivityActions.Enabled else ActivityActions.Disabled,
                "${if (active) "Activo" else "Desactivo"} la tasa ${rate.name} (${rate.code}).",
                listOf(ActivityChange.of("active", "Activa", !active, active)),
            )
        }
    }

    // ── Exoneraciones ──

    /** Exonera la tasa [rateId] del dia [startsOn] al [endsOn] (ambos incluidos, dia local). No puede solaparse con otra exoneracion vigente de la misma tasa. */
    fun addExemption(tenant: Connection, actor: Actor, rateId: UUID, startsOn: LocalDate, endsOn: LocalDate, label: String): PosTaxExemption {
        PosGuards.write(actor, "crear una exoneracion", PosModule.SettingsManage)
        return PosSql.transaction(tenant) {
            PosSql.lockCompany(tenant)
            val rate = loadRates(tenant).firstOrNull { it.id == rateId } ?: throw PosValidationException(tr("La tasa no existe."))
            val text = label.trim()
            if (text.isEmpty() || text.length > 80) throw PosValidationException(tr("La descripcion debe tener entre 1 y {0} caracteres.", 80))
            if (endsOn.isBefore(startsOn)) throw PosValidationException(tr("La fecha final no puede ser anterior a la inicial."))
            if (ChronoUnit.DAYS.between(startsOn, endsOn) >= MaxExemptionDays) throw PosValidationException(tr("Una exoneracion no puede durar mas de {0} dias.", MaxExemptionDays))
            if (loadExemptions(tenant, rateId, includeCancelled = false, endsFrom = startsOn).any { !startsOn.isAfter(it.endsOn) && !endsOn.isBefore(it.startsOn) }) {
                throw PosValidationException(tr("Ya hay una exoneracion de esta tasa que cubre esas fechas."))
            }
            val today = PosPricing.localDate(zoneOf(tenant), Instant.now())
            PosLimits.exemptionRoom(loadExemptions(tenant, null, includeCancelled = false, endsFrom = today).size)
            val newId = tenant.prepareStatement("INSERT INTO pos_tax_exemptions (tax_rate_id, starts_on, ends_on, label, created_by) VALUES (?, ?, ?, ?, ?) RETURNING id").use { insert ->
                insert.setObject(1, rateId)
                insert.setObject(2, startsOn)
                insert.setObject(3, endsOn)
                insert.setString(4, text)
                insert.setObject(5, actor.userId)
                insert.executeQuery().use { it.next(); it.getObject(1, UUID::class.java) }
            }
            PosActivity.write(
                tenant, actor, PosActivity.Exemption, newId.toString(), rate.code, ActivityActions.Created, "Creo una exoneracion de la tasa ${rate.code} del $startsOn al $endsOn.",
                listOf(ActivityChange.of("startsOn", "Desde", null, startsOn), ActivityChange.of("endsOn", "Hasta", null, endsOn)),
            )
            loadExemptions(tenant, rateId, includeCancelled = false).first { it.id == newId }
        }
    }

    /** Cancela una exoneracion: la tasa vuelve a cobrarse ese periodo (la fila queda como constancia). */
    fun cancelExemption(tenant: Connection, actor: Actor, id: UUID) {
        PosGuards.write(actor, "cancelar una exoneracion", PosModule.SettingsManage)
        PosSql.transaction(tenant) {
            val exemption = loadExemptions(tenant, null, includeCancelled = true).firstOrNull { it.id == id } ?: throw PosValidationException(tr("La exoneracion no existe."))
            if (exemption.cancelled) return@transaction
            tenant.prepareStatement("UPDATE pos_tax_exemptions SET cancelled = TRUE WHERE id = ?").use { update -> update.setObject(1, id); update.executeUpdate() }
            val code = loadRates(tenant).firstOrNull { it.id == exemption.taxRateId }?.code.orEmpty()
            PosActivity.write(
                tenant, actor, PosActivity.Exemption, id.toString(), code, "cancelled", "Cancelo la exoneracion de la tasa $code del ${exemption.startsOn} al ${exemption.endsOn}.",
                listOf(ActivityChange.of("startsOn", "Desde", exemption.startsOn, null), ActivityChange.of("endsOn", "Hasta", exemption.endsOn, null)),
            )
        }
    }

    // ── Ayudas privadas ──

    // Un choque de unicidad (la tasa por defecto o el codigo, por una escritura simultanea) sale como aviso de validacion, no como error interno.
    private fun <T> uniqueAsValidation(block: () -> T): T = try {
        block()
    } catch (failure: SQLException) {
        if (failure.sqlState != "23505") throw failure
        throw PosValidationException(
            if (failure.message.orEmpty().contains("pos_tax_rates_default_idx")) tr("La tasa por defecto cambio al mismo tiempo: intenta de nuevo.") else tr("Ya hay una tasa con ese codigo."),
        )
    }

    private fun percent(value: BigDecimal): BigDecimal {
        if (value.signum() < 0 || value > MaxPercent || (value.signum() != 0 && value.stripTrailingZeros().scale() > 4)) {
            throw PosValidationException(tr("El porcentaje debe estar entre 0 y 100, con hasta 4 decimales."))
        }
        return value.setScale(4, java.math.RoundingMode.HALF_UP)
    }

    private fun zoneOf(tenant: Connection): ZoneId = ZoneId.of(PosPricing.pricingSettings(tenant).timeZone)

    // El ultimo dia que la tasa sigue exonerada desde [day], encadenando exoneraciones que se siguen sin hueco.
    private fun exemptUntil(exemptions: List<PosTaxExemption>, day: LocalDate): LocalDate? {
        var until = exemptions.filter { !day.isBefore(it.startsOn) && !day.isAfter(it.endsOn) }.maxOfOrNull { it.endsOn } ?: return null
        while (true) {
            val next = exemptions.filter { !it.startsOn.isAfter(until.plusDays(1)) && it.endsOn.isAfter(until) }.maxOfOrNull { it.endsOn } ?: return until
            until = next
        }
    }

    private fun rateValues(rate: PosTaxRate): Map<String, Any?> =
        mapOf("name" to rate.name, "percent" to rate.percent.stripTrailingZeros().toPlainString(), "isDefault" to rate.isDefault, "sortOrder" to rate.sortOrder)

    private fun loadRates(tenant: Connection): List<PosTaxRate> =
        tenant.prepareStatement("SELECT id, code, name, percent, active, is_default, sort_order FROM pos_tax_rates ORDER BY sort_order, code").use { query ->
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(PosTaxRate(rows.getObject(1, UUID::class.java), rows.getString(2), rows.getString(3), rows.getBigDecimal(4), rows.getBoolean(5), rows.getBoolean(6), rows.getInt(7)))
                }
            }
        }

    // [endsFrom]: solo las que terminan ese dia local o despues.
    private fun loadExemptions(tenant: Connection, rateId: UUID?, includeCancelled: Boolean, endsFrom: LocalDate? = null): List<PosTaxExemption> =
        tenant.prepareStatement(
            "SELECT id, tax_rate_id, starts_on, ends_on, label, cancelled, created_by, created_at FROM pos_tax_exemptions " +
                "WHERE (?::uuid IS NULL OR tax_rate_id = ?::uuid) AND (? OR NOT cancelled) AND (?::date IS NULL OR ends_on >= ?::date) ORDER BY starts_on DESC, id"
        ).use { query ->
            query.setObject(1, rateId)
            query.setObject(2, rateId)
            query.setBoolean(3, includeCancelled)
            query.setObject(4, endsFrom)
            query.setObject(5, endsFrom)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(exemption(rows)) } }
        }

    private fun exemption(rows: ResultSet) = PosTaxExemption(
        rows.getObject(1, UUID::class.java), rows.getObject(2, UUID::class.java), rows.getObject(3, LocalDate::class.java), rows.getObject(4, LocalDate::class.java),
        rows.getString(5), rows.getBoolean(6), rows.getObject(7, UUID::class.java), rows.getTimestamp(8).toInstant(),
    )

    private fun clearDefault(tenant: Connection, except: UUID?) {
        tenant.prepareStatement("UPDATE pos_tax_rates SET is_default = FALSE WHERE is_default AND (?::uuid IS NULL OR id <> ?::uuid)").use { update ->
            update.setObject(1, except)
            update.setObject(2, except)
            update.executeUpdate()
        }
    }

    private fun insertRate(tenant: Connection, code: String, name: String, percent: BigDecimal, isDefault: Boolean, sortOrder: Int): UUID =
        tenant.prepareStatement("INSERT INTO pos_tax_rates (code, name, percent, is_default, sort_order) VALUES (?, ?, ?, ?, ?) RETURNING id").use { insert ->
            insert.setString(1, code)
            insert.setString(2, name)
            insert.setBigDecimal(3, percent)
            insert.setBoolean(4, isDefault)
            insert.setInt(5, sortOrder)
            insert.executeQuery().use { it.next(); it.getObject(1, UUID::class.java) }
        }

    private fun updateRate(tenant: Connection, id: UUID, name: String, percent: BigDecimal, isDefault: Boolean, sortOrder: Int) {
        tenant.prepareStatement("UPDATE pos_tax_rates SET name = ?, percent = ?, is_default = ?, sort_order = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?").use { update ->
            update.setString(1, name)
            update.setBigDecimal(2, percent)
            update.setBoolean(3, isDefault)
            update.setInt(4, sortOrder)
            update.setObject(5, id)
            update.executeUpdate()
        }
    }
}
