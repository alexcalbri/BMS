// Datos del catalogo del Punto de venta: categorias, productos, variantes, grupos de modificadores y los datos de entrada de cada uno.
// Los precios guardados son netos (4 decimales); lo que se teclea (`price`, `priceDelta`) va como se muestra en la empresa y el servicio lo convierte.

package com.ideasdeveloper.bms.modules.pos.catalog

import java.math.BigDecimal
import java.util.UUID

// ── Categorias ──

data class PosCategory(val id: UUID, val name: String, val labelColor: String?, val prepStationId: UUID?, val sortOrder: Int, val active: Boolean)

data class CategoryInput(val name: String, val labelColor: String? = null, val prepStationId: UUID? = null)

// ── Productos ──

data class PosVariant(val id: UUID, val productId: UUID, val name: String, val priceNet: BigDecimal, val sortOrder: Int, val active: Boolean)

/** Un producto con sus enlaces; [variants] trae las activas y las archivadas. */
data class PosProduct(
    val id: UUID,
    val categoryId: UUID,
    val name: String,
    val shortName: String?,
    val description: String,
    val sku: String?,
    val priceNet: BigDecimal,
    val openPrice: Boolean,
    val prepStationId: UUID?,
    val available: Boolean,
    val active: Boolean,
    val sortOrder: Int,
    val imageBackend: String?,
    val imageRef: String?,
    val imageSize: Long,
    val taxRateIds: List<UUID>,
    val modifierGroupIds: List<UUID>,
    val variants: List<PosVariant>,
)

/** Un producto de una lista con su precio como se muestra: [normalPrice] con todas sus tasas, [todayPrice] con las vigentes hoy. */
data class PosProductListing(val product: PosProduct, val normalPrice: BigDecimal, val todayPrice: BigDecimal) {
    val differs: Boolean get() = normalPrice.compareTo(todayPrice) != 0
}

data class ProductFilter(
    val categoryId: UUID? = null,
    val search: String = "",
    val includeArchived: Boolean = false,
    val onlyUnavailable: Boolean = false,
    val limit: Int = 200,
    val offset: Int = 0,
)

/** [price] es lo tecleado: con impuesto o sin el segun el ajuste de la empresa. */
data class ProductInput(
    val categoryId: UUID,
    val name: String,
    val shortName: String? = null,
    val description: String = "",
    val sku: String? = null,
    val price: BigDecimal = BigDecimal.ZERO,
    val openPrice: Boolean = false,
    val prepStationId: UUID? = null,
    val taxRateIds: List<UUID> = emptyList(),
    val modifierGroupIds: List<UUID> = emptyList(),
)

/** [price] es lo tecleado, convertido con las tasas normales del producto. */
data class VariantInput(val name: String, val price: BigDecimal)

// ── Modificadores ──

data class PosModifier(val id: UUID, val groupId: UUID, val name: String, val priceDeltaNet: BigDecimal, val available: Boolean, val sortOrder: Int, val active: Boolean)

data class PosModifierGroup(val id: UUID, val name: String, val minSelect: Int, val maxSelect: Int?, val sortOrder: Int, val active: Boolean, val modifiers: List<PosModifier>)

/**
 * [id] nulo crea el modificador; [priceDelta] es lo tecleado (se convierte con la tasa por defecto de la empresa).
 * [priceDeltaNet], si viene, es el neto exacto y se usa en lugar de [priceDelta]: sirve para volver a enviar un modificador sin tocar su precio (reconvertirlo desde lo mostrado puede perder decimales).
 */
data class ModifierInput(val id: UUID?, val name: String, val priceDelta: BigDecimal = BigDecimal.ZERO, val available: Boolean = true, val priceDeltaNet: BigDecimal? = null)

/** Los modificadores de la lista se guardan en ese orden; los que ya existian y no estan en ella se archivan (nada se borra). */
data class ModifierGroupInput(val name: String, val minSelect: Int = 0, val maxSelect: Int? = null, val modifiers: List<ModifierInput> = emptyList())

// ── Resumen ──

/** Cuantos elementos tiene el catalogo (activos) y cuantos productos estan agotados. */
data class PosCatalogSummary(val products: Int, val unavailable: Int, val categories: Int, val modifierGroups: Int)

// ── Estaciones ──

data class PosStationRef(val id: UUID, val name: String)
