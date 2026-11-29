package com.ideasdeveloper.bms.modules.crm.leads

import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.activity.ActivityChanges
import java.sql.Connection
import java.util.UUID

/**
 * What the CRM itself builds for the company activity log and no extension uses: the rows of the lead history, the diffs of the lead and the
 * customer. It used to live in `CrmAudit` (crm.api); it is out of the published API so it can change without breaking an extension.
 */
object CrmAuditRules {
    fun customer(
        tenant: Connection, actor: ActivityActor, customerId: UUID, label: String, action: String, summary: String, changes: List<ActivityChange> = emptyList(),
    ) = CrmAudit.record(tenant, actor, CrmAudit.Customer, customerId.toString(), label, action, summary, changes)

    /**
     * The row that mirrors one history entry of a lead ([com.ideasdeveloper.bms.modules.crm.CrmRepository.addActivity]) when the caller gives no better one.
     * It is built from the KIND of the entry, never from a free body (it can carry what a customer wrote); only the staff
     * notes keep their first 500 characters.
     */
    fun fromHistory(kind: String, body: String, label: String): Triple<String, String, List<ActivityChange>> = when (kind) {
        "created" -> Triple(ActivityActions.Created, "Creo el lead $label.", emptyList())
        "stage" -> {
            val (from, to) = body.split(" -> ", limit = 2).let { it.first() to it.getOrElse(1) { "" } }
            Triple(ActivityActions.StatusChanged, "Movio el lead $label a la etapa $to.", listOf(ActivityChange("stage", "Etapa", from, to)))
        }
        "owner" -> Triple(ActivityActions.Assigned, "Cambio los asignados del lead $label.", listOf(ActivityChange("owners", "Asignados", null, body)))
        "note" -> Triple(ActivityActions.Commented, "Agrego una nota al lead $label.", listOf(ActivityChange("note", "Nota", null, ActivityChanges.cut(body, 500))))
        "interest" -> Triple(ActivityActions.Updated, "Cambio el interes del lead $label.", listOf(ActivityChange("interest", "Interes", null, ActivityChanges.cut(body, 200))))
        "web" -> Triple(ActivityActions.Updated, "Registro actividad del sitio web en el lead $label.", emptyList())
        else -> Triple(ActivityActions.Updated, "Actualizo el lead $label.", emptyList())
    }

    /** The change of a free-text field ([label]): "Mensaje (182 caracteres)" when new, "modificado (antes 40, ahora 182 caracteres)" when edited, "eliminado" when cleared. */
    fun textChange(field: String, label: String, before: String?, after: String?): ActivityChange? {
        val old = before.orEmpty()
        val new = after.orEmpty()
        if (old == new) return null
        return when {
            old.isBlank() && new.isBlank() -> null
            old.isBlank() -> ActivityChange(field, label, null, "Mensaje (${new.length} caracteres)")
            new.isBlank() -> ActivityChange(field, label, "Mensaje (${old.length} caracteres)", null)
            else -> ActivityChange(field, label, null, "modificado (antes ${old.length}, ahora ${new.length} caracteres)")
        }
    }

    private val FreeTextFields = listOf("message", "details")

    /** Like [ActivityChanges.diff] for lead fields: the free texts ([FreeTextFields]) only as their length, never their text. */
    fun leadDiff(before: Map<String, Any?>, after: Map<String, Any?>, labels: Map<String, String>): List<ActivityChange> {
        val rest = ActivityChanges.diff(before.filterKeys { it !in FreeTextFields }, after.filterKeys { it !in FreeTextFields }, labels.filterKeys { it !in FreeTextFields })
        val texts = FreeTextFields.mapNotNull { field -> labels[field]?.let { textChange(field, it, before[field] as? String, after[field] as? String) } }
        return (rest + texts).sortedBy { labels.keys.indexOf(it.field) }
    }

    /** A created lead's values for the log ([leadDiff] from nothing). */
    fun leadCreated(values: Map<String, Any?>, labels: Map<String, String>): List<ActivityChange> = leadDiff(emptyMap(), values, labels)

    /** Contact data of a customer as the log shows it. */
    fun customerValues(name: String, email: String, phone: String): Map<String, Any?> = mapOf("name" to name, "email" to email, "phone" to phone)

    /** Text of a list of ids/names as the log shows it. */
    fun list(values: Collection<Any?>): String = values.joinToString(", ") { it.toString() }
}
