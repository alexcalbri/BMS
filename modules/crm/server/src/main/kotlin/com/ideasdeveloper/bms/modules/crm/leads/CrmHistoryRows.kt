// Activity history of a lead: merging the changes of the autosave into the last row and the pure merge of the change lines.

package com.ideasdeveloper.bms.modules.crm.leads

import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import java.sql.Connection
import java.time.Duration
import java.util.UUID

// ── Last history row ──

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

// ── Merging change lines ──

/**
 * Joins the "updated" rows the history of a lead gets while it is edited with the automatic save (one row per saved field would flood it):
 * the body of each row is lines "Label: before -> after" (plus plain lines such as "Mensaje modificado"). Pure.
 */
object CrmHistoryMerge {
    private val change = Regex("^(.+?): (.*) -> (.*)$")

    private sealed interface Line {
        data class Changed(val label: String, val before: String, val after: String) : Line
        data class Plain(val text: String) : Line
    }

    private const val Arrow = " -> "

    // A line with more than one arrow after its label ("Notas: a -> b -> c") cannot be split into before and after (the arrow can be part of either value):
    // it is kept as it is, never merged.
    private fun parse(body: String): List<Line> = body.lines().filter { it.isNotBlank() }.map { line ->
        change.matchEntire(line)?.takeIf { (it.groupValues[2] + Arrow + it.groupValues[3]).split(Arrow).size == 2 }
            ?.let { Line.Changed(it.groupValues[1], it.groupValues[2], it.groupValues[3]) } ?: Line.Plain(line)
    }

    /**
     * The body that replaces [previous] once [latest] is saved: for each label the oldest "before" and the newest "after" (the order of first appearance);
     * a line whose value went back to the original disappears; a plain line is kept once. Null when nothing is left: the row is deleted.
     */
    fun merge(previous: String, latest: String): String? {
        val changed = LinkedHashMap<String, Line.Changed>()
        val plain = LinkedHashSet<String>()
        (parse(previous) + parse(latest)).forEach { line ->
            when (line) {
                is Line.Plain -> plain += line.text
                is Line.Changed -> changed[line.label] = changed[line.label]?.copy(after = line.after) ?: line
            }
        }
        val lines = changed.values.filter { it.before != it.after }.map { "${it.label}: ${it.before} -> ${it.after}" } + plain
        return lines.joinToString("\n").ifEmpty { null }
    }
}
