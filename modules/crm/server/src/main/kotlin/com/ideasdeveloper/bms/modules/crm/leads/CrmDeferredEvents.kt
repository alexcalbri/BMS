package com.ideasdeveloper.bms.modules.crm.leads

import com.ideasdeveloper.bms.modules.crm.CrmAttachments
import com.ideasdeveloper.bms.modules.crm.CrmOutbound
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.modules.crm.automation.CrmAutomationEvents
import com.ideasdeveloper.bms.modules.crm.people.CrmNotify
import com.ideasdeveloper.bms.server.notifications.ModuleNotifier
import com.ideasdeveloper.bms.server.outbound.OutboundOrigin
import java.sql.Connection
import java.time.Duration
import java.util.UUID
import org.slf4j.LoggerFactory

/**
 * The notices of a NEW lead made by the automatic save wait (crm_lead_deferred_events, CRM V027): the lead exists as soon as its required fields
 * are filled, but its "lead creado" automations, the notice to the external services, the email to who sees every lead and the "te asignaron" notice
 * go out when the user leaves the form (lead:autosaveDone) or [Delay] passes (job lead-deferred-events), once, with what the lead has then.
 * While the row exists, editing the lead announces nothing (see CrmLeadWrites.updateLead).
 */
object CrmDeferredEvents {
    val Delay: Duration = Duration.ofMinutes(2)
    private const val BatchSize = 20

    /** Called inside the transaction that creates the lead: it waits for [Delay] unless [flush] comes first. */
    fun defer(tenant: Connection, leadId: UUID, createdBy: UUID?) {
        tenant.prepareStatement(
            "INSERT INTO crm_lead_deferred_events (lead_id, due_at, created_by) VALUES (?, CURRENT_TIMESTAMP + make_interval(secs => ?), ?) ON CONFLICT (lead_id) DO NOTHING",
        ).use { insert ->
            insert.setObject(1, leadId)
            insert.setDouble(2, Delay.seconds.toDouble())
            insert.setObject(3, createdBy)
            insert.executeUpdate()
        }
    }

    fun pending(tenant: Connection, leadId: UUID): Boolean =
        tenant.prepareStatement("SELECT 1 FROM crm_lead_deferred_events WHERE lead_id = ?").use { query ->
            query.setObject(1, leadId)
            query.executeQuery().use { it.next() }
        }

    /**
     * Sends the waiting notices of [leadId]; false when there were none (already sent, or the lead was never deferred). The row is locked while the notices go
     * out and deleted in the same transaction, so a crash in between leaves it for the job to send.
     */
    fun flush(tenant: Connection, leadId: UUID, notifier: ModuleNotifier?): Boolean = CrmRepository.transaction(tenant) {
        val row = tenant.prepareStatement("SELECT created_by FROM crm_lead_deferred_events WHERE lead_id = ? FOR UPDATE").use { select ->
            select.setObject(1, leadId)
            select.executeQuery().use { rows -> if (rows.next()) Row(rows.getObject(1, UUID::class.java)) else null }
        } ?: return@transaction false
        announce(tenant, leadId, row.by, notifier)
        delete(tenant, leadId)
        true
    }

    /**
     * The job: the ones whose time came, a few at a time, each in its own transaction: the row is taken with SKIP LOCKED (another instance leaves it alone),
     * announced and deleted together. A restart in the middle rolls back and the row is still there the next minute; the notices of one lead failing never
     * stop the next ones.
     */
    fun flushDue(tenant: Connection, notifier: ModuleNotifier?): Int {
        var consumed = 0
        while (consumed < BatchSize) {
            val taken = CrmRepository.transaction(tenant) {
                val due = tenant.prepareStatement(
                    "SELECT lead_id, created_by FROM crm_lead_deferred_events WHERE due_at <= CURRENT_TIMESTAMP ORDER BY due_at LIMIT 1 FOR UPDATE SKIP LOCKED",
                ).use { select ->
                    select.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) to rows.getObject(2, UUID::class.java) else null }
                } ?: return@transaction false
                announce(tenant, due.first, due.second, notifier)
                delete(tenant, due.first)
                true
            }
            if (!taken) break
            consumed++
        }
        return consumed
    }

    private class Row(val by: UUID?)

    private val log = LoggerFactory.getLogger(CrmDeferredEvents::class.java)

    private fun delete(tenant: Connection, leadId: UUID) {
        tenant.prepareStatement("DELETE FROM crm_lead_deferred_events WHERE lead_id = ?").use { delete ->
            delete.setObject(1, leadId)
            delete.executeUpdate()
        }
    }

    /** One notice, best effort: a failure undoes only its own writes (savepoint) and the next notices still go out. */
    private fun step(tenant: Connection, name: String, block: () -> Unit) {
        val savepoint = tenant.setSavepoint()
        try {
            block()
            tenant.releaseSavepoint(savepoint)
        } catch (failure: Exception) {
            runCatching { tenant.rollback(savepoint) }
            log.warn("CRM: no se pudo anunciar un lead nuevo ({}): {}", name, failure.javaClass.simpleName)
        }
    }

    private fun announce(tenant: Connection, leadId: UUID, createdBy: UUID?, notifier: ModuleNotifier?) {
        // A lead deleted in the meantime has nothing to announce (the row goes with it by cascade, but a run can be in flight); an archived one left the pipeline.
        val lead = CrmRepository.lead(tenant, leadId)?.takeIf { it.archivedAt == null } ?: return
        step(tenant, "automatizaciones") { CrmAutomationEvents.leadCreated(tenant, leadId) }
        step(tenant, "avisos externos") {
            CrmOutbound.created(tenant, leadId, OutboundOrigin.User)
            CrmAttachments.forLead(tenant, leadId).values.flatten().forEach { file ->
                runCatching { UUID.fromString(file.id) }.getOrNull()?.let { CrmOutbound.file(tenant, leadId, CrmAttachments.Added(it, file.name, file.size)) }
            }
        }
        step(tenant, "correo de lead nuevo") { CrmNotify.newLead(tenant, leadId) }
        step(tenant, "asignados") { CrmNotify.assigned(tenant, notifier, leadId, lead.ownerUserIds, createdBy) }
    }
}
