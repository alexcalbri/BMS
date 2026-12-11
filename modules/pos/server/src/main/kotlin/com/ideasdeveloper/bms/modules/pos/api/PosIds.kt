// Identidad del modulo Punto de venta: su id, su nombre, los ids de sus permisos y las claves de sus series de numeracion.

package com.ideasdeveloper.bms.modules.pos.api

object PosModule {
    const val id = "pos"
    const val displayName = "Punto de venta"

    /** Entra al punto de venta y ve el catalogo. */
    const val View = "pos.view"

    /** Productos, categorias, variantes, modificadores, precios e impuestos de cada producto. */
    const val CatalogManage = "pos.catalog.manage"

    /** Marca un producto o un modificador como agotado o disponible. */
    const val CatalogAvailability = "pos.catalog.availability"

    /** Moneda, tasas, exoneraciones, cargo por servicio, propinas, estaciones y series de numeracion. */
    const val SettingsManage = "pos.settings.manage"
}

/** Claves de las series de numeracion del modulo (tabla `document_sequences` del Core, modulo `pos`). */
object PosSeriesKeys {
    const val Receipt = "receipt"
    const val Order = "order"
    const val CashSession = "cash_session"
}
