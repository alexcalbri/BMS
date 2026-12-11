// Series de numeracion del Punto de venta: su definicion (recibos, comandas del dia, turnos de caja) sobre el numerador del Core.

package com.ideasdeveloper.bms.modules.pos.settings

import com.ideasdeveloper.bms.modules.pos.api.PosSeriesKeys
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.numbering.ModuleDocumentNumbers
import com.ideasdeveloper.bms.server.numbering.ResetPolicy
import com.ideasdeveloper.bms.server.numbering.SeriesSpec
import java.sql.Connection

object PosSeries {
    // ── Definicion ──

    // El nombre se guarda en castellano (la fuente): las pantallas lo traducen al mostrarlo.
    /** Las tres series; la de comandas reinicia cada dia en la zona horaria [timeZone] de la empresa. */
    fun specs(timeZone: String): List<SeriesSpec> = listOf(
        SeriesSpec(PosSeriesKeys.Receipt, msg("Recibos"), prefix = "R-", padding = 6, reset = ResetPolicy.Never, timeZone = timeZone),
        SeriesSpec(PosSeriesKeys.Order, msg("Comandas"), prefix = "C-", padding = 3, reset = ResetPolicy.Daily, timeZone = timeZone),
        SeriesSpec(PosSeriesKeys.CashSession, msg("Turnos de caja"), prefix = "T-", padding = 6, reset = ResetPolicy.Never, timeZone = timeZone),
    )

    /** Crea las series que falten con la zona horaria de los ajustes; no pisa las ya configuradas (idempotente). */
    fun ensure(tenant: Connection, numbers: ModuleDocumentNumbers) {
        specs(timeZoneOf(tenant)).forEach { numbers.define(tenant, it) }
    }

    // ── Ayudas privadas ──

    private fun timeZoneOf(tenant: Connection): String =
        tenant.prepareStatement("SELECT time_zone FROM pos_settings WHERE id = 1").use { query ->
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else "America/Panama" }
        }
}
