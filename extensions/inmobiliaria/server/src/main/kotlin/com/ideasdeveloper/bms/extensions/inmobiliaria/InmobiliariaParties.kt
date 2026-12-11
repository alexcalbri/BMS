package com.ideasdeveloper.bms.extensions.inmobiliaria

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Types
import java.util.UUID

/**
 * Writing the parties of a deal. Saving a deal sends all its parties again, each row with the id of the party it edits ([PartyInput.partyId]): that party is
 * written over (the same row, so its translated note and its original stay together even when another one is removed or the order changes), a row without
 * id is a new party and a party no row names is removed. A note that changes loses its original; one that comes back as it was keeps it
 * (TRADUCCION_FASES_FINALES.md F-E).
 */
object InmobiliariaParties {
    /** Replaces the parties of the deal (already validated by the service), in the order given. */
    fun replace(tenant: Connection, dealId: UUID, parties: List<PartyInput>) = InmobiliariaSql.inTransaction(tenant) {
        val table = InmobiliariaTransaccionesStore.PartiesTable
        val ids = tenant.prepareStatement("SELECT id FROM $table WHERE deal_id = ? ORDER BY position, id FOR UPDATE").use { query ->
            query.setObject(1, dealId)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getObject(1, UUID::class.java)) } }
        }.toSet()
        // Only a party of THIS deal, and each one once: any other row (an id of another deal, a repeated one, none) is a new party.
        val seen = HashSet<UUID>()
        val kept = parties.withIndex().filter { (_, party) -> party.partyId in ids && seen.add(party.partyId!!) }
        val keptIndexes = kept.map { it.index }.toSet()
        val removed = ids - kept.mapNotNull { it.value.partyId }.toSet()
        if (removed.isNotEmpty()) {
            tenant.prepareStatement("DELETE FROM $table WHERE id = ANY(?)").use { delete ->
                delete.setArray(1, tenant.createArrayOf("uuid", removed.toTypedArray()))
                delete.executeUpdate()
            }
        }
        tenant.prepareStatement(
            "UPDATE $table SET role = ?, user_id = ?, customer_id = ?, name = ?, share_pct = ?, text_original = CASE WHEN notes = ? THEN text_original ELSE text_original - 'notes' END, " +
                "notes = ?, position = ? WHERE id = ? AND deal_id = ?",
        ).use { update ->
            kept.forEach { (index, party) ->
                update.setString(1, party.role.id)
                update.uuid(2, party.userId)
                update.uuid(3, party.customerId)
                update.setString(4, party.name)
                update.setBigDecimal(5, party.sharePct)
                update.setString(6, party.notes)
                update.setString(7, party.notes)
                update.setInt(8, index)
                update.setObject(9, party.partyId)
                update.setObject(10, dealId)
                update.addBatch()
            }
            update.executeBatch()
        }
        tenant.prepareStatement("INSERT INTO $table (id, deal_id, role, user_id, customer_id, name, share_pct, notes, position) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)").use { insert ->
            parties.withIndex().filter { it.index !in keptIndexes }.forEach { (index, party) ->
                insert.setObject(1, UUID.randomUUID())
                insert.setObject(2, dealId)
                insert.setString(3, party.role.id)
                insert.uuid(4, party.userId)
                insert.uuid(5, party.customerId)
                insert.setString(6, party.name)
                insert.setBigDecimal(7, party.sharePct)
                insert.setString(8, party.notes)
                insert.setInt(9, index)
                insert.addBatch()
            }
            insert.executeBatch()
        }
        tenant.prepareStatement("UPDATE ${InmobiliariaTransaccionesStore.DealsTable} SET updated_at = CURRENT_TIMESTAMP WHERE id = ?").use { touch ->
            touch.setObject(1, dealId)
            touch.executeUpdate()
        }
        Unit
    }

    private fun PreparedStatement.uuid(index: Int, value: UUID?) = if (value == null) setNull(index, Types.OTHER) else setObject(index, value)
}
