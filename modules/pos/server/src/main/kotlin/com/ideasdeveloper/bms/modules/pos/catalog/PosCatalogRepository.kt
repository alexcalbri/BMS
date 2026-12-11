// SQL del catalogo del Punto de venta: categorias, productos, variantes, grupos de modificadores y sus enlaces. Solo consultas; las reglas viven en PosCatalogService.

package com.ideasdeveloper.bms.modules.pos.catalog

import com.ideasdeveloper.bms.modules.pos.PosSql
import com.ideasdeveloper.bms.server.money.TaxRateRef
import java.math.BigDecimal
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.UUID

/** Una tasa de impuesto tal como la necesita el catalogo (con su interruptor). */
internal data class RateRow(val id: UUID, val ref: TaxRateRef, val active: Boolean, val isDefault: Boolean)

internal object PosCatalogRepository {
    private const val ProductColumns =
        "p.id, p.category_id, p.name, p.short_name, p.description, p.sku, p.price_net, p.open_price, p.prep_station_id, p.available, p.active, p.sort_order, p.image_backend, p.image_ref, p.image_size"

    // ── Categorias ──

    fun categories(tenant: Connection, includeArchived: Boolean): List<PosCategory> =
        tenant.prepareStatement(
            "SELECT id, name, label_color, prep_station_id, sort_order, active FROM pos_categories ${if (includeArchived) "" else "WHERE active"} ORDER BY sort_order, lower(name), id"
        ).use { query -> query.executeQuery().use { rows -> list(rows) { category(it) } } }

    fun category(tenant: Connection, id: UUID): PosCategory? =
        tenant.prepareStatement("SELECT id, name, label_color, prep_station_id, sort_order, active FROM pos_categories WHERE id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { rows -> if (rows.next()) category(rows) else null }
        }

    fun summary(tenant: Connection): PosCatalogSummary = PosCatalogSummary(
        products = count(tenant, "SELECT count(*) FROM pos_products WHERE active"),
        unavailable = count(tenant, "SELECT count(*) FROM pos_products WHERE active AND NOT available"),
        categories = count(tenant, "SELECT count(*) FROM pos_categories WHERE active"),
        modifierGroups = count(tenant, "SELECT count(*) FROM pos_modifier_groups WHERE active"),
    )

    fun countActiveCategories(tenant: Connection): Int = count(tenant, "SELECT count(*) FROM pos_categories WHERE active")

    fun nextCategoryOrder(tenant: Connection): Int = count(tenant, "SELECT coalesce(max(sort_order), 0) + 1 FROM pos_categories")

    fun insertCategory(tenant: Connection, input: CategoryInput, sortOrder: Int): UUID =
        tenant.prepareStatement("INSERT INTO pos_categories (name, label_color, prep_station_id, sort_order) VALUES (?, ?, ?, ?) RETURNING id").use { insert ->
            insert.setString(1, input.name)
            insert.setString(2, input.labelColor)
            insert.setObject(3, input.prepStationId)
            insert.setInt(4, sortOrder)
            insert.executeQuery().use { it.next(); it.getObject(1, UUID::class.java) }
        }

    fun updateCategory(tenant: Connection, id: UUID, input: CategoryInput) {
        tenant.prepareStatement("UPDATE pos_categories SET name = ?, label_color = ?, prep_station_id = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?").use { update ->
            update.setString(1, input.name)
            update.setString(2, input.labelColor)
            update.setObject(3, input.prepStationId)
            update.setObject(4, id)
            update.executeUpdate()
        }
    }

    fun setCategoryActive(tenant: Connection, id: UUID, active: Boolean) = setFlag(tenant, "pos_categories", "active", id, active)

    /** Deja las categorias activas y archivadas con orden 1..n segun [orderedIds]. */
    fun setCategoryOrder(tenant: Connection, orderedIds: List<UUID>) {
        tenant.prepareStatement("UPDATE pos_categories SET sort_order = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?").use { update ->
            orderedIds.forEachIndexed { index, id ->
                update.setInt(1, index + 1)
                update.setObject(2, id)
                update.addBatch()
            }
            update.executeBatch()
        }
    }

    // ── Estaciones y tasas (solo lectura para el catalogo) ──

    fun stationExists(tenant: Connection, id: UUID): Boolean = exists(tenant, "SELECT 1 FROM pos_prep_stations WHERE id = ?", id)

    /** La estacion que prepara [productId]: la del producto y, si no tiene, la de su categoria; solo si esta activa. */
    fun stationOf(tenant: Connection, productId: UUID): PosStationRef? =
        tenant.prepareStatement(
            "SELECT s.id, s.name FROM pos_products p JOIN pos_categories c ON c.id = p.category_id " +
                "JOIN pos_prep_stations s ON s.id = coalesce(p.prep_station_id, c.prep_station_id) WHERE p.id = ? AND s.active"
        ).use { query ->
            query.setObject(1, productId)
            query.executeQuery().use { rows -> if (rows.next()) PosStationRef(rows.getObject(1, UUID::class.java), rows.getString(2)) else null }
        }

    fun rates(tenant: Connection, ids: List<UUID>): List<RateRow> {
        if (ids.isEmpty()) return emptyList()
        return tenant.prepareStatement("SELECT id, code, name, percent, active, is_default FROM pos_tax_rates WHERE id = ANY(?) ORDER BY sort_order, code").use { query ->
            query.setArray(1, tenant.createArrayOf("uuid", ids.toTypedArray()))
            query.executeQuery().use { rows -> list(rows) { RateRow(it.getObject(1, UUID::class.java), TaxRateRef(it.getString(2), it.getString(3), it.getBigDecimal(4)), it.getBoolean(5), it.getBoolean(6)) } }
        }
    }

    /** La tasa por defecto de la empresa (con la que se convierten las diferencias de los modificadores). */
    fun defaultRates(tenant: Connection): List<TaxRateRef> =
        tenant.prepareStatement("SELECT code, name, percent FROM pos_tax_rates WHERE is_default").use { query ->
            query.executeQuery().use { rows -> list(rows) { TaxRateRef(it.getString(1), it.getString(2), it.getBigDecimal(3)) } }
        }

    // ── Productos ──

    fun products(tenant: Connection, filter: ProductFilter): List<PosProduct> {
        val (where, params) = productWhere(filter)
        val sql = "SELECT $ProductColumns FROM pos_products p JOIN pos_categories c ON c.id = p.category_id $where " +
            "ORDER BY c.sort_order, p.sort_order, lower(p.name), p.id LIMIT ? OFFSET ?"
        val rows = tenant.prepareStatement(sql).use { query ->
            bind(query, params + filter.limit + filter.offset)
            query.executeQuery().use { rs -> list(rs) { product(it) } }
        }
        return withLinks(tenant, rows)
    }

    /** Cuantos productos cumplen el filtro (sin pagina). */
    fun countProducts(tenant: Connection, filter: ProductFilter): Int {
        val (where, params) = productWhere(filter)
        return tenant.prepareStatement("SELECT count(*) FROM pos_products p $where").use { query ->
            bind(query, params)
            query.executeQuery().use { it.next(); it.getInt(1) }
        }
    }

    // La condicion y los parametros del filtro (la busqueda es un LIKE sobre nombre, nombre corto y SKU).
    private fun productWhere(filter: ProductFilter): Pair<String, List<Any?>> {
        val where = mutableListOf<String>()
        val params = mutableListOf<Any?>()
        if (!filter.includeArchived) where += "p.active"
        if (filter.onlyUnavailable) where += "NOT p.available"
        filter.categoryId?.let { where += "p.category_id = ?"; params += it }
        filter.search.trim().takeIf { it.isNotEmpty() }?.let { text ->
            val like = "%" + PosSql.escapeLike(text.lowercase()) + "%"
            where += "(lower(p.name) LIKE ? ESCAPE '\\' OR lower(coalesce(p.short_name, '')) LIKE ? ESCAPE '\\' OR lower(coalesce(p.sku, '')) LIKE ? ESCAPE '\\')"
            params += like; params += like; params += like
        }
        return (if (where.isEmpty()) "" else "WHERE " + where.joinToString(" AND ")) to params
    }

    fun product(tenant: Connection, id: UUID): PosProduct? {
        val row = tenant.prepareStatement("SELECT $ProductColumns FROM pos_products p WHERE p.id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { rows -> if (rows.next()) product(rows) else null }
        } ?: return null
        return withLinks(tenant, listOf(row)).single()
    }

    fun countActiveProducts(tenant: Connection): Int = count(tenant, "SELECT count(*) FROM pos_products WHERE active")

    fun countAllProducts(tenant: Connection): Int = count(tenant, "SELECT count(*) FROM pos_products")

    /** Bloquea la fila del producto hasta el fin de la transaccion; falso si no existe. */
    fun lockProduct(tenant: Connection, id: UUID): Boolean =
        tenant.prepareStatement("SELECT 1 FROM pos_products WHERE id = ? FOR UPDATE").use { query -> query.setObject(1, id); query.executeQuery().use { it.next() } }

    fun nextProductOrder(tenant: Connection, categoryId: UUID): Int =
        tenant.prepareStatement("SELECT coalesce(max(sort_order), 0) + 1 FROM pos_products WHERE category_id = ?").use { query ->
            query.setObject(1, categoryId)
            query.executeQuery().use { it.next(); it.getInt(1) }
        }

    /** Los datos de un producto sin sus enlaces: [priceNet] ya es neto. */
    class ProductRow(
        val categoryId: UUID, val name: String, val shortName: String?, val description: String, val sku: String?, val priceNet: BigDecimal,
        val openPrice: Boolean, val prepStationId: UUID?,
    )

    fun insertProduct(tenant: Connection, row: ProductRow, sortOrder: Int): UUID =
        tenant.prepareStatement(
            "INSERT INTO pos_products (category_id, name, short_name, description, sku, price_net, open_price, prep_station_id, sort_order) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id"
        ).use { insert ->
            bindProduct(insert, row)
            insert.setInt(9, sortOrder)
            insert.executeQuery().use { it.next(); it.getObject(1, UUID::class.java) }
        }

    fun updateProduct(tenant: Connection, id: UUID, row: ProductRow) {
        tenant.prepareStatement(
            "UPDATE pos_products SET category_id = ?, name = ?, short_name = ?, description = ?, sku = ?, price_net = ?, open_price = ?, prep_station_id = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?"
        ).use { update ->
            bindProduct(update, row)
            update.setObject(9, id)
            update.executeUpdate()
        }
    }

    fun setProductAvailable(tenant: Connection, id: UUID, available: Boolean) = setFlag(tenant, "pos_products", "available", id, available)

    fun setProductActive(tenant: Connection, id: UUID, active: Boolean) = setFlag(tenant, "pos_products", "active", id, active)

    fun setProductImage(tenant: Connection, id: UUID, backend: String?, ref: String?, size: Long?) {
        tenant.prepareStatement("UPDATE pos_products SET image_backend = ?, image_ref = ?, image_size = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?").use { update ->
            update.setString(1, backend)
            update.setString(2, ref)
            update.setObject(3, size)
            update.setObject(4, id)
            update.executeUpdate()
        }
    }

    fun replaceProductTaxes(tenant: Connection, productId: UUID, rateIds: List<UUID>) {
        tenant.prepareStatement("DELETE FROM pos_product_taxes WHERE product_id = ?").use { delete -> delete.setObject(1, productId); delete.executeUpdate() }
        tenant.prepareStatement("INSERT INTO pos_product_taxes (product_id, tax_rate_id) VALUES (?, ?)").use { insert ->
            rateIds.forEach { insert.setObject(1, productId); insert.setObject(2, it); insert.addBatch() }
            insert.executeBatch()
        }
    }

    fun replaceProductGroups(tenant: Connection, productId: UUID, groupIds: List<UUID>) {
        tenant.prepareStatement("DELETE FROM pos_product_modifier_groups WHERE product_id = ?").use { delete -> delete.setObject(1, productId); delete.executeUpdate() }
        tenant.prepareStatement("INSERT INTO pos_product_modifier_groups (product_id, group_id, sort_order) VALUES (?, ?, ?)").use { insert ->
            groupIds.forEachIndexed { index, id -> insert.setObject(1, productId); insert.setObject(2, id); insert.setInt(3, index); insert.addBatch() }
            insert.executeBatch()
        }
    }

    fun skuTaken(tenant: Connection, sku: String, exceptProduct: UUID?): Boolean =
        tenant.prepareStatement("SELECT 1 FROM pos_products WHERE lower(sku) = lower(?) AND (?::uuid IS NULL OR id <> ?::uuid)").use { query ->
            query.setString(1, sku)
            query.setObject(2, exceptProduct)
            query.setObject(3, exceptProduct)
            query.executeQuery().use { it.next() }
        }

    // ── Variantes ──

    fun variant(tenant: Connection, id: UUID): PosVariant? =
        tenant.prepareStatement("SELECT id, product_id, name, price_net, sort_order, active FROM pos_product_variants WHERE id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { rows -> if (rows.next()) variant(rows) else null }
        }

    fun countActiveVariants(tenant: Connection, productId: UUID): Int =
        tenant.prepareStatement("SELECT count(*) FROM pos_product_variants WHERE product_id = ? AND active").use { query ->
            query.setObject(1, productId)
            query.executeQuery().use { it.next(); it.getInt(1) }
        }

    fun insertVariant(tenant: Connection, productId: UUID, name: String, priceNet: BigDecimal): UUID =
        tenant.prepareStatement(
            "INSERT INTO pos_product_variants (product_id, name, price_net, sort_order) " +
                "VALUES (?, ?, ?, (SELECT coalesce(max(sort_order), 0) + 1 FROM pos_product_variants WHERE product_id = ?)) RETURNING id"
        ).use { insert ->
            insert.setObject(1, productId)
            insert.setString(2, name)
            insert.setBigDecimal(3, priceNet)
            insert.setObject(4, productId)
            insert.executeQuery().use { it.next(); it.getObject(1, UUID::class.java) }
        }

    fun updateVariant(tenant: Connection, id: UUID, name: String, priceNet: BigDecimal) {
        tenant.prepareStatement("UPDATE pos_product_variants SET name = ?, price_net = ? WHERE id = ?").use { update ->
            update.setString(1, name)
            update.setBigDecimal(2, priceNet)
            update.setObject(3, id)
            update.executeUpdate()
        }
    }

    fun setVariantActive(tenant: Connection, id: UUID, active: Boolean) = setFlag(tenant, "pos_product_variants", "active", id, active)

    // ── Grupos de modificadores ──

    /** Los grupos en su orden; con [limit] nulo trae todos y con [limit] trae esa pagina desde [offset]. */
    fun modifierGroups(tenant: Connection, includeArchived: Boolean, limit: Int? = null, offset: Int = 0): List<PosModifierGroup> {
        val page = if (limit == null) "" else " LIMIT $limit OFFSET ${offset.coerceAtLeast(0)}"
        val groups = tenant.prepareStatement(
            "SELECT id, name, min_select, max_select, sort_order, active FROM pos_modifier_groups ${if (includeArchived) "" else "WHERE active"} ORDER BY sort_order, lower(name), id$page"
        ).use { query -> query.executeQuery().use { rows -> list(rows) { group(it, emptyList()) } } }
        return withModifiers(tenant, groups)
    }

    /** Los nombres de los grupos [ids] en una sola consulta. */
    fun groupNames(tenant: Connection, ids: List<UUID>): Map<UUID, String> {
        if (ids.isEmpty()) return emptyMap()
        return tenant.prepareStatement("SELECT id, name FROM pos_modifier_groups WHERE id = ANY(?)").use { query ->
            query.setArray(1, tenant.createArrayOf("uuid", ids.toTypedArray()))
            query.executeQuery().use { rows -> list(rows) { it.getObject(1, UUID::class.java) to it.getString(2) }.toMap() }
        }
    }

    fun modifierGroup(tenant: Connection, id: UUID): PosModifierGroup? {
        val group = tenant.prepareStatement("SELECT id, name, min_select, max_select, sort_order, active FROM pos_modifier_groups WHERE id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { rows -> if (rows.next()) group(rows, emptyList()) else null }
        } ?: return null
        return withModifiers(tenant, listOf(group)).single()
    }

    /** Los grupos de [productId] (activos) con sus modificadores, en el orden del producto. */
    fun groupsOfProduct(tenant: Connection, productId: UUID): List<PosModifierGroup> {
        val groups = tenant.prepareStatement(
            "SELECT g.id, g.name, g.min_select, g.max_select, g.sort_order, g.active FROM pos_modifier_groups g " +
                "JOIN pos_product_modifier_groups pg ON pg.group_id = g.id WHERE pg.product_id = ? AND g.active ORDER BY pg.sort_order, lower(g.name), g.id"
        ).use { query ->
            query.setObject(1, productId)
            query.executeQuery().use { rows -> list(rows) { group(it, emptyList()) } }
        }
        return withModifiers(tenant, groups)
    }

    /** Cuantos grupos activos de [ids] existen. */
    fun countActiveGroups(tenant: Connection, ids: List<UUID>): Int {
        if (ids.isEmpty()) return 0
        return tenant.prepareStatement("SELECT count(*) FROM pos_modifier_groups WHERE active AND id = ANY(?)").use { query ->
            query.setArray(1, tenant.createArrayOf("uuid", ids.toTypedArray()))
            query.executeQuery().use { it.next(); it.getInt(1) }
        }
    }

    fun countActiveGroups(tenant: Connection): Int = count(tenant, "SELECT count(*) FROM pos_modifier_groups WHERE active")

    fun nextGroupOrder(tenant: Connection): Int = count(tenant, "SELECT coalesce(max(sort_order), 0) + 1 FROM pos_modifier_groups")

    fun insertGroup(tenant: Connection, name: String, minSelect: Int, maxSelect: Int?, sortOrder: Int): UUID =
        tenant.prepareStatement("INSERT INTO pos_modifier_groups (name, min_select, max_select, sort_order) VALUES (?, ?, ?, ?) RETURNING id").use { insert ->
            insert.setString(1, name)
            insert.setInt(2, minSelect)
            insert.setObject(3, maxSelect)
            insert.setInt(4, sortOrder)
            insert.executeQuery().use { it.next(); it.getObject(1, UUID::class.java) }
        }

    fun updateGroup(tenant: Connection, id: UUID, name: String, minSelect: Int, maxSelect: Int?) {
        tenant.prepareStatement("UPDATE pos_modifier_groups SET name = ?, min_select = ?, max_select = ? WHERE id = ?").use { update ->
            update.setString(1, name)
            update.setInt(2, minSelect)
            update.setObject(3, maxSelect)
            update.setObject(4, id)
            update.executeUpdate()
        }
    }

    fun setGroupActive(tenant: Connection, id: UUID, active: Boolean) = setFlag(tenant, "pos_modifier_groups", "active", id, active)

    fun modifier(tenant: Connection, id: UUID): PosModifier? =
        tenant.prepareStatement("SELECT id, group_id, name, price_delta_net, available, sort_order, active FROM pos_modifiers WHERE id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { rows -> if (rows.next()) modifier(rows) else null }
        }

    fun countActiveModifiers(tenant: Connection, groupId: UUID): Int =
        tenant.prepareStatement("SELECT count(*) FROM pos_modifiers WHERE group_id = ? AND active").use { query ->
            query.setObject(1, groupId)
            query.executeQuery().use { it.next(); it.getInt(1) }
        }

    fun insertModifier(tenant: Connection, groupId: UUID, name: String, deltaNet: BigDecimal, available: Boolean, sortOrder: Int) {
        tenant.prepareStatement("INSERT INTO pos_modifiers (group_id, name, price_delta_net, available, sort_order) VALUES (?, ?, ?, ?, ?)").use { insert ->
            insert.setObject(1, groupId)
            insert.setString(2, name)
            insert.setBigDecimal(3, deltaNet)
            insert.setBoolean(4, available)
            insert.setInt(5, sortOrder)
            insert.executeUpdate()
        }
    }

    fun updateModifier(tenant: Connection, id: UUID, name: String, deltaNet: BigDecimal, available: Boolean, sortOrder: Int) {
        tenant.prepareStatement("UPDATE pos_modifiers SET name = ?, price_delta_net = ?, available = ?, sort_order = ?, active = TRUE WHERE id = ?").use { update ->
            update.setString(1, name)
            update.setBigDecimal(2, deltaNet)
            update.setBoolean(3, available)
            update.setInt(4, sortOrder)
            update.setObject(5, id)
            update.executeUpdate()
        }
    }

    fun setModifierActive(tenant: Connection, id: UUID, active: Boolean) = setFlag(tenant, "pos_modifiers", "active", id, active)

    fun setModifierAvailable(tenant: Connection, id: UUID, available: Boolean) = setFlag(tenant, "pos_modifiers", "available", id, available)

    // ── Ayudas privadas ──

    private fun category(rows: ResultSet) = PosCategory(
        rows.getObject(1, UUID::class.java), rows.getString(2), rows.getString(3), rows.getObject(4, UUID::class.java), rows.getInt(5), rows.getBoolean(6),
    )

    private fun product(rows: ResultSet) = PosProduct(
        rows.getObject(1, UUID::class.java), rows.getObject(2, UUID::class.java), rows.getString(3), rows.getString(4), rows.getString(5), rows.getString(6),
        rows.getBigDecimal(7), rows.getBoolean(8), rows.getObject(9, UUID::class.java), rows.getBoolean(10), rows.getBoolean(11), rows.getInt(12),
        rows.getString(13), rows.getString(14), rows.getLong(15), emptyList(), emptyList(), emptyList(),
    )

    private fun variant(rows: ResultSet) = PosVariant(rows.getObject(1, UUID::class.java), rows.getObject(2, UUID::class.java), rows.getString(3), rows.getBigDecimal(4), rows.getInt(5), rows.getBoolean(6))

    private fun modifier(rows: ResultSet) = PosModifier(
        rows.getObject(1, UUID::class.java), rows.getObject(2, UUID::class.java), rows.getString(3), rows.getBigDecimal(4), rows.getBoolean(5), rows.getInt(6), rows.getBoolean(7),
    )

    private fun group(rows: ResultSet, modifiers: List<PosModifier>) = PosModifierGroup(
        rows.getObject(1, UUID::class.java), rows.getString(2), rows.getInt(3), rows.getObject(4)?.let { rows.getInt(4) }, rows.getInt(5), rows.getBoolean(6), modifiers,
    )

    private fun bindProduct(statement: PreparedStatement, row: ProductRow) {
        statement.setObject(1, row.categoryId)
        statement.setString(2, row.name)
        statement.setString(3, row.shortName)
        statement.setString(4, row.description)
        statement.setString(5, row.sku)
        statement.setBigDecimal(6, row.priceNet)
        statement.setBoolean(7, row.openPrice)
        statement.setObject(8, row.prepStationId)
    }

    // Variantes, tasas y grupos de varios productos con tres consultas (nunca una por producto).
    private fun withLinks(tenant: Connection, products: List<PosProduct>): List<PosProduct> {
        if (products.isEmpty()) return products
        val ids = tenant.createArrayOf("uuid", products.map { it.id }.toTypedArray())
        val variants = tenant.prepareStatement("SELECT id, product_id, name, price_net, sort_order, active FROM pos_product_variants WHERE product_id = ANY(?) ORDER BY sort_order, lower(name), id").use { query ->
            query.setArray(1, ids)
            query.executeQuery().use { rows -> list(rows) { variant(it) } }
        }.groupBy { it.productId }
        val taxes = pairs(tenant, "SELECT product_id, tax_rate_id FROM pos_product_taxes pt JOIN pos_tax_rates r ON r.id = pt.tax_rate_id WHERE product_id = ANY(?) ORDER BY r.sort_order, r.code", ids)
        val groups = pairs(tenant, "SELECT product_id, group_id FROM pos_product_modifier_groups WHERE product_id = ANY(?) ORDER BY sort_order, group_id", ids)
        return products.map { it.copy(taxRateIds = taxes[it.id].orEmpty(), modifierGroupIds = groups[it.id].orEmpty(), variants = variants[it.id].orEmpty()) }
    }

    private fun pairs(tenant: Connection, sql: String, ids: java.sql.Array): Map<UUID, List<UUID>> =
        tenant.prepareStatement(sql).use { query ->
            query.setArray(1, ids)
            query.executeQuery().use { rows -> list(rows) { it.getObject(1, UUID::class.java) to it.getObject(2, UUID::class.java) } }
        }.groupBy({ it.first }, { it.second })

    private fun withModifiers(tenant: Connection, groups: List<PosModifierGroup>): List<PosModifierGroup> {
        if (groups.isEmpty()) return groups
        val modifiers = tenant.prepareStatement(
            "SELECT id, group_id, name, price_delta_net, available, sort_order, active FROM pos_modifiers WHERE group_id = ANY(?) ORDER BY sort_order, lower(name), id"
        ).use { query ->
            query.setArray(1, tenant.createArrayOf("uuid", groups.map { it.id }.toTypedArray()))
            query.executeQuery().use { rows -> list(rows) { modifier(it) } }
        }.groupBy { it.groupId }
        return groups.map { it.copy(modifiers = modifiers[it.id].orEmpty()) }
    }

    private fun setFlag(tenant: Connection, table: String, column: String, id: UUID, value: Boolean) {
        require(table in Tables && column in Columns) { "Tabla o columna no valida" }
        tenant.prepareStatement("UPDATE $table SET $column = ? WHERE id = ?").use { update ->
            update.setBoolean(1, value)
            update.setObject(2, id)
            update.executeUpdate()
        }
    }

    private val Tables = setOf("pos_categories", "pos_products", "pos_product_variants", "pos_modifier_groups", "pos_modifiers")
    private val Columns = setOf("active", "available")

    private fun exists(tenant: Connection, sql: String, id: UUID): Boolean =
        tenant.prepareStatement(sql).use { query -> query.setObject(1, id); query.executeQuery().use { it.next() } }

    private fun count(tenant: Connection, sql: String): Int = tenant.createStatement().use { st -> st.executeQuery(sql).use { it.next(); it.getInt(1) } }

    private fun bind(statement: PreparedStatement, params: List<Any?>) {
        params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
    }

    private fun <T> list(rows: ResultSet, read: (ResultSet) -> T): List<T> = buildList { while (rows.next()) add(read(rows)) }
}
