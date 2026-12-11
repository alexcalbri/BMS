// Ajustes generales del Punto de venta: moneda, zona horaria, precios con impuesto, cargo por servicio, propinas sugeridas, estaciones de preparacion
// y configuracion de las series de numeracion (sobre el numerador del Core). Las escrituras piden pos.settings.manage y nunca corren en "Ver como".

package com.ideasdeveloper.bms.modules.pos.settings

import com.ideasdeveloper.bms.modules.pos.PosActivity
import com.ideasdeveloper.bms.modules.pos.PosGuards
import com.ideasdeveloper.bms.modules.pos.PosSql
import com.ideasdeveloper.bms.modules.pos.api.Actor
import com.ideasdeveloper.bms.modules.pos.api.PosModule
import com.ideasdeveloper.bms.modules.pos.api.PosSeriesKeys
import com.ideasdeveloper.bms.modules.pos.api.PosValidationException
import com.ideasdeveloper.bms.modules.pos.catalog.PosLimits
import com.ideasdeveloper.bms.modules.pos.catalog.PosText
import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.money.Money
import com.ideasdeveloper.bms.server.money.MoneyException
import com.ideasdeveloper.bms.server.numbering.DocumentNumberException
import com.ideasdeveloper.bms.server.numbering.DocumentSeries
import com.ideasdeveloper.bms.server.numbering.ModuleDocumentNumbers
import com.ideasdeveloper.bms.server.numbering.ResetPolicy
import com.ideasdeveloper.bms.server.viewas.ViewAsContext
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Connection
import java.time.DateTimeException
import java.time.ZoneId
import java.util.UUID

object PosSettingsService {
    private const val MaxTips = 4
    private val Hundred = BigDecimal(100)
    private val SeriesKeys = setOf(PosSeriesKeys.Receipt, PosSeriesKeys.Order, PosSeriesKeys.CashSession)

    // ── Ajustes generales ──

    fun settings(tenant: Connection): PosSettings =
        tenant.prepareStatement("SELECT currency, prices_include_tax, time_zone, service_charge_percent, service_charge_taxable, tip_suggestions FROM pos_settings WHERE id = 1").use { query ->
            query.executeQuery().use { rows ->
                if (!rows.next()) throw PosValidationException(tr("El punto de venta no esta configurado."))
                @Suppress("UNCHECKED_CAST")
                val tips = (rows.getArray(6).array as Array<BigDecimal>).toList()
                PosSettings(rows.getString(1).trim(), rows.getBoolean(2), rows.getString(3), rows.getBigDecimal(4), rows.getBoolean(5), tips)
            }
        }

    /** Guarda los ajustes. Si cambia la zona horaria, la serie diaria de comandas se iguala a ella. */
    fun saveSettings(tenant: Connection, actor: Actor, numbers: ModuleDocumentNumbers, input: PosSettings): PosSettings {
        PosGuards.write(actor, "cambiar los ajustes del punto de venta", PosModule.SettingsManage)
        return PosSql.transaction(tenant) {
            val before = settings(tenant)
            val clean = PosSettings(
                currency = try { Money.currency(input.currency) } catch (failure: MoneyException) { throw PosValidationException(failure.message.orEmpty()) },
                pricesIncludeTax = input.pricesIncludeTax,
                timeZone = zone(input.timeZone),
                serviceChargePercent = percent(input.serviceChargePercent),
                serviceChargeTaxable = input.serviceChargeTaxable,
                tipSuggestions = tips(input.tipSuggestions),
            )
            tenant.prepareStatement(
                "UPDATE pos_settings SET currency = ?, prices_include_tax = ?, time_zone = ?, service_charge_percent = ?, service_charge_taxable = ?, tip_suggestions = ?, updated_at = CURRENT_TIMESTAMP WHERE id = 1"
            ).use { update ->
                update.setString(1, clean.currency)
                update.setBoolean(2, clean.pricesIncludeTax)
                update.setString(3, clean.timeZone)
                update.setBigDecimal(4, clean.serviceChargePercent)
                update.setBoolean(5, clean.serviceChargeTaxable)
                update.setArray(6, tenant.createArrayOf("numeric", clean.tipSuggestions.toTypedArray()))
                update.executeUpdate()
            }
            PosSeries.ensure(tenant, numbers)
            if (clean.timeZone != before.timeZone) {
                numbers.list(tenant).firstOrNull { it.spec.key == PosSeriesKeys.Order }?.let { order ->
                    numbers.configure(tenant, order.spec.key, order.spec.prefix, order.spec.padding, order.spec.reset, clean.timeZone, null)
                }
            }
            PosActivity.updated(
                tenant, actor, PosActivity.Settings, "pos", "Punto de venta", "Cambio los ajustes del punto de venta.",
                settingsValues(before), settingsValues(clean), PosActivity.SettingsLabels,
            )
            settings(tenant)
        }
    }

    // ── Estaciones de preparacion ──

    fun listStations(tenant: Connection, includeInactive: Boolean = true): List<PosStation> =
        tenant.prepareStatement("SELECT id, name, active, sort_order FROM pos_prep_stations ${if (includeInactive) "" else "WHERE active"} ORDER BY sort_order, lower(name)").use { query ->
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(PosStation(rows.getObject(1, UUID::class.java), rows.getString(2), rows.getBoolean(3), rows.getInt(4))) } }
        }

    /** Crea ([id] nulo) o renombra una estacion; el nombre no se repite (sin distinguir mayusculas). */
    fun saveStation(tenant: Connection, actor: Actor, name: String, id: UUID? = null): PosStation {
        PosGuards.write(actor, "guardar una estacion de preparacion", PosModule.SettingsManage)
        return PosSql.transaction(tenant) {
            PosSql.lockCompany(tenant)
            val clean = name.trim()
            if (clean.isEmpty() || clean.length > 40) throw PosValidationException(tr("El nombre debe tener entre 1 y {0} caracteres.", 40))
            PosText.singleLine(clean)
            val all = listStations(tenant)
            if (all.any { it.name.equals(clean, ignoreCase = true) && it.id != id }) throw PosValidationException(tr("Ya hay una estacion con ese nombre."))
            if (id == null) {
                PosLimits.stationRoom(all.count { it.active })
                val newId = tenant.prepareStatement("INSERT INTO pos_prep_stations (name, sort_order) VALUES (?, ?) RETURNING id").use { insert ->
                    insert.setString(1, clean)
                    insert.setInt(2, (all.maxOfOrNull { it.sortOrder } ?: -1) + 1)
                    insert.executeQuery().use { it.next(); it.getObject(1, UUID::class.java) }
                }
                PosActivity.created(tenant, actor, PosActivity.Station, newId.toString(), clean, "Creo la estacion $clean.", mapOf("name" to clean), PosActivity.StationLabels)
                listStations(tenant).first { it.id == newId }
            } else {
                val before = all.firstOrNull { it.id == id } ?: throw PosValidationException(tr("La estacion no existe."))
                tenant.prepareStatement("UPDATE pos_prep_stations SET name = ? WHERE id = ?").use { update -> update.setString(1, clean); update.setObject(2, id); update.executeUpdate() }
                PosActivity.updated(tenant, actor, PosActivity.Station, id.toString(), clean, "Edito la estacion $clean.", mapOf("name" to before.name), mapOf("name" to clean), PosActivity.StationLabels)
                listStations(tenant).first { it.id == id }
            }
        }
    }

    /** Activa o apaga una estacion: una apagada no recibe comandas (sus productos quedan sin estacion) y nada se borra. */
    fun setStationActive(tenant: Connection, actor: Actor, id: UUID, active: Boolean) {
        PosGuards.write(actor, "activar o desactivar una estacion", PosModule.SettingsManage)
        PosSql.transaction(tenant) {
            if (active) PosSql.lockCompany(tenant)
            val station = listStations(tenant).firstOrNull { it.id == id } ?: throw PosValidationException(tr("La estacion no existe."))
            if (station.active == active) return@transaction
            if (active) PosLimits.stationRoom(listStations(tenant).count { it.active })
            tenant.prepareStatement("UPDATE pos_prep_stations SET active = ? WHERE id = ?").use { update -> update.setBoolean(1, active); update.setObject(2, id); update.executeUpdate() }
            PosActivity.write(
                tenant, actor, PosActivity.Station, id.toString(), station.name, if (active) ActivityActions.Enabled else ActivityActions.Disabled,
                "${if (active) "Activo" else "Desactivo"} la estacion ${station.name}.",
            )
        }
    }

    // ── Series de numeracion ──

    /** Las series del modulo; las define si faltan (salvo mientras se ve la app como otro usuario, que no escribe). */
    fun listSeries(tenant: Connection, numbers: ModuleDocumentNumbers): List<DocumentSeries> {
        if (!ViewAsContext.active) PosSeries.ensure(tenant, numbers)
        return numbers.list(tenant)
    }

    /** Cambia el formato de una serie con la zona horaria de la empresa. El siguiente numero solo puede subir. */
    fun configureSeries(tenant: Connection, actor: Actor, numbers: ModuleDocumentNumbers, key: String, prefix: String, padding: Int, reset: ResetPolicy, nextValue: Long?) {
        PosGuards.write(actor, "cambiar una serie de numeracion", PosModule.SettingsManage)
        if (key !in SeriesKeys) throw PosValidationException(tr("La serie no existe."))
        PosSql.transaction(tenant) {
            PosSeries.ensure(tenant, numbers)
            val before = numbers.list(tenant).first { it.spec.key == key }
            try {
                numbers.configure(tenant, key, prefix, padding, reset, settings(tenant).timeZone, nextValue)
            } catch (failure: DocumentNumberException) {
                throw PosValidationException(failure.message.orEmpty())
            }
            val after = numbers.list(tenant).first { it.spec.key == key }
            PosActivity.updated(
                tenant, actor, PosActivity.Series, key, before.spec.label, "Cambio la serie ${before.spec.label}.",
                seriesValues(before), seriesValues(after), PosActivity.SeriesLabels,
            )
        }
    }

    // ── Ayudas privadas ──

    private fun seriesValues(series: DocumentSeries): Map<String, Any?> =
        mapOf("prefix" to series.spec.prefix, "padding" to series.spec.padding, "reset" to series.spec.reset.code, "nextValue" to series.nextValue)

    private fun settingsValues(settings: PosSettings): Map<String, Any?> = mapOf(
        "currency" to settings.currency,
        "pricesIncludeTax" to settings.pricesIncludeTax,
        "timeZone" to settings.timeZone,
        "serviceChargePercent" to settings.serviceChargePercent.stripTrailingZeros().toPlainString(),
        "serviceChargeTaxable" to settings.serviceChargeTaxable,
        "tipSuggestions" to settings.tipSuggestions.joinToString(", ") { it.stripTrailingZeros().toPlainString() },
    )

    private fun zone(text: String): String {
        val clean = text.trim()
        try {
            if (clean.isEmpty() || clean.length > 64) throw DateTimeException("empty")
            ZoneId.of(clean)
        } catch (_: DateTimeException) {
            throw PosValidationException(tr("La zona horaria '{0}' no es valida.", clean))
        }
        return clean
    }

    private fun percent(value: BigDecimal): BigDecimal {
        if (value.signum() < 0 || value > Hundred || (value.signum() != 0 && value.stripTrailingZeros().scale() > 2)) {
            throw PosValidationException(tr("El porcentaje debe estar entre 0 y 100, con hasta 2 decimales."))
        }
        return value.setScale(2, RoundingMode.HALF_UP)
    }

    private fun tips(values: List<BigDecimal>): List<BigDecimal> {
        if (values.size > MaxTips) throw PosValidationException(tr("Se admiten hasta {0} propinas sugeridas.", MaxTips))
        return values.map(::percent).distinct().sorted()
    }
}
