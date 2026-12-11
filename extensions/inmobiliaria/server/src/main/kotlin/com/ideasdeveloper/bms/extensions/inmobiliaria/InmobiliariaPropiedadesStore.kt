// Propiedades de la extension Inmobiliaria: inventario, codigos, enlaces e historial de precios (todo el SQL de ese tema).

package com.ideasdeveloper.bms.extensions.inmobiliaria

import com.ideasdeveloper.bms.server.i18n.tr
import java.math.BigDecimal
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Types
import java.time.LocalDate
import java.util.UUID
import com.ideasdeveloper.bms.extensions.inmobiliaria.InmobiliariaSql.MaxPageSize
import com.ideasdeveloper.bms.extensions.inmobiliaria.InmobiliariaSql.advisoryLock
import com.ideasdeveloper.bms.extensions.inmobiliaria.InmobiliariaSql.bindAll
import com.ideasdeveloper.bms.extensions.inmobiliaria.InmobiliariaSql.date
import com.ideasdeveloper.bms.extensions.inmobiliaria.InmobiliariaSql.dateOrNull
import com.ideasdeveloper.bms.extensions.inmobiliaria.InmobiliariaSql.decimal
import com.ideasdeveloper.bms.extensions.inmobiliaria.InmobiliariaSql.inTransaction
import com.ideasdeveloper.bms.extensions.inmobiliaria.InmobiliariaSql.int
import com.ideasdeveloper.bms.extensions.inmobiliaria.InmobiliariaSql.likePattern
import com.ideasdeveloper.bms.extensions.inmobiliaria.InmobiliariaSql.long
import com.ideasdeveloper.bms.extensions.inmobiliaria.InmobiliariaSql.uuid
import com.ideasdeveloper.bms.extensions.inmobiliaria.InmobiliariaSql.uuidArray
import com.ideasdeveloper.bms.extensions.inmobiliaria.InmobiliariaSql.uuidOrNull

/** Filtros de la busqueda de propiedades (todos opcionales; el inventario completo lo ve todo usuario con crm.view). */
data class PropertyFilter(
    // Texto en codigo, titulo, zona o desarrollo.
    val text: String = "",
    val zone: String = "",
    val kind: PropertyKind? = null,
    val status: PropertyStatus? = null,
    // Agente del listado.
    val agentId: UUID? = null,
    val minPrice: BigDecimal? = null,
    val maxPrice: BigDecimal? = null,
    // "Mis listados": propiedades de este usuario (agente del listado o quien las creo).
    val mineOf: UUID? = null,
)

data class PropertyPage(val total: Int, val items: List<Property>)

data class LinkInput(val label: String, val url: String)


/**
 * El SQL de las propiedades de la extension: inventario, codigos, enlaces e historial de precios, siempre con PreparedStatement
 * parametrizado sobre la [Connection] de la empresa. Los nombres de tabla son constantes de este archivo, nunca entrada del usuario.
 * No revisa permisos de las personas (eso lo hace [InmobiliariaService] con [InmobiliariaAccess]).
 */
object InmobiliariaPropiedadesStore {
    const val PropertiesTable = "ext_inmobiliaria__properties"
    const val LinksTable = "ext_inmobiliaria__property_links"
    const val PriceChangesTable = "ext_inmobiliaria__price_changes"

    private const val PropertyColumns =
        "id, code, title, kind, zone, development, status, listing_agent_id, owner_customer_id, lot_area_m2, built_area_m2, bedrooms, " +
            "bathrooms, price, previous_price, currency, description, notes, wordpress_listing_id, published_on, sold_on, created_by, created_at, updated_at, import_key"

    // ── Propiedades: leer y buscar ──

    private fun ResultSet.property() = Property(
        id = getObject("id", UUID::class.java),
        code = getString("code"),
        title = getString("title"),
        kind = PropertyKind.fromId(getString("kind")) ?: PropertyKind.Other,
        zone = getString("zone"),
        development = getString("development"),
        status = PropertyStatus.fromId(getString("status")) ?: PropertyStatus.Intake,
        listingAgentId = uuidOrNull("listing_agent_id"),
        ownerCustomerId = uuidOrNull("owner_customer_id"),
        lotAreaM2 = getBigDecimal("lot_area_m2"),
        builtAreaM2 = getBigDecimal("built_area_m2"),
        bedrooms = getInt("bedrooms").takeUnless { wasNull() },
        bathrooms = getBigDecimal("bathrooms"),
        price = getBigDecimal("price"),
        previousPrice = getBigDecimal("previous_price"),
        currency = getString("currency").trim(),
        description = getString("description"),
        notes = getString("notes"),
        wordpressListingId = getLong("wordpress_listing_id").takeUnless { wasNull() },
        publishedOn = dateOrNull("published_on"),
        soldOn = dateOrNull("sold_on"),
        createdBy = uuidOrNull("created_by"),
        createdAt = getTimestamp("created_at").toInstant(),
        updatedAt = getTimestamp("updated_at").toInstant(),
        importKey = getString("import_key"),
    )

    fun findProperty(tenant: Connection, id: UUID): Property? =
        tenant.prepareStatement("SELECT $PropertyColumns FROM $PropertiesTable WHERE id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { rows -> if (rows.next()) rows.property() else null }
        }

    /** La propiedad con ese codigo (sin distinguir mayusculas). */
    fun findPropertyByCode(tenant: Connection, code: String): Property? =
        tenant.prepareStatement("SELECT $PropertyColumns FROM $PropertiesTable WHERE lower(code) = lower(?)").use { query ->
            query.setString(1, code)
            query.executeQuery().use { rows -> if (rows.next()) rows.property() else null }
        }

    /** La propiedad importada con esa clave de la fuente, o nulo. */
    fun findPropertyByImportKey(tenant: Connection, importKey: String): Property? =
        tenant.prepareStatement("SELECT $PropertyColumns FROM $PropertiesTable WHERE import_key = ?").use { query ->
            query.setString(1, importKey)
            query.executeQuery().use { rows -> if (rows.next()) rows.property() else null }
        }

    /** Asigna la clave de la fuente a una propiedad que aun no tiene ninguna (`WHERE import_key IS NULL`); devuelve si la asigno. */
    fun setImportKey(tenant: Connection, id: UUID, importKey: String): Boolean =
        tenant.prepareStatement("UPDATE $PropertiesTable SET import_key = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ? AND import_key IS NULL").use { update ->
            update.setString(1, importKey)
            update.setObject(2, id)
            update.executeUpdate() > 0
        }

    fun findPropertyByWordPressListing(tenant: Connection, listingId: Long): Property? =
        tenant.prepareStatement("SELECT $PropertyColumns FROM $PropertiesTable WHERE wordpress_listing_id = ? ORDER BY created_at LIMIT 1").use { query ->
            query.setLong(1, listingId)
            query.executeQuery().use { rows -> if (rows.next()) rows.property() else null }
        }

    fun codeTaken(tenant: Connection, code: String, exceptId: UUID? = null): Boolean =
        tenant.prepareStatement("SELECT 1 FROM $PropertiesTable WHERE lower(code) = lower(?) AND (CAST(? AS uuid) IS NULL OR id <> CAST(? AS uuid))").use { query ->
            query.setString(1, code)
            query.uuid(2, exceptId)
            query.uuid(3, exceptId)
            query.executeQuery().use { it.next() }
        }

    /** Un codigo libre con la forma P-0001 (para las propiedades que se captan sin codigo). */
    fun nextCode(tenant: Connection): String = inTransaction(tenant) { reserveCodes(tenant).next() }

    /**
     * Reserva numeros de codigo (P-0001...) para varias propiedades con UN solo bloqueo y UN solo max(): el bloqueo y el numero mas alto
     * se toman al crearla, asi que debe crearse dentro de la transaccion que insertara las propiedades y fuera de un savepoint (si se
     * deshiciera el savepoint, el bloqueo se liberaria). Cada [CodeReservation.next] da el siguiente numero libre sin volver a leer
     * el maximo. Un fallo posterior deja huecos en la numeracion, nunca repetidos.
     */
    fun reserveCodes(tenant: Connection): CodeReservation {
        // El bloqueo dura hasta el final de la transaccion: dos captaciones a la vez no toman el mismo numero.
        advisoryLock(tenant, CodeLock)
        val highest = tenant.prepareStatement("SELECT COALESCE(max(CAST(substr(code, 3) AS BIGINT)), 0) FROM $PropertiesTable WHERE upper(code) ~ '^P-[0-9]{1,9}\$'").use { query ->
            query.executeQuery().use { rows -> rows.next(); rows.getLong(1) }
        }
        return CodeReservation(tenant, highest)
    }

    class CodeReservation internal constructor(private val tenant: Connection, private var last: Long) {
        /** El siguiente codigo libre. Un codigo escrito a mano (P-01 contra P-0001) no choca por numero pero si por texto: se salta. */
        fun next(): String {
            var code: String
            do {
                last++
                code = "P-" + last.toString().padStart(4, '0')
            } while (codeTaken(tenant, code))
            return code
        }
    }
    // Constante del bloqueo de los codigos de propiedad (pg_advisory_xact_lock).
    private const val CodeLock = 7_281_001L

    /** Bloquea la fila de la propiedad hasta el final de la transaccion (no falla si no existe: el llamador lo comprueba). */
    fun lockProperty(tenant: Connection, id: UUID) {
        tenant.prepareStatement("SELECT 1 FROM $PropertiesTable WHERE id = ? FOR UPDATE").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { it.next() }
        }
    }


    private fun <T> uniqueCode(code: String, block: () -> T): T = try {
        block()
    } catch (failure: SQLException) {
        if (failure.sqlState == "23505") {
            // El mensaje de PostgreSQL trae el nombre del indice que choco.
            val text = failure.message.orEmpty()
            if (text.contains("properties_wordpress_uq")) throw InmobiliariaException(tr("Ese listado del sitio web ya esta vinculado a otra propiedad."))
            if (text.contains("properties_code_uq")) throw InmobiliariaException(tr("Ya existe una propiedad con el codigo {0}.", code))
        }
        throw failure
    }

    /**
     * Crea la propiedad. [code] y [currency] ya vienen resueltos. Si hay [price] queda en el historial de precios (sin precio
     * anterior). Con estado En venta la fecha de publicacion es hoy si no se dio; con Vendida, la de venta es hoy.
     */
    fun createProperty(tenant: Connection, fields: PropertyFields, code: String, currency: String, price: BigDecimal?, status: PropertyStatus, createdBy: UUID?, importKey: String? = null): Property {
        val id = UUID.randomUUID()
        uniqueCode(code) {
            tenant.prepareStatement(
                """
                INSERT INTO $PropertiesTable (id, code, title, kind, zone, development, status, listing_agent_id, owner_customer_id, lot_area_m2,
                    built_area_m2, bedrooms, bathrooms, price, currency, description, notes, wordpress_listing_id, published_on, sold_on, created_by, import_key)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            ).use { insert ->
                insert.setObject(1, id)
                insert.setString(2, code)
                insert.setString(3, fields.title)
                insert.setString(4, fields.kind.id)
                insert.setString(5, fields.zone)
                insert.setString(6, fields.development)
                insert.setString(7, status.id)
                insert.uuid(8, fields.listingAgentId)
                insert.uuid(9, fields.ownerCustomerId)
                insert.decimal(10, fields.lotAreaM2)
                insert.decimal(11, fields.builtAreaM2)
                insert.int(12, fields.bedrooms)
                insert.decimal(13, fields.bathrooms)
                insert.decimal(14, price)
                insert.setString(15, currency)
                insert.setString(16, fields.description)
                insert.setString(17, fields.notes)
                insert.long(18, fields.wordpressListingId)
                insert.date(19, fields.publishedOn ?: if (status == PropertyStatus.ForSale) LocalDate.now() else null)
                insert.date(20, if (status == PropertyStatus.Sold) LocalDate.now() else null)
                insert.uuid(21, createdBy)
                insert.setString(22, importKey)
                insert.executeUpdate()
            }
        }
        if (price != null) recordPriceChange(tenant, id, null, price, createdBy, "Precio inicial")
        return requireNotNull(findProperty(tenant, id)) { "La propiedad recien creada no existe" }
    }

    /** Actualiza los campos descriptivos (no el precio ni el estado). [code] y [currency] ya vienen resueltos. */
    fun updateProperty(tenant: Connection, id: UUID, fields: PropertyFields, code: String, currency: String) {
        uniqueCode(code) {
            tenant.prepareStatement(
                """
                UPDATE $PropertiesTable SET code = ?, title = ?, kind = ?, zone = ?, development = ?, listing_agent_id = ?, owner_customer_id = ?,
                    lot_area_m2 = ?, built_area_m2 = ?, bedrooms = ?, bathrooms = ?, currency = ?, description = ?, notes = ?,
                    wordpress_listing_id = ?, published_on = COALESCE(?, published_on), updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """.trimIndent()
            ).use { update ->
                update.setString(1, code)
                update.setString(2, fields.title)
                update.setString(3, fields.kind.id)
                update.setString(4, fields.zone)
                update.setString(5, fields.development)
                update.uuid(6, fields.listingAgentId)
                update.uuid(7, fields.ownerCustomerId)
                update.decimal(8, fields.lotAreaM2)
                update.decimal(9, fields.builtAreaM2)
                update.int(10, fields.bedrooms)
                update.decimal(11, fields.bathrooms)
                update.setString(12, currency)
                update.setString(13, fields.description)
                update.setString(14, fields.notes)
                update.long(15, fields.wordpressListingId)
                update.date(16, fields.publishedOn)
                update.setObject(17, id)
                update.executeUpdate()
            }
        }
    }

    private fun recordPriceChange(tenant: Connection, propertyId: UUID, oldPrice: BigDecimal?, newPrice: BigDecimal?, changedBy: UUID?, note: String) {
        tenant.prepareStatement("INSERT INTO $PriceChangesTable (id, property_id, old_price, new_price, changed_by, note) VALUES (?, ?, ?, ?, ?, ?)").use { insert ->
            insert.setObject(1, UUID.randomUUID())
            insert.setObject(2, propertyId)
            insert.decimal(3, oldPrice)
            insert.decimal(4, newPrice)
            insert.uuid(5, changedBy)
            insert.setString(6, note.take(500))
            insert.executeUpdate()
        }
    }

    /**
     * Cambia el precio: guarda el anterior en previous_price (de ahi sale "Rebajada") y deja una fila en el historial.
     * Devuelve false si el precio es el mismo (no cambia nada).
     */
    fun changePrice(tenant: Connection, id: UUID, newPrice: BigDecimal, changedBy: UUID?, note: String): Boolean = inTransaction(tenant) {
        val old = tenant.prepareStatement("SELECT price FROM $PropertiesTable WHERE id = ? FOR UPDATE").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { rows ->
                if (!rows.next()) throw InmobiliariaException(tr("La propiedad ya no existe."))
                rows.getBigDecimal(1)
            }
        }
        if (old != null && old.compareTo(newPrice) == 0) return@inTransaction false
        tenant.prepareStatement("UPDATE $PropertiesTable SET price = ?, previous_price = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?").use { update ->
            update.setBigDecimal(1, newPrice)
            update.decimal(2, old)
            update.setObject(3, id)
            update.executeUpdate()
        }
        recordPriceChange(tenant, id, old, newPrice, changedBy, note)
        true
    }

    /**
     * Cambia el estado. Vendida guarda la fecha de venta ([soldOn] o hoy); cualquier otro estado la borra. Pasar a En venta
     * fija la fecha de publicacion si aun no tenia.
     */
    fun changeStatus(tenant: Connection, id: UUID, status: PropertyStatus, soldOn: LocalDate? = null) {
        tenant.prepareStatement(
            "UPDATE $PropertiesTable SET status = ?, sold_on = ?, published_on = COALESCE(published_on, ?), updated_at = CURRENT_TIMESTAMP WHERE id = ?"
        ).use { update ->
            update.setString(1, status.id)
            update.date(2, if (status == PropertyStatus.Sold) soldOn ?: LocalDate.now() else null)
            update.date(3, if (status == PropertyStatus.ForSale) LocalDate.now() else null)
            update.setObject(4, id)
            update.executeUpdate()
        }
    }

    private fun propertyWhere(filter: PropertyFilter): Pair<String, List<Any>> {
        val conditions = mutableListOf<String>()
        val params = mutableListOf<Any>()
        if (filter.text.isNotBlank()) {
            val pattern = likePattern(filter.text)
            conditions += "(code ILIKE ? ESCAPE '\\' OR title ILIKE ? ESCAPE '\\' OR zone ILIKE ? ESCAPE '\\' OR development ILIKE ? ESCAPE '\\')"
            repeat(4) { params += pattern }
        }
        if (filter.zone.isNotBlank()) {
            conditions += "zone ILIKE ? ESCAPE '\\'"
            params += likePattern(filter.zone)
        }
        filter.kind?.let { conditions += "kind = ?"; params += it.id }
        filter.status?.let { conditions += "status = ?"; params += it.id }
        filter.agentId?.let { conditions += "listing_agent_id = ?"; params += it }
        filter.minPrice?.let { conditions += "price >= ?"; params += it }
        filter.maxPrice?.let { conditions += "price <= ?"; params += it }
        filter.mineOf?.let { conditions += "(listing_agent_id = ? OR created_by = ?)"; params += it; params += it }
        return (if (conditions.isEmpty()) "" else "WHERE " + conditions.joinToString(" AND ")) to params
    }

    /** Busca propiedades con los filtros dados, de la mas reciente a la mas antigua; [limit] se acota a 1..[MaxPageSize]. */
    fun searchProperties(tenant: Connection, filter: PropertyFilter, limit: Int, offset: Int): PropertyPage {
        val (where, params) = propertyWhere(filter)
        val total = tenant.prepareStatement("SELECT count(*) FROM $PropertiesTable $where").use { query ->
            query.bindAll(params)
            query.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
        }
        val items = tenant.prepareStatement("SELECT $PropertyColumns FROM $PropertiesTable $where ORDER BY updated_at DESC, code, id LIMIT ? OFFSET ?").use { query ->
            query.bindAll(params + limit.coerceIn(1, MaxPageSize) + offset.coerceAtLeast(0))
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.property()) } }
        }
        return PropertyPage(total, items)
    }

    /** Zonas que ya usan las propiedades, para el filtro de la pantalla. */
    fun zones(tenant: Connection): List<String> =
        tenant.prepareStatement("SELECT DISTINCT zone FROM $PropertiesTable WHERE zone <> '' ORDER BY zone").use { query ->
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }

    // ── Enlaces e historial de precios ──

    fun links(tenant: Connection, propertyId: UUID): List<PropertyLink> =
        tenant.prepareStatement("SELECT id, property_id, label, url, position FROM $LinksTable WHERE property_id = ? ORDER BY position, label").use { query ->
            query.setObject(1, propertyId)
            query.executeQuery().use { rows ->
                buildList { while (rows.next()) add(PropertyLink(rows.getObject(1, UUID::class.java), rows.getObject(2, UUID::class.java), rows.getString(3), rows.getString(4), rows.getInt(5))) }
            }
        }

    /** Reemplaza la lista de enlaces de la propiedad (ya validados por el servicio), en el orden dado. */
    fun replaceLinks(tenant: Connection, propertyId: UUID, links: List<LinkInput>) = inTransaction(tenant) {
        tenant.prepareStatement("DELETE FROM $LinksTable WHERE property_id = ?").use { delete ->
            delete.setObject(1, propertyId)
            delete.executeUpdate()
        }
        tenant.prepareStatement("INSERT INTO $LinksTable (id, property_id, label, url, position) VALUES (?, ?, ?, ?, ?)").use { insert ->
            links.forEachIndexed { index, link ->
                insert.setObject(1, UUID.randomUUID())
                insert.setObject(2, propertyId)
                insert.setString(3, link.label)
                insert.setString(4, link.url)
                insert.setInt(5, index)
                insert.addBatch()
            }
            insert.executeBatch()
        }
        tenant.prepareStatement("UPDATE $PropertiesTable SET updated_at = CURRENT_TIMESTAMP WHERE id = ?").use { touch ->
            touch.setObject(1, propertyId)
            touch.executeUpdate()
        }
        Unit
    }

    /** Historial de precios, del cambio mas reciente al mas antiguo. */
    fun priceChanges(tenant: Connection, propertyId: UUID, limit: Int = 50): List<PriceChange> =
        tenant.prepareStatement("SELECT id, property_id, old_price, new_price, changed_by, changed_at, note FROM $PriceChangesTable WHERE property_id = ? ORDER BY changed_at DESC LIMIT ?").use { query ->
            query.setObject(1, propertyId)
            query.setInt(2, limit.coerceIn(1, MaxPageSize))
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(
                        PriceChange(
                            rows.getObject(1, UUID::class.java), rows.getObject(2, UUID::class.java), rows.getBigDecimal(3), rows.getBigDecimal(4),
                            rows.getObject(5, UUID::class.java), rows.getTimestamp(6).toInstant(), rows.getString(7),
                        )
                    )
                }
            }
        }
}
