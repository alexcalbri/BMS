// Destinos de impresion del Punto de venta: los recibos y una comanda por cada estacion de preparacion activa (cocina, barra...).
// Solo claves y nombres: el servidor no se conecta a ninguna impresora; la app asigna una impresora del equipo a cada destino.

package com.ideasdeveloper.bms.modules.pos.printing

import com.ideasdeveloper.bms.modules.pos.api.PosModule
import com.ideasdeveloper.bms.modules.pos.settings.PosSettingsService
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.printing.ModulePrintTargets
import com.ideasdeveloper.bms.ui.UiPrintTarget
import java.sql.Connection
import java.util.UUID

object PosPrintTargets : ModulePrintTargets {
    // ── Claves ──

    const val Receipt = "receipt"
    private const val StationPrefix = "station:"

    /** La clave del destino de la estacion [id] (cumple PrintingIds.TargetKeyPattern: un uuid en minusculas son 36 caracteres). */
    fun stationKey(id: UUID): String = "$StationPrefix$id"

    /** El id de la estacion de una clave `station:<uuid>`, o nulo si no tiene esa forma. */
    fun stationOf(key: String): UUID? =
        key.takeIf { it.startsWith(StationPrefix) }?.removePrefix(StationPrefix)?.let { runCatching { UUID.fromString(it) }.getOrNull() }?.takeIf { stationKey(it) == key }

    // ── Destinos ──

    /** Lo que el usuario puede imprimir ahora en la empresa de [tenant]: nada sin `pos.view`; con el, Recibos y las estaciones activas. */
    override fun targets(tenant: Connection, access: ModulePermissions): List<UiPrintTarget> {
        if (!(access.businessOwner || access.serverOwner || access.has(PosModule.View))) return emptyList()
        return listOf(UiPrintTarget(Receipt, tr("Recibos"))) +
            PosSettingsService.listStations(tenant, includeInactive = false).map { UiPrintTarget(stationKey(it.id), it.name) }
    }
}
