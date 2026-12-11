// Reglas del catalogo del Punto de venta: categorias, productos, variantes, modificadores, disponibilidad y estacion de preparacion.
// Cada funcion recibe la conexion de la empresa y el actor; los permisos se comprueban aqui, "Ver como" nunca escribe y cada cambio deja su fila de actividad
// en la misma transaccion. Nada se borra: se archiva. El SQL vive en PosCatalogRepository y el precio en PosPricing.

package com.ideasdeveloper.bms.modules.pos.catalog

import com.ideasdeveloper.bms.modules.pos.PosActivity
import com.ideasdeveloper.bms.modules.pos.PosGuards
import com.ideasdeveloper.bms.modules.pos.PosSql
import com.ideasdeveloper.bms.modules.pos.api.Actor
import com.ideasdeveloper.bms.modules.pos.api.PosModule
import com.ideasdeveloper.bms.modules.pos.api.PosValidationException
import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.money.Money
import com.ideasdeveloper.bms.server.money.MoneyException
import com.ideasdeveloper.bms.server.storage.StoredFileRef
import com.ideasdeveloper.bms.ui.UiLabelColor
import java.math.BigDecimal
import java.sql.Connection
import java.time.Instant
import java.util.UUID

object PosCatalogService {
    // Tope de un precio tecleado (cabe en NUMERIC(14,4) con holgura).
    private val MaxTyped = BigDecimal("9999999.99")

    // ── Resumen ──

    /** Los conteos del catalogo para la pantalla de inicio. */
    fun summary(tenant: Connection, actor: Actor): PosCatalogSummary {
        PosGuards.require(actor, PosModule.View)
        return PosCatalogRepository.summary(tenant)
    }

    // ── Categorias ──

    fun listCategories(tenant: Connection, actor: Actor, includeArchived: Boolean = false): List<PosCategory> {
        PosGuards.require(actor, PosModule.View)
        return PosCatalogRepository.categories(tenant, includeArchived)
    }

    fun saveCategory(tenant: Connection, actor: Actor, input: CategoryInput, id: UUID? = null): PosCategory {
        PosGuards.write(actor, "guardar una categoria", PosModule.CatalogManage)
        return PosSql.transaction(tenant) {
            PosSql.lockCompany(tenant)
            val clean = CategoryInput(name(input.name, 60), color(input.labelColor), station(tenant, input.prepStationId))
            if (id == null) {
                PosLimits.categoryRoom(PosCatalogRepository.countActiveCategories(tenant))
                val newId = PosCatalogRepository.insertCategory(tenant, clean, PosCatalogRepository.nextCategoryOrder(tenant))
                PosActivity.created(tenant, actor, PosActivity.Category, newId.toString(), clean.name, "Creo la categoria ${clean.name}.", categoryValues(tenant, clean), PosActivity.CategoryLabels)
                PosCatalogRepository.category(tenant, newId)!!
            } else {
                val before = PosCatalogRepository.category(tenant, id) ?: throw notFound(tr("La categoria no existe."))
                PosCatalogRepository.updateCategory(tenant, id, clean)
                PosActivity.updated(
                    tenant, actor, PosActivity.Category, id.toString(), clean.name, "Edito la categoria ${clean.name}.",
                    categoryValues(tenant, CategoryInput(before.name, before.labelColor, before.prepStationId)), categoryValues(tenant, clean), PosActivity.CategoryLabels,
                )
                PosCatalogRepository.category(tenant, id)!!
            }
        }
    }

    /** Sube o baja una categoria un lugar entre las activas. */
    fun moveCategory(tenant: Connection, actor: Actor, id: UUID, up: Boolean) {
        PosGuards.write(actor, "mover una categoria", PosModule.CatalogManage)
        PosSql.transaction(tenant) {
            val all = PosCatalogRepository.categories(tenant, includeArchived = true)
            val category = all.firstOrNull { it.id == id } ?: throw notFound(tr("La categoria no existe."))
            val active = all.filter { it.active }
            val index = active.indexOfFirst { it.id == id }
            val neighbour = active.getOrNull(if (up) index - 1 else index + 1) ?: return@transaction
            val order = all.map { it.id }.toMutableList()
            val a = order.indexOf(id)
            val b = order.indexOf(neighbour.id)
            order[a] = neighbour.id
            order[b] = id
            PosCatalogRepository.setCategoryOrder(tenant, order)
            PosActivity.write(
                tenant, actor, PosActivity.Category, id.toString(), category.name, ActivityActions.Updated,
                "${if (up) "Subio" else "Bajo"} la categoria ${category.name}.",
                listOf(ActivityChange.of("sortOrder", "Orden", a + 1, b + 1)),
            )
        }
    }

    fun archiveCategory(tenant: Connection, actor: Actor, id: UUID, archived: Boolean = true) {
        PosGuards.write(actor, "archivar una categoria", PosModule.CatalogManage)
        PosSql.transaction(tenant) {
            if (!archived) PosSql.lockCompany(tenant)
            val category = PosCatalogRepository.category(tenant, id) ?: throw notFound(tr("La categoria no existe."))
            if (category.active == !archived) return@transaction
            if (archived && PosCatalogRepository.products(tenant, ProductFilter(categoryId = id, limit = 1)).isNotEmpty()) {
                throw PosValidationException(tr("La categoria tiene productos activos: archivalos o muevelos primero."))
            }
            if (!archived) PosLimits.categoryRoom(PosCatalogRepository.countActiveCategories(tenant))
            PosCatalogRepository.setCategoryActive(tenant, id, !archived)
            PosActivity.write(
                tenant, actor, PosActivity.Category, id.toString(), category.name, if (archived) ActivityActions.Archived else ActivityActions.Restored,
                "${if (archived) "Archivo" else "Restauro"} la categoria ${category.name}.",
            )
        }
    }

    // ── Productos ──

    /** Los productos del [filter] con su precio como se muestra: el normal (todas sus tasas) y el de hoy (las vigentes en [at]). */
    fun listProducts(tenant: Connection, actor: Actor, filter: ProductFilter = ProductFilter(), at: Instant = Instant.now()): List<PosProductListing> {
        PosGuards.require(actor, PosModule.View)
        return listings(tenant, PosCatalogRepository.products(tenant, filter.copy(limit = filter.limit.coerceIn(1, 500), offset = filter.offset.coerceAtLeast(0))), at)
    }

    /** Cuantos productos cumplen [filter] (sin pagina). */
    fun countProducts(tenant: Connection, actor: Actor, filter: ProductFilter = ProductFilter()): Int {
        PosGuards.require(actor, PosModule.View)
        return PosCatalogRepository.countProducts(tenant, filter)
    }

    /** Un producto con su precio como se muestra (el normal y el de hoy). */
    fun productListing(tenant: Connection, actor: Actor, id: UUID, at: Instant = Instant.now()): PosProductListing {
        PosGuards.require(actor, PosModule.View)
        val product = PosCatalogRepository.product(tenant, id) ?: throw notFound(tr("El producto no existe."))
        return listings(tenant, listOf(product), at).single()
    }

    fun product(tenant: Connection, actor: Actor, id: UUID): PosProduct {
        PosGuards.require(actor, PosModule.View)
        return PosCatalogRepository.product(tenant, id) ?: throw notFound(tr("El producto no existe."))
    }

    /** Crea ([id] nulo) o edita un producto. `input.price` es lo tecleado: se convierte a neto con las tasas NORMALES del producto, esten vigentes o no. */
    fun saveProduct(tenant: Connection, actor: Actor, input: ProductInput, id: UUID? = null): PosProduct {
        PosGuards.write(actor, "guardar un producto", PosModule.CatalogManage)
        return PosSql.transaction(tenant) {
            PosSql.lockCompany(tenant)
            val settings = PosPricing.pricingSettings(tenant)
            val before = id?.let { PosCatalogRepository.product(tenant, it) ?: throw notFound(tr("El producto no existe.")) }
            val category = PosCatalogRepository.category(tenant, input.categoryId) ?: throw PosValidationException(tr("La categoria no existe."))
            if (!category.active && before?.categoryId != category.id) throw PosValidationException(tr("La categoria esta archivada."))
            val rateIds = input.taxRateIds.distinct()
            val rates = PosCatalogRepository.rates(tenant, rateIds)
            if (rates.size != rateIds.size) throw PosValidationException(tr("Una tasa de impuesto no existe."))
            if (rateIds.size > PosLimits.TaxRates) throw PosValidationException(tr("Un producto admite hasta {0} tasas.", PosLimits.TaxRates))
            val groupIds = input.modifierGroupIds.distinct()
            if (PosCatalogRepository.countActiveGroups(tenant, groupIds) != groupIds.size) throw PosValidationException(tr("Un grupo de modificadores no existe o esta archivado."))
            val sku = optional(input.sku, 40, tr("El SKU admite hasta {0} caracteres.", 40))
            if (sku != null && PosCatalogRepository.skuTaken(tenant, sku, id)) throw PosValidationException(tr("Ya hay un producto con ese SKU."))
            val description = input.description.trim()
            if (description.length > 500) throw PosValidationException(tr("La descripcion admite hasta {0} caracteres.", 500))
            val net = PosPricing.netFromEntered(typed(input.price, settings.currency), rates.map { it.ref }, settings.pricesIncludeTax)
            val row = PosCatalogRepository.ProductRow(
                category.id, name(input.name, 120), optional(input.shortName, 40, tr("El nombre corto admite hasta {0} caracteres.", 40)), description, sku, net, input.openPrice,
                station(tenant, input.prepStationId),
            )
            val productId = if (before == null) {
                PosLimits.productRoom(PosCatalogRepository.countActiveProducts(tenant))
                PosLimits.productTotalRoom(PosCatalogRepository.countAllProducts(tenant))
                PosCatalogRepository.insertProduct(tenant, row, PosCatalogRepository.nextProductOrder(tenant, category.id))
            } else {
                PosCatalogRepository.updateProduct(tenant, before.id, row)
                before.id
            }
            PosCatalogRepository.replaceProductTaxes(tenant, productId, rateIds)
            PosCatalogRepository.replaceProductGroups(tenant, productId, groupIds)
            val after = PosCatalogRepository.product(tenant, productId)!!
            if (before == null) {
                PosActivity.created(tenant, actor, PosActivity.Product, productId.toString(), after.name, "Creo el producto ${after.name}.", productValues(tenant, after), PosActivity.ProductLabels)
            } else {
                PosActivity.updated(
                    tenant, actor, PosActivity.Product, productId.toString(), after.name, "Edito el producto ${after.name}.",
                    productValues(tenant, before), productValues(tenant, after), PosActivity.ProductLabels,
                )
            }
            after
        }
    }

    /** Marca un producto como agotado (`available` falso) o disponible. */
    fun setAvailability(tenant: Connection, actor: Actor, productId: UUID, available: Boolean) {
        PosGuards.write(actor, "marcar un producto", PosModule.CatalogAvailability, PosModule.CatalogManage)
        PosGuards.require(actor, PosModule.View)
        PosSql.transaction(tenant) {
            val product = PosCatalogRepository.product(tenant, productId) ?: throw notFound(tr("El producto no existe."))
            if (product.available == available) return@transaction
            PosCatalogRepository.setProductAvailable(tenant, productId, available)
            PosActivity.write(
                tenant, actor, PosActivity.Product, productId.toString(), product.name, AvailabilityAction,
                "${if (available) "Marco disponible" else "Marco agotado"} el producto ${product.name}.",
                listOf(ActivityChange.of("available", "Disponibilidad", availabilityText(!available), availabilityText(available))),
            )
        }
    }

    /** Archiva un producto (o lo restaura con [archived] falso): nada se borra y las ventas ya hechas conservan sus copias. */
    fun archiveProduct(tenant: Connection, actor: Actor, id: UUID, archived: Boolean = true) {
        PosGuards.write(actor, "archivar un producto", PosModule.CatalogManage)
        PosSql.transaction(tenant) {
            if (!archived) PosSql.lockCompany(tenant)
            val product = PosCatalogRepository.product(tenant, id) ?: throw notFound(tr("El producto no existe."))
            if (product.active == !archived) return@transaction
            if (!archived) PosLimits.productRoom(PosCatalogRepository.countActiveProducts(tenant))
            PosCatalogRepository.setProductActive(tenant, id, !archived)
            PosActivity.write(
                tenant, actor, PosActivity.Product, id.toString(), product.name, if (archived) ActivityActions.Archived else ActivityActions.Restored,
                "${if (archived) "Archivo" else "Restauro"} el producto ${product.name}.",
            )
        }
    }

    /**
     * Pone o quita ([image] nulo) la imagen de un producto y devuelve la anterior para que quien llama borre su archivo cuando la transaccion termine.
     * Solo se guarda donde esta el archivo; el contenido nunca entra en el registro de actividad.
     */
    fun setImage(tenant: Connection, actor: Actor, productId: UUID, image: StoredFileRef?): StoredFileRef? {
        PosGuards.write(actor, "cambiar la imagen de un producto", PosModule.CatalogManage)
        return PosSql.transaction(tenant) {
            // La fila del producto se bloquea antes de leerla: dos subidas a la vez se ordenan y cada una devuelve la imagen que de verdad reemplaza.
            if (!PosCatalogRepository.lockProduct(tenant, productId)) throw notFound(tr("El producto no existe."))
            val product = PosCatalogRepository.product(tenant, productId) ?: throw notFound(tr("El producto no existe."))
            val previous = if (product.imageBackend != null && product.imageRef != null) StoredFileRef(product.imageBackend, product.imageRef, product.imageSize) else null
            PosCatalogRepository.setProductImage(tenant, productId, image?.backend, image?.ref, image?.size)
            PosActivity.write(
                tenant, actor, PosActivity.Product, productId.toString(), product.name, ActivityActions.Updated,
                "${if (image == null) "Quito" else "Cambio"} la imagen del producto ${product.name}.",
                listOf(ActivityChange.of("image", "Imagen", if (previous == null) "Sin imagen" else "Con imagen", if (image == null) "Sin imagen" else "Con imagen")),
            )
            previous
        }
    }

    // ── Variantes ──

    /** Crea ([id] nulo) o edita una variante de [productId]; su precio tecleado se convierte con las tasas normales del producto. */
    fun saveVariant(tenant: Connection, actor: Actor, productId: UUID, input: VariantInput, id: UUID? = null): PosVariant {
        PosGuards.write(actor, "guardar una variante", PosModule.CatalogManage)
        return PosSql.transaction(tenant) {
            if (id == null) PosSql.lockCompany(tenant)
            val settings = PosPricing.pricingSettings(tenant)
            val product = PosCatalogRepository.product(tenant, productId) ?: throw notFound(tr("El producto no existe."))
            val net = PosPricing.netFromEntered(typed(input.price, settings.currency), PosCatalogRepository.rates(tenant, product.taxRateIds).map { it.ref }, settings.pricesIncludeTax)
            val name = name(input.name, 40)
            if (id == null) {
                PosLimits.variantRoom(PosCatalogRepository.countActiveVariants(tenant, productId))
                val newId = PosCatalogRepository.insertVariant(tenant, productId, name, net)
                PosActivity.created(
                    tenant, actor, PosActivity.Variant, newId.toString(), name, "Creo la variante $name del producto ${product.name}.",
                    mapOf("name" to name, "priceNet" to net), PosActivity.VariantLabels,
                )
                PosCatalogRepository.variant(tenant, newId)!!
            } else {
                val before = PosCatalogRepository.variant(tenant, id)?.takeIf { it.productId == productId } ?: throw notFound(tr("La variante no existe."))
                PosCatalogRepository.updateVariant(tenant, id, name, net)
                PosActivity.updated(
                    tenant, actor, PosActivity.Variant, id.toString(), name, "Edito la variante $name del producto ${product.name}.",
                    mapOf("name" to before.name, "priceNet" to before.priceNet), mapOf("name" to name, "priceNet" to net), PosActivity.VariantLabels,
                )
                PosCatalogRepository.variant(tenant, id)!!
            }
        }
    }

    fun archiveVariant(tenant: Connection, actor: Actor, variantId: UUID, archived: Boolean = true) {
        PosGuards.write(actor, "archivar una variante", PosModule.CatalogManage)
        PosSql.transaction(tenant) {
            if (!archived) PosSql.lockCompany(tenant)
            val variant = PosCatalogRepository.variant(tenant, variantId) ?: throw notFound(tr("La variante no existe."))
            if (variant.active == !archived) return@transaction
            if (!archived) PosLimits.variantRoom(PosCatalogRepository.countActiveVariants(tenant, variant.productId))
            PosCatalogRepository.setVariantActive(tenant, variantId, !archived)
            PosActivity.write(
                tenant, actor, PosActivity.Variant, variantId.toString(), variant.name, if (archived) ActivityActions.Archived else ActivityActions.Restored,
                "${if (archived) "Archivo" else "Restauro"} la variante ${variant.name}.",
            )
        }
    }

    // ── Modificadores ──

    /** Los grupos con sus modificadores; con [limit] solo esa pagina desde [offset]. */
    fun listModifierGroups(tenant: Connection, actor: Actor, includeArchived: Boolean = false, limit: Int? = null, offset: Int = 0): List<PosModifierGroup> {
        PosGuards.require(actor, PosModule.View)
        return PosCatalogRepository.modifierGroups(tenant, includeArchived, limit?.coerceIn(1, 500), offset)
    }

    /** Un grupo con sus modificadores (archivado o no), o nulo si no existe. */
    fun modifierGroup(tenant: Connection, actor: Actor, id: UUID): PosModifierGroup? {
        PosGuards.require(actor, PosModule.View)
        return PosCatalogRepository.modifierGroup(tenant, id)
    }

    /** Cuantos grupos activos hay. */
    fun countModifierGroups(tenant: Connection, actor: Actor): Int {
        PosGuards.require(actor, PosModule.View)
        return PosCatalogRepository.countActiveGroups(tenant)
    }

    /**
     * Crea ([id] nulo) o edita un grupo con sus modificadores. El minimo no puede superar los modificadores del grupo y el maximo, si lo hay, no puede ser menor
     * que el minimo ni que 1. Los modificadores que ya existian y no vienen en la lista se archivan.
     */
    fun saveModifierGroup(tenant: Connection, actor: Actor, input: ModifierGroupInput, id: UUID? = null): PosModifierGroup {
        PosGuards.write(actor, "guardar un grupo de modificadores", PosModule.CatalogManage)
        return PosSql.transaction(tenant) {
            PosSql.lockCompany(tenant)
            val before = id?.let { PosCatalogRepository.modifierGroup(tenant, it) ?: throw notFound(tr("El grupo de modificadores no existe.")) }
            val name = name(input.name, 60)
            if (input.minSelect < 0 || input.minSelect > PosLimits.ModifiersPerGroup) throw PosValidationException(tr("El minimo debe estar entre 0 y {0}.", PosLimits.ModifiersPerGroup))
            val max = input.maxSelect
            if (max != null && (max < maxOf(input.minSelect, 1) || max > PosLimits.ModifiersPerGroup)) {
                throw PosValidationException(tr("El maximo debe ser al menos el minimo (y al menos 1), y no mas de {0}.", PosLimits.ModifiersPerGroup))
            }
            if (input.modifiers.size > PosLimits.ModifiersPerGroup) PosLimits.modifierRoom(PosLimits.ModifiersPerGroup)
            if (input.minSelect > input.modifiers.size) throw PosValidationException(tr("El minimo no puede ser mayor que los modificadores del grupo."))
            val ids = input.modifiers.mapNotNull { it.id }
            if (ids.size != ids.distinct().size) throw PosValidationException(tr("Un modificador esta repetido."))
            val existing = before?.modifiers.orEmpty().associateBy { it.id }
            if (ids.any { it !in existing }) throw PosValidationException(tr("Un modificador no es de este grupo."))
            val deltaRates = PosCatalogRepository.defaultRates(tenant)
            val settings = PosPricing.pricingSettings(tenant)
            val groupId = if (before == null) {
                PosLimits.modifierGroupRoom(PosCatalogRepository.countActiveGroups(tenant))
                PosCatalogRepository.insertGroup(tenant, name, input.minSelect, max, PosCatalogRepository.nextGroupOrder(tenant))
            } else {
                PosCatalogRepository.updateGroup(tenant, before.id, name, input.minSelect, max)
                before.id
            }
            val groupValues = mapOf<String, Any?>("name" to name, "minSelect" to input.minSelect, "maxSelect" to max)
            if (before == null) {
                PosActivity.created(tenant, actor, PosActivity.ModifierGroup, groupId.toString(), name, "Creo el grupo de modificadores $name.", groupValues, PosActivity.ModifierGroupLabels)
            } else {
                PosActivity.updated(
                    tenant, actor, PosActivity.ModifierGroup, groupId.toString(), name, "Edito el grupo de modificadores $name.",
                    mapOf("name" to before.name, "minSelect" to before.minSelect, "maxSelect" to before.maxSelect), groupValues, PosActivity.ModifierGroupLabels,
                )
            }
            input.modifiers.forEachIndexed { index, modifier ->
                val modifierName = name(modifier.name, 60)
                val delta = modifier.priceDeltaNet?.setScale(PosPricing.NetScale, java.math.RoundingMode.HALF_UP) ?: deltaNet(modifier.priceDelta, deltaRates, settings)
                val current = modifier.id?.let { existing.getValue(it) }
                if (current == null) {
                    PosCatalogRepository.insertModifier(tenant, groupId, modifierName, delta, modifier.available, index)
                    PosActivity.write(
                        tenant, actor, PosActivity.Modifier, null, modifierName, ActivityActions.Created, "Creo el modificador $modifierName en el grupo $name.",
                        listOf(ActivityChange.of("priceDeltaNet", "Diferencia sin impuesto", null, delta)),
                    )
                } else {
                    PosCatalogRepository.updateModifier(tenant, current.id, modifierName, delta, modifier.available, index)
                    PosActivity.updated(
                        tenant, actor, PosActivity.Modifier, current.id.toString(), modifierName, "Edito el modificador $modifierName del grupo $name.",
                        mapOf("name" to current.name, "priceDeltaNet" to current.priceDeltaNet), mapOf("name" to modifierName, "priceDeltaNet" to delta), PosActivity.ModifierLabels,
                    )
                }
            }
            existing.values.filter { it.active && it.id !in ids }.forEach { gone ->
                PosCatalogRepository.setModifierActive(tenant, gone.id, false)
                PosActivity.write(tenant, actor, PosActivity.Modifier, gone.id.toString(), gone.name, ActivityActions.Archived, "Archivo el modificador ${gone.name} del grupo $name.")
            }
            PosCatalogRepository.modifierGroup(tenant, groupId)!!
        }
    }

    fun archiveModifierGroup(tenant: Connection, actor: Actor, id: UUID, archived: Boolean = true) {
        PosGuards.write(actor, "archivar un grupo de modificadores", PosModule.CatalogManage)
        PosSql.transaction(tenant) {
            if (!archived) PosSql.lockCompany(tenant)
            val group = PosCatalogRepository.modifierGroup(tenant, id) ?: throw notFound(tr("El grupo de modificadores no existe."))
            if (group.active == !archived) return@transaction
            if (!archived) PosLimits.modifierGroupRoom(PosCatalogRepository.countActiveGroups(tenant))
            PosCatalogRepository.setGroupActive(tenant, id, !archived)
            PosActivity.write(
                tenant, actor, PosActivity.ModifierGroup, id.toString(), group.name, if (archived) ActivityActions.Archived else ActivityActions.Restored,
                "${if (archived) "Archivo" else "Restauro"} el grupo de modificadores ${group.name}.",
            )
        }
    }

    /** Marca un modificador como agotado o disponible. */
    fun setModifierAvailability(tenant: Connection, actor: Actor, modifierId: UUID, available: Boolean) {
        PosGuards.write(actor, "marcar un modificador", PosModule.CatalogAvailability, PosModule.CatalogManage)
        PosGuards.require(actor, PosModule.View)
        PosSql.transaction(tenant) {
            val modifier = PosCatalogRepository.modifier(tenant, modifierId) ?: throw notFound(tr("El modificador no existe."))
            if (modifier.available == available) return@transaction
            PosCatalogRepository.setModifierAvailable(tenant, modifierId, available)
            PosActivity.write(
                tenant, actor, PosActivity.Modifier, modifierId.toString(), modifier.name, AvailabilityAction,
                "${if (available) "Marco disponible" else "Marco agotado"} el modificador ${modifier.name}.",
                listOf(ActivityChange.of("available", "Disponibilidad", availabilityText(!available), availabilityText(available))),
            )
        }
    }

    /**
     * La regla de la venta: [modifierIds] (uno por unidad elegida, repetido si se elige dos veces) deben ser modificadores disponibles de los grupos activos
     * del producto, y cada grupo debe recibir al menos su minimo y como mucho su maximo. No escribe nada.
     */
    fun checkModifierSelection(tenant: Connection, actor: Actor, productId: UUID, modifierIds: List<UUID>) {
        PosGuards.require(actor, PosModule.View)
        val groups = PosCatalogRepository.groupsOfProduct(tenant, productId)
        val byModifier = groups.flatMap { group -> group.modifiers.filter { it.active }.map { it.id to group } }.toMap()
        val modifiers = groups.flatMap { it.modifiers }.associateBy { it.id }
        val perGroup = HashMap<UUID, Int>()
        modifierIds.forEach { modifierId ->
            val group = byModifier[modifierId] ?: throw PosValidationException(tr("Un modificador no es de este producto."))
            val modifier = modifiers.getValue(modifierId)
            if (!modifier.available) throw PosValidationException(tr("El modificador {0} esta agotado.", modifier.name))
            perGroup.merge(group.id, 1, Int::plus)
        }
        groups.forEach { group ->
            val chosen = perGroup[group.id] ?: 0
            if (chosen < group.minSelect) throw PosValidationException(tr("Elige al menos {0} de {1}.", group.minSelect, group.name))
            if (group.maxSelect != null && chosen > group.maxSelect) throw PosValidationException(tr("Elige como maximo {0} de {1}.", group.maxSelect, group.name))
        }
    }

    // ── Estacion de preparacion ──

    /** La estacion que prepara [productId]: la del producto y, si no tiene, la de su categoria. Sin estacion (o si esta apagada) no hay comanda. */
    fun resolvePrepStation(tenant: Connection, actor: Actor, productId: UUID): PosStationRef? {
        PosGuards.require(actor, PosModule.View)
        return PosCatalogRepository.stationOf(tenant, productId)
    }

    // ── Ayudas privadas ──

    private fun listings(tenant: Connection, products: List<PosProduct>, at: Instant): List<PosProductListing> {
        val settings = PosPricing.pricingSettings(tenant)
        val rateIds = products.flatMap { it.taxRateIds }.distinct()
        val rows = PosCatalogRepository.rates(tenant, rateIds).associateBy { it.id }
        val inForce = PosPricing.activeRates(tenant, rateIds, at).map { it.code }.toSet()
        return products.map { product ->
            val normal = product.taxRateIds.mapNotNull { rows[it]?.ref }
            PosProductListing(
                product,
                PosPricing.shownPrice(product.priceNet, normal, settings.pricesIncludeTax, settings.currency),
                PosPricing.shownPrice(product.priceNet, normal.filter { it.code in inForce }, settings.pricesIncludeTax, settings.currency),
            )
        }
    }

    private const val AvailabilityAction = "availability"

    private fun availabilityText(available: Boolean) = if (available) "Disponible" else "Agotado"

    private fun notFound(message: String) = PosValidationException(message)

    private fun name(text: String, max: Int): String {
        val clean = text.trim()
        if (clean.isEmpty() || clean.length > max) throw PosValidationException(tr("El nombre debe tener entre 1 y {0} caracteres.", max))
        return PosText.singleLine(clean)
    }

    private fun optional(text: String?, max: Int, message: String): String? {
        val clean = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (clean.length > max) throw PosValidationException(message)
        return PosText.singleLine(clean)
    }

    private fun color(text: String?): String? {
        val clean = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (clean !in UiLabelColor.all) throw PosValidationException(tr("El color no es valido."))
        return clean
    }

    private fun station(tenant: Connection, id: UUID?): UUID? {
        if (id != null && !PosCatalogRepository.stationExists(tenant, id)) throw PosValidationException(tr("La estacion de preparacion no existe."))
        return id
    }

    // Un precio tecleado, con los decimales de la moneda y dentro del tope.
    private fun typed(price: BigDecimal, currency: String): BigDecimal = try {
        Money.check(price, currency, max = MaxTyped)
    } catch (failure: MoneyException) {
        throw PosValidationException(failure.message.orEmpty())
    }

    // La diferencia tecleada de un modificador, a neto: con la tasa por defecto de la empresa (los modificadores no saben a que producto se venderan).
    private fun deltaNet(delta: BigDecimal, defaultRates: List<com.ideasdeveloper.bms.server.money.TaxRateRef>, settings: PosPricing.PricingSettings): BigDecimal {
        val checked = try {
            Money.check(delta, settings.currency, allowNegative = true, max = MaxTyped)
        } catch (failure: MoneyException) {
            throw PosValidationException(failure.message.orEmpty())
        }
        val net = PosPricing.netFromEntered(checked.abs(), defaultRates, settings.pricesIncludeTax)
        return if (checked.signum() < 0) net.negate() else net
    }

    private fun categoryValues(tenant: Connection, category: CategoryInput): Map<String, Any?> =
        mapOf("name" to category.name, "labelColor" to category.labelColor, "station" to category.prepStationId?.let { stationName(tenant, it) })

    private fun stationName(tenant: Connection, id: UUID): String? =
        tenant.prepareStatement("SELECT name FROM pos_prep_stations WHERE id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { if (it.next()) it.getString(1) else null }
        }

    // Los campos de un producto tal como se registran: nombres en lugar de ids.
    private fun productValues(tenant: Connection, product: PosProduct): Map<String, Any?> = mapOf(
        "name" to product.name,
        "shortName" to product.shortName,
        "description" to product.description,
        "sku" to product.sku,
        "category" to PosCatalogRepository.category(tenant, product.categoryId)?.name,
        "priceNet" to product.priceNet.stripTrailingZeros().toPlainString(),
        "openPrice" to product.openPrice,
        "station" to product.prepStationId?.let { stationName(tenant, it) },
        "taxes" to PosCatalogRepository.rates(tenant, product.taxRateIds).joinToString(", ") { it.ref.code },
        "modifierGroups" to PosCatalogRepository.groupNames(tenant, product.modifierGroupIds).let { names -> product.modifierGroupIds.mapNotNull { names[it] } }.joinToString(", "),
    )
}
