package com.ideasdeveloper.bms.modules.crm.leads

import com.ideasdeveloper.bms.modules.crm.CrmInbox
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.modules.crm.CrmRepository.acceptCustomer
import com.ideasdeveloper.bms.modules.crm.CrmRepository.customerInScope
import com.ideasdeveloper.bms.modules.crm.CrmRepository.customerSearchRestricted
import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmScope
import com.ideasdeveloper.bms.modules.crm.people.CrmGenericEmail
import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.modules.CustomerSql
import java.sql.Connection
import java.util.UUID

/**
 * A lead created by the automatic save exists as soon as its name and email are there, before the user types the phone or picks a customer from the
 * suggestions: while it still waits to announce itself ([CrmDeferredEvents.pending]) a later edit that brings a customer already known (a chosen
 * `customerId`, or an email or phone of an existing one) moves the lead to that customer, and the customer born with the lead is removed when nothing
 * else uses it. The customer a lead shares with an earlier history is never overwritten while the lead is deferred ([sharedCustomer]).
 */
internal object CrmLeadRelink {
    /**
     * The customer [lead] should move to, or null: the [chosen] one when it is valid and in the user's scope, otherwise (only while the lead still
     * holds the customer that was born with it) the one that has the typed [email] or [phone]. Never the customer it already has.
     */
    fun target(tenant: Connection, lead: CrmLead, scope: CrmScope, chosen: UUID?, email: String, phone: String): UUID? {
        fun allowed(id: UUID) = acceptCustomer(customerSearchRestricted(scope)) { customerInScope(tenant, scope, id) }
        chosen?.takeIf { it != lead.customerId && active(tenant, it) && allowed(it) }?.let { return it }
        if (sharedCustomer(tenant, lead)) return null
        return CrmRepository.matchCustomer(tenant, CrmGenericEmail.real(email), phone)?.takeIf { it != lead.customerId && allowed(it) }
    }

    /**
     * Whether the customer of [lead] is somebody else's too: it existed before the lead (it was created earlier than the lead, which an alta does in one
     * transaction) or it has another lead. Its data is only completed, never replaced, by what is typed in a deferred lead.
     */
    fun sharedCustomer(tenant: Connection, lead: CrmLead): Boolean =
        tenant.prepareStatement(
            """
            SELECT 1 FROM customers c WHERE c.id = ? AND (
                c.created_at < (SELECT created_at FROM crm_leads WHERE id = ?)
                OR EXISTS (SELECT 1 FROM crm_leads o WHERE o.customer_id = c.id AND o.id <> ?)
            )
            """.trimIndent(),
        ).use { query ->
            query.setObject(1, lead.customerId)
            query.setObject(2, lead.id)
            query.setObject(3, lead.id)
            query.executeQuery().use { it.next() }
        }

    /**
     * Moves [lead] to [target] (inside the caller's transaction: the autosave edit holds the lead row), completes the target's missing phone or email with what was typed (an email or phone it has is kept) and removes
     * the customer the lead had when it is left without any use. Returns whether that customer was removed.
     */
    fun relink(tenant: Connection, lead: CrmLead, target: UUID, email: String, phone: String, actor: CrmActor): Boolean {
        val old = lead.customerId
        val generic = lead.email.takeIf { CrmGenericEmail.isGeneric(it) }.orEmpty()
        check(!tenant.autoCommit) { "CrmLeadRelink.relink runs inside the transaction of the edit" }
        tenant.prepareStatement("UPDATE crm_leads SET customer_id = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?").use { update ->
            update.setObject(1, target)
            update.setObject(2, lead.id)
            update.executeUpdate()
        }
        val removed = removeIfUnused(tenant, old, lead, actor)
        // The generic address the old customer had (freed when it was removed) goes to the target when it has no email at all.
        val fill = CrmGenericEmail.real(email).ifEmpty { generic.takeIf { removed }.orEmpty() }
        CrmInbox.fillMissingContact(tenant, target, fill, phone.trim(), actor.activity)
        if (CrmGenericEmail.isGeneric(fill)) CrmGenericEmail.markUnverified(tenant, target)
        val name = customerName(tenant, target)
        CrmRepository.addActivity(tenant, lead.id, "updated", "Cliente: $name (enlazado a un cliente existente).", actor)
        return removed
    }

    private fun active(tenant: Connection, id: UUID): Boolean =
        tenant.prepareStatement("SELECT 1 FROM customers WHERE id = ? AND status <> 'archived' AND ${CustomerSql.Visible}").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { it.next() }
        }

    private fun customerName(tenant: Connection, id: UUID): String =
        tenant.prepareStatement("SELECT display_name FROM customers WHERE id = ?").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1).orEmpty() else "" }
        }

    /**
     * Deletes [customerId] when it was born with [lead] (created in the same transaction, not before) and nothing refers to it: no lead, and no row in any table
     * with a foreign key to customers (identities, history, other modules). A customer that cannot be proven unused, or that the database refuses to delete, stays:
     * an extra customer is harmless, a deleted one that somebody uses is not.
     */
    private fun removeIfUnused(tenant: Connection, customerId: UUID, lead: CrmLead, actor: CrmActor): Boolean {
        val bornWithLead = tenant.prepareStatement(
            "SELECT 1 FROM customers c WHERE c.id = ? AND c.created_at >= (SELECT created_at FROM crm_leads WHERE id = ?)",
        ).use { query ->
            query.setObject(1, customerId)
            query.setObject(2, lead.id)
            query.executeQuery().use { it.next() }
        }
        if (!bornWithLead || referenced(tenant, customerId)) return false
        val name = customerName(tenant, customerId)
        val savepoint = tenant.setSavepoint()
        return try {
            val deleted = tenant.prepareStatement("DELETE FROM customers WHERE id = ?").use { delete ->
                delete.setObject(1, customerId)
                delete.executeUpdate() > 0
            }
            if (deleted) {
                CrmAuditRules.customer(
                    tenant, actor.activity, customerId, name, ActivityActions.Deleted, "Elimino el cliente $name: se creo con un lead que se enlazo a un cliente existente.",
                )
            }
            deleted
        } catch (failure: java.sql.SQLException) {
            tenant.rollback(savepoint)
            false
        }
    }

    /** Whether any lead or any row of a table with a foreign key to customers points at [customerId]. */
    private fun referenced(tenant: Connection, customerId: UUID): Boolean {
        val columns = tenant.prepareStatement(
            """
            SELECT c.conrelid::regclass::text, a.attname FROM pg_constraint c
            JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = c.conkey[1]
            WHERE c.contype = 'f' AND c.confrelid = 'customers'::regclass
            """.trimIndent(),
        ).use { query -> query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1) to rows.getString(2)) } } }
        return columns.any { (table, column) ->
            tenant.prepareStatement("SELECT 1 FROM $table WHERE \"$column\" = ? LIMIT 1").use { query ->
                query.setObject(1, customerId)
                query.executeQuery().use { it.next() }
            }
        }
    }
}
