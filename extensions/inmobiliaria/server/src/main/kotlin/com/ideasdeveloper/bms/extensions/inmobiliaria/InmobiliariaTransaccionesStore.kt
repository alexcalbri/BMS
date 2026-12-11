// Transacciones de venta de la extension Inmobiliaria: ajustes, etapas, transacciones y partes (todo el SQL de ese tema).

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
import com.ideasdeveloper.bms.extensions.inmobiliaria.InmobiliariaPropiedadesStore.PropertiesTable
import com.ideasdeveloper.bms.extensions.inmobiliaria.InmobiliariaPropiedadesStore.lockProperty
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

data class DealFilter(
    val stageId: UUID? = null,
    // Agente: es parte de la transaccion o agente del listado de la propiedad.
    val agentId: UUID? = null,
    val propertyId: UUID? = null,
    val buyerLeadId: UUID? = null,
    val openOnly: Boolean = false,
    val withEstimatedClose: Boolean = false,
)

data class DealPage(val total: Int, val items: List<Deal>)

/** Campos editables de una transaccion (el cambio de etapa va aparte). */
data class DealEdit(
    val buyerLeadId: UUID?,
    val buyerCustomerId: UUID?,
    val agreedPrice: BigDecimal?,
    val commissionPct: BigDecimal,
    val commissionAmount: BigDecimal?,
    val currency: String,
    val estimatedCloseOn: LocalDate?,
    val closedOn: LocalDate?,
    val comments: String,
) {
    companion object {
        fun of(deal: Deal) = DealEdit(
            deal.buyerLeadId, deal.buyerCustomerId, deal.agreedPrice, deal.commissionPct, deal.commissionAmount,
            deal.currency, deal.estimatedCloseOn, deal.closedOn, deal.comments,
        )
    }
}

data class PartyInput(
    val role: PartyRole,
    val userId: UUID? = null,
    val customerId: UUID? = null,
    val name: String = "",
    val sharePct: BigDecimal = BigDecimal.ZERO,
    val notes: String = "",
    // keepPartyId: parte actual cuyo cliente se conserva si el formulario no lo trae (fuera de la vista). partyId: parte actual que esta fila edita (nulo: nueva).
    val keepPartyId: UUID? = null, val partyId: UUID? = null,
)

/** Etapa que se guarda: con id es una existente (se renombra o cambia de resultado); sin id es nueva. */
data class StageInput(val id: UUID?, val name: String, val outcome: DealOutcome)

/**
 * El SQL de las transacciones de venta de la extension: ajustes, etapas, transacciones y sus partes, siempre con PreparedStatement
 * parametrizado sobre la [Connection] de la empresa. Los nombres de tabla son constantes de este archivo, nunca entrada del usuario.
 * No revisa permisos de las personas (eso lo hace [InmobiliariaService] con [InmobiliariaAccess]); la unica excepcion es
 * la visibilidad de las transacciones, que va en el SQL de las busquedas para que ninguna lista traiga filas ajenas.
 */
object InmobiliariaTransaccionesStore {
    const val SettingsTable = "ext_inmobiliaria__settings"
    const val StagesTable = "ext_inmobiliaria__deal_stages"
    const val DealsTable = "ext_inmobiliaria__deals"
    const val PartiesTable = "ext_inmobiliaria__deal_parties"

    /** Etapas de la plantilla (ERE ampliada) que se crean al activar la extension si la empresa no tiene ninguna. */
    val TemplateStages = listOf(
        StageInput(null, "Oferta", DealOutcome.Open),
        StageInput(null, "Esperando CNO", DealOutcome.Open),
        StageInput(null, "Due diligence", DealOutcome.Open),
        StageInput(null, "Cierre programado", DealOutcome.Open),
        StageInput(null, "Cerrada", DealOutcome.Won),
        StageInput(null, "Cancelada", DealOutcome.Lost),
    )

    private const val DealColumns =
        "d.id, d.property_id, d.buyer_lead_id, d.buyer_customer_id, d.stage_id, d.agreed_price, d.commission_pct, d.commission_amount, d.currency, " +
            "d.estimated_close_on, d.closed_on, d.comments, d.created_by, d.created_at, d.updated_at, " +
            "d.import_key, s.name AS stage_name, s.outcome AS stage_outcome, p.code AS property_code, p.title AS property_title, p.listing_agent_id AS property_agent"

    private const val DealFrom =
        "FROM $DealsTable d JOIN $PropertiesTable p ON p.id = d.property_id JOIN $StagesTable s ON s.id = d.stage_id"

    // Constante del bloqueo de la plantilla de etapas (pg_advisory_xact_lock).
    private const val SeedLock = 7_281_002L

    // ── Ajustes ──

    /** Los ajustes; sin fila (extension recien instalada) son los de por defecto. */
    fun loadSettings(tenant: Connection): Settings =
        tenant.prepareStatement("SELECT currency, default_commission_pct FROM $SettingsTable WHERE id = 1").use { query ->
            query.executeQuery().use { rows ->
                if (!rows.next()) Settings() else Settings(rows.getString(1).trim(), rows.getBigDecimal(2))
            }
        }

    fun saveSettings(tenant: Connection, settings: Settings) {
        tenant.prepareStatement(
            """
            INSERT INTO $SettingsTable (id, currency, default_commission_pct, updated_at) VALUES (1, ?, ?, CURRENT_TIMESTAMP)
            ON CONFLICT (id) DO UPDATE SET currency = EXCLUDED.currency, default_commission_pct = EXCLUDED.default_commission_pct, updated_at = CURRENT_TIMESTAMP
            """.trimIndent()
        ).use { upsert ->
            upsert.setString(1, settings.currency)
            upsert.setBigDecimal(2, settings.defaultCommissionPct)
            upsert.executeUpdate()
        }
    }

    /** La transaccion importada con esa clave de la fuente (con sus partes), sin filtrar por visibilidad, o nulo. */
    fun findDealByImportKey(tenant: Connection, importKey: String): Deal? {
        val deal = tenant.prepareStatement("SELECT $DealColumns $DealFrom WHERE d.import_key = ?").use { query ->
            query.setString(1, importKey)
            query.executeQuery().use { rows -> if (rows.next()) rows.deal() else null }
        }
        return deal?.let { withParties(tenant, listOf(it)).first() }
    }

    /** Bloquea la transaccion y su propiedad (en ese orden, siempre el mismo) hasta el final de la transaccion de base de datos. */
    fun lockDealAndProperty(tenant: Connection, dealId: UUID) {
        val propertyId = tenant.prepareStatement("SELECT property_id FROM $DealsTable WHERE id = ? FOR UPDATE").use { query ->
            query.setObject(1, dealId)
            query.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null }
        } ?: return
        lockProperty(tenant, propertyId)
    }
    // ── Etapas de las transacciones ──

    fun stages(tenant: Connection): List<DealStage> =
        tenant.prepareStatement("SELECT id, name, position, outcome FROM $StagesTable ORDER BY position, name").use { query ->
            query.executeQuery().use { rows ->
                buildList { while (rows.next()) add(DealStage(rows.getObject(1, UUID::class.java), rows.getString(2), rows.getInt(3), DealOutcome.fromId(rows.getString(4)) ?: DealOutcome.Open)) }
            }
        }

    private fun stageInUse(tenant: Connection, stageId: UUID): Boolean =
        tenant.prepareStatement("SELECT 1 FROM $DealsTable WHERE stage_id = ? LIMIT 1").use { query ->
            query.setObject(1, stageId)
            query.executeQuery().use { it.next() }
        }

    /**
     * Deja las etapas exactamente como [inputs] (en ese orden): las que traen id se actualizan, las nuevas se crean y las
     * que faltan se borran. No se puede borrar una etapa que tiene transacciones.
     */
    fun saveStages(tenant: Connection, inputs: List<StageInput>) = inTransaction(tenant) {
        val existing = stages(tenant).associateBy { it.id }
        val kept = inputs.mapNotNull { it.id }.toSet()
        existing.values.filter { it.id !in kept }.forEach { stage ->
            if (stageInUse(tenant, stage.id)) throw InmobiliariaException(tr("La etapa '{0}' tiene transacciones: muevelas a otra etapa antes de borrarla.", stage.name))
            tenant.prepareStatement("DELETE FROM $StagesTable WHERE id = ?").use { delete ->
                delete.setObject(1, stage.id)
                delete.executeUpdate()
            }
        }
        inputs.forEachIndexed { index, input ->
            if (input.id != null && input.id in existing) {
                val before = existing.getValue(input.id)
                if (before.outcome != input.outcome && stageInUse(tenant, before.id)) {
                    throw InmobiliariaException(tr("La etapa '{0}' tiene transacciones: no se puede cambiar su resultado.", before.name))
                }
                tenant.prepareStatement("UPDATE $StagesTable SET name = ?, position = ?, outcome = ? WHERE id = ?").use { update ->
                    update.setString(1, input.name)
                    update.setInt(2, index)
                    update.setString(3, input.outcome.id)
                    update.setObject(4, input.id)
                    update.executeUpdate()
                }
            } else {
                tenant.prepareStatement("INSERT INTO $StagesTable (id, name, position, outcome) VALUES (?, ?, ?, ?)").use { insert ->
                    insert.setObject(1, input.id ?: UUID.randomUUID())
                    insert.setString(2, input.name)
                    insert.setInt(3, index)
                    insert.setString(4, input.outcome.id)
                    insert.executeUpdate()
                }
            }
        }
    }

    /** Crea las etapas de la plantilla si la empresa no tiene ninguna; devuelve true si las creo. */
    fun seedTemplate(tenant: Connection): Boolean = inTransaction(tenant) {
        // Dos primeras transacciones a la vez no deben sembrar la plantilla dos veces.
        advisoryLock(tenant, SeedLock)
        if (stages(tenant).isNotEmpty()) return@inTransaction false
        saveStages(tenant, TemplateStages)
        true
    }

    // ── Transacciones ──

    private fun ResultSet.deal() = Deal(
        id = getObject("id", UUID::class.java),
        propertyId = getObject("property_id", UUID::class.java),
        buyerLeadId = uuidOrNull("buyer_lead_id"),
        buyerCustomerId = uuidOrNull("buyer_customer_id"),
        stageId = getObject("stage_id", UUID::class.java),
        agreedPrice = getBigDecimal("agreed_price"),
        commissionPct = getBigDecimal("commission_pct"),
        commissionAmount = getBigDecimal("commission_amount"),
        currency = getString("currency").trim(),
        estimatedCloseOn = dateOrNull("estimated_close_on"),
        closedOn = dateOrNull("closed_on"),
        comments = getString("comments"),
        createdBy = uuidOrNull("created_by"),
        createdAt = getTimestamp("created_at").toInstant(),
        updatedAt = getTimestamp("updated_at").toInstant(),
        stageName = getString("stage_name"),
        stageOutcome = DealOutcome.fromId(getString("stage_outcome")) ?: DealOutcome.Open,
        propertyCode = getString("property_code"),
        propertyTitle = getString("property_title"),
        propertyListingAgentId = uuidOrNull("property_agent"),
        importKey = getString("import_key"),
    )

    private fun withParties(tenant: Connection, deals: List<Deal>): List<Deal> {
        if (deals.isEmpty()) return deals
        val parties = partiesOf(tenant, deals.map { it.id }).groupBy { it.dealId }
        return deals.map { it.copy(parties = parties[it.id].orEmpty()) }
    }

    /** Una transaccion con sus partes, sin filtrar por visibilidad (el servicio la revisa con InmobiliariaAccess.canSeeDeal). */
    fun findDeal(tenant: Connection, id: UUID): Deal? {
        val deal = tenant.prepareStatement("SELECT $DealColumns $DealFrom WHERE d.id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { rows -> if (rows.next()) rows.deal() else null }
        }
        return deal?.let { withParties(tenant, listOf(it)).first() }
    }

    private fun partyOfUser(alias: String) = "EXISTS (SELECT 1 FROM $PartiesTable x WHERE x.deal_id = $alias.id AND x.user_id = ?)"

    // La visibilidad va en el SQL: quien no ve todo, ve las transacciones que creo, en las que es parte o cuya propiedad lista.
    private fun dealWhere(access: InmobiliariaAccess, filter: DealFilter): Pair<String, List<Any>> {
        val conditions = mutableListOf<String>()
        val params = mutableListOf<Any>()
        if (!access.seesAll) {
            val user = access.userId
            if (user == null) {
                conditions += "FALSE"
            } else {
                conditions += "(d.created_by = ? OR ${partyOfUser("d")} OR p.listing_agent_id = ?)"
                params += user
                params += user
                params += user
            }
        }
        filter.stageId?.let { conditions += "d.stage_id = ?"; params += it }
        filter.agentId?.let { conditions += "(${partyOfUser("d")} OR p.listing_agent_id = ?)"; params += it; params += it }
        filter.propertyId?.let { conditions += "d.property_id = ?"; params += it }
        filter.buyerLeadId?.let { conditions += "d.buyer_lead_id = ?"; params += it }
        if (filter.openOnly) conditions += "s.outcome = 'open'"
        if (filter.withEstimatedClose) conditions += "d.estimated_close_on IS NOT NULL"
        return (if (conditions.isEmpty()) "" else "WHERE " + conditions.joinToString(" AND ")) to params
    }

    /** Las transacciones que el usuario ve segun [access], abiertas primero y por fecha de cierre estimada, con sus partes. */
    fun listDeals(tenant: Connection, access: InmobiliariaAccess, filter: DealFilter, limit: Int, offset: Int): DealPage {
        val (where, params) = dealWhere(access, filter)
        val total = tenant.prepareStatement("SELECT count(*) $DealFrom $where").use { query ->
            query.bindAll(params)
            query.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
        }
        val items = tenant.prepareStatement(
            "SELECT $DealColumns $DealFrom $where ORDER BY (s.outcome = 'open') DESC, d.estimated_close_on ASC NULLS LAST, d.created_at DESC, d.id LIMIT ? OFFSET ?"
        ).use { query ->
            query.bindAll(params + limit.coerceIn(1, MaxPageSize) + offset.coerceAtLeast(0))
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.deal()) } }
        }
        return DealPage(total, withParties(tenant, items))
    }

    /**
     * Cierres estimados por mes de las transacciones abiertas que [access] ve ([agentId]: solo las de ese agente), sumados en SQL
     * sobre la misma condicion de visibilidad que [listDeals] y sin limite de filas. De menor a mayor mes.
     */
    fun closingsByMonth(tenant: Connection, access: InmobiliariaAccess, agentId: UUID?): List<ClosingMonth> {
        val (where, params) = dealWhere(access, DealFilter(agentId = agentId, openOnly = true, withEstimatedClose = true))
        return tenant.prepareStatement(
            """
            SELECT to_char(d.estimated_close_on, 'YYYY-MM') AS month, d.currency, count(*) AS total,
                COALESCE(sum(COALESCE(d.agreed_price, 0)), 0) AS total_price,
                COALESCE(sum(COALESCE(d.commission_amount, round(d.agreed_price * d.commission_pct / 100, 2))), 0) AS total_commission
            $DealFrom $where
            GROUP BY 1, 2 ORDER BY 1, 2
            """.trimIndent()
        ).use { query ->
            query.bindAll(params)
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(
                            ClosingMonth(
                                month = java.time.YearMonth.parse(rows.getString("month")),
                                currency = rows.getString("currency").trim(),
                                count = rows.getInt("total"),
                                totalPrice = rows.getBigDecimal("total_price"),
                                totalCommission = rows.getBigDecimal("total_commission"),
                            )
                        )
                    }
                }
            }
        }
    }

    fun createDeal(tenant: Connection, propertyId: UUID, stageId: UUID, edit: DealEdit, createdBy: UUID?, importKey: String? = null): UUID {
        val id = UUID.randomUUID()
        tenant.prepareStatement(
            """
            INSERT INTO $DealsTable (id, property_id, buyer_lead_id, buyer_customer_id, stage_id, agreed_price, commission_pct, commission_amount, currency,
                estimated_close_on, closed_on, comments, created_by, import_key)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { insert ->
            insert.setObject(1, id)
            insert.setObject(2, propertyId)
            insert.uuid(3, edit.buyerLeadId)
            insert.uuid(4, edit.buyerCustomerId)
            insert.setObject(5, stageId)
            insert.decimal(6, edit.agreedPrice)
            insert.setBigDecimal(7, edit.commissionPct)
            insert.decimal(8, edit.commissionAmount)
            insert.setString(9, edit.currency)
            insert.date(10, edit.estimatedCloseOn)
            insert.date(11, edit.closedOn)
            insert.setString(12, edit.comments)
            insert.uuid(13, createdBy)
            insert.setString(14, importKey)
            insert.executeUpdate()
        }
        return id
    }

    fun updateDeal(tenant: Connection, id: UUID, edit: DealEdit) {
        tenant.prepareStatement(
            """
            UPDATE $DealsTable SET buyer_lead_id = ?, buyer_customer_id = ?, agreed_price = ?, commission_pct = ?, commission_amount = ?, currency = ?,
                estimated_close_on = ?, closed_on = ?, comments = ?, updated_at = CURRENT_TIMESTAMP
            WHERE id = ?
            """.trimIndent()
        ).use { update ->
            update.uuid(1, edit.buyerLeadId)
            update.uuid(2, edit.buyerCustomerId)
            update.decimal(3, edit.agreedPrice)
            update.setBigDecimal(4, edit.commissionPct)
            update.decimal(5, edit.commissionAmount)
            update.setString(6, edit.currency)
            update.date(7, edit.estimatedCloseOn)
            update.date(8, edit.closedOn)
            update.setString(9, edit.comments)
            update.setObject(10, id)
            update.executeUpdate()
        }
    }

    /** Cambia la etapa; los efectos sobre la propiedad y el lead los aplica el servicio. */
    fun moveDeal(tenant: Connection, id: UUID, stageId: UUID) {
        tenant.prepareStatement("UPDATE $DealsTable SET stage_id = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?").use { update ->
            update.setObject(1, stageId)
            update.setObject(2, id)
            update.executeUpdate()
        }
    }

    fun setClosedOn(tenant: Connection, id: UUID, closedOn: LocalDate?) {
        tenant.prepareStatement("UPDATE $DealsTable SET closed_on = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?").use { update ->
            update.date(1, closedOn)
            update.setObject(2, id)
            update.executeUpdate()
        }
    }

    /** Transacciones abiertas de la propiedad, sin contar [excluding] (para decidir si la propiedad sigue en negociacion). */
    fun openDealCount(tenant: Connection, propertyId: UUID, excluding: UUID?): Int =
        tenant.prepareStatement(
            "SELECT count(*) FROM $DealsTable d JOIN $StagesTable s ON s.id = d.stage_id WHERE d.property_id = ? AND s.outcome = 'open' AND (CAST(? AS uuid) IS NULL OR d.id <> CAST(? AS uuid))"
        ).use { query ->
            query.setObject(1, propertyId)
            query.uuid(2, excluding)
            query.uuid(3, excluding)
            query.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
        }

    /** Transacciones ganadas de la propiedad, sin contar [excluding] (una propiedad solo tiene una venta cerrada). */
    fun wonDealCount(tenant: Connection, propertyId: UUID, excluding: UUID?): Int =
        tenant.prepareStatement(
            "SELECT count(*) FROM $DealsTable d JOIN $StagesTable s ON s.id = d.stage_id WHERE d.property_id = ? AND s.outcome = 'won' AND (CAST(? AS uuid) IS NULL OR d.id <> CAST(? AS uuid))"
        ).use { query ->
            query.setObject(1, propertyId)
            query.uuid(2, excluding)
            query.uuid(3, excluding)
            query.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
        }

    /** Transacciones abiertas y ganadas de la propiedad (sin contar [excluding]) en una sola consulta. */
    fun dealCounts(tenant: Connection, propertyId: UUID, excluding: UUID?): DealCounts =
        tenant.prepareStatement(
            "SELECT count(*) FILTER (WHERE s.outcome = 'open'), count(*) FILTER (WHERE s.outcome = 'won') FROM $DealsTable d JOIN $StagesTable s ON s.id = d.stage_id " +
                "WHERE d.property_id = ? AND (CAST(? AS uuid) IS NULL OR d.id <> CAST(? AS uuid))"
        ).use { query ->
            query.setObject(1, propertyId)
            query.uuid(2, excluding)
            query.uuid(3, excluding)
            query.executeQuery().use { rows -> rows.next(); DealCounts(open = rows.getInt(1), won = rows.getInt(2)) }
        }

    class DealCounts(val open: Int, val won: Int)

    // ── Partes ──

    fun partiesOf(tenant: Connection, dealIds: Collection<UUID>): List<DealParty> {
        if (dealIds.isEmpty()) return emptyList()
        val array = uuidArray(tenant, dealIds)
        try {
            return tenant.prepareStatement(
                "SELECT id, deal_id, role, user_id, customer_id, name, share_pct, notes FROM $PartiesTable WHERE deal_id = ANY(?) ORDER BY deal_id, position, id"
            ).use { query ->
                query.setArray(1, array)
                query.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) add(
                            DealParty(
                                rows.getObject(1, UUID::class.java), rows.getObject(2, UUID::class.java), PartyRole.fromId(rows.getString(3)) ?: PartyRole.Other,
                                rows.getObject(4, UUID::class.java), rows.getObject(5, UUID::class.java), rows.getString(6), rows.getBigDecimal(7), rows.getString(8),
                            )
                        )
                    }
                }
            }
        } finally {
            array.free()
        }
    }
}
