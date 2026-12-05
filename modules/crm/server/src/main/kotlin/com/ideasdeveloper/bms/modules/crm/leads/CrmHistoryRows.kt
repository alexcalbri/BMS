package com.ideasdeveloper.bms.modules.crm.leads

import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import java.sql.Connection
import java.time.Duration
import java.util.UUID

/** The history rows (crm_activity) of a lead edited with the automatic save: one "Actualizado" row per window instead of one per saved field. */
internal object CrmHistoryRows {
    val Window: Duration = Duration.ofMinutes(10)

    /**
     * Puts [body] into the last history row of the lead when it is an "updated" row of the same user from the last [Window]: the row's body becomes
     * [CrmHistoryMerge.merge] of both, or the row is deleted when the changes cancel out. False when there is no such row (the caller adds a new one).
     */
    fun mergeInto(tenant: Connection, leadId: UUID, actor: CrmActor, body: String): Boolean {
        val last = tenant.prepareStatement(
            """
            SELECT id, body FROM crm_activity
            WHERE lead_id = ? AND kind = 'updated' AND user_id IS NOT DISTINCT FROM ? AND created_at > CURRENT_TIMESTAMP - make_interval(secs => ?)
              AND NOT EXISTS (SELECT 1 FROM crm_activity newer WHERE newer.lead_id = crm_activity.lead_id AND newer.created_at > crm_activity.created_at)
            """.trimIndent(),
        ).use { query ->
            query.setObject(1, leadId)
            query.setObject(2, actor.userId)
            query.setDouble(3, Window.seconds.toDouble())
            query.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) to rows.getString(2).orEmpty() else null }
        } ?: return false
        val merged = CrmHistoryMerge.merge(last.second, body)
        if (merged == null) {
            tenant.prepareStatement("DELETE FROM crm_activity WHERE id = ?").use { it.setObject(1, last.first); it.executeUpdate() }
        } else {
            tenant.prepareStatement("UPDATE crm_activity SET body = ? WHERE id = ?").use { update ->
                update.setString(1, merged.take(5000))
                update.setObject(2, last.first)
                update.executeUpdate()
            }
        }
        return true
    }
}
