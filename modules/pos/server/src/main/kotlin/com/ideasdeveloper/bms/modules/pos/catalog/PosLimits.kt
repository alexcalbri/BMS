// Limites de uso del catalogo por empresa (nunca por modulo ni para ahorrar tokens): cuantos elementos caben y el mensaje de cada tope.

package com.ideasdeveloper.bms.modules.pos.catalog

import com.ideasdeveloper.bms.modules.pos.api.PosValidationException
import com.ideasdeveloper.bms.server.i18n.tr

object PosLimits {
    const val Products = 5_000
    // Con los archivados: crear y archivar en bucle no hace crecer la tabla sin limite.
    const val ProductsTotal = Products * 4
    const val Categories = 300
    const val VariantsPerProduct = 20
    const val ModifierGroups = 500
    const val ModifiersPerGroup = 100
    const val TaxRates = 20
    const val ActiveExemptions = 50
    const val Stations = 20

    // Un producto archivado no cuenta; los demas conteos son de lo que esta activo.
    fun productRoom(active: Int) = room(active, Products, tr("Se alcanzo el maximo de {0} productos activos.", Products))

    fun productTotalRoom(all: Int) = room(all, ProductsTotal, tr("Se alcanzo el maximo de {0} productos entre activos y archivados.", ProductsTotal))

    fun categoryRoom(active: Int) = room(active, Categories, tr("Se alcanzo el maximo de {0} categorias activas.", Categories))

    fun variantRoom(active: Int) = room(active, VariantsPerProduct, tr("Un producto admite hasta {0} variantes activas.", VariantsPerProduct))

    fun modifierGroupRoom(active: Int) = room(active, ModifierGroups, tr("Se alcanzo el maximo de {0} grupos de modificadores activos.", ModifierGroups))

    fun modifierRoom(active: Int) = room(active, ModifiersPerGroup, tr("Un grupo admite hasta {0} modificadores activos.", ModifiersPerGroup))

    fun taxRateRoom(existing: Int) = room(existing, TaxRates, tr("Se alcanzo el maximo de {0} tasas de impuesto.", TaxRates))

    fun exemptionRoom(inForce: Int) = room(inForce, ActiveExemptions, tr("Se alcanzo el maximo de {0} exoneraciones vigentes.", ActiveExemptions))

    fun stationRoom(active: Int) = room(active, Stations, tr("Se alcanzo el maximo de {0} estaciones activas.", Stations))

    private fun room(current: Int, max: Int, message: String) {
        if (current >= max) throw PosValidationException(message)
    }
}
