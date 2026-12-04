package com.ideasdeveloper.bms.modules.crm.screens

import com.ideasdeveloper.bms.modules.crm.CrmScreens
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiButton
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiField
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiRequest
import com.ideasdeveloper.bms.ui.UiRow
import com.ideasdeveloper.bms.ui.UiText
import java.sql.Connection

/**
 * The default order of the columns of the Leads list for the company (Configuracion > General, "Orden de columnas de la lista"), stored in
 * crm_settings.list_columns as keys separated by commas. The CRM only declares this order: each user's own order, the fixed first column and
 * what is hidden on narrow screens are the Core's (UiGroupedTable.prefsId). The first column (the lead) is fixed and never part of it.
 */
object CrmListColumns {
    private const val SlotPrefix = "column"

    /** The stored keys, in order ("" = the CRM's own order). */
    fun load(tenant: Connection): List<String> = tenant.prepareStatement("SELECT list_columns FROM crm_settings WHERE id = 1").use { query ->
        query.executeQuery().use { rows -> if (rows.next()) split(rows.getString(1).orEmpty()) else emptyList() }
    }

    fun split(stored: String): List<String> = stored.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /** [specs] with the fixed one first, then the ones in [saved] order (unknown keys ignored), then the rest in their own order. */
    fun <T> order(specs: List<T>, saved: List<String>, keyOf: (T) -> String, fixed: (T) -> Boolean): List<T> {
        val rank = HashMap<String, Int>().also { ranks -> saved.forEachIndexed { index, key -> ranks.putIfAbsent(key, index) } }
        val (pinned, movable) = specs.partition(fixed)
        val (chosen, rest) = movable.partition { keyOf(it) in rank }
        return pinned + chosen.sortedBy { rank.getValue(keyOf(it)) } + rest
    }

    // ---- Settings card ----

    /** One dropdown per movable column, each with the column that takes that place now; the card saves the whole order. */
    fun card(context: CrmScreens.Context, submitted: Map<String, String>?): UiNode {
        val movable = CrmLeadTable.specs(context).filterNot { it.fixed }
        val current = order(movable, load(context.tenant), { it.key }, { false })
        val options = movable.map { it.label }
        val fields = movable.indices.map { index ->
            UiField("$SlotPrefix${index + 1}", tr("Columna {0}", index + 2), type = "dropdown", options = options, section = tr("De izquierda a derecha"))
        }
        val values = movable.indices.associate { index -> "$SlotPrefix${index + 1}" to (submitted?.get("$SlotPrefix${index + 1}") ?: current[index].label) }
        return UiCard(
            listOf(
                UiText(
                    tr("Orden en que se muestran las columnas de la lista de Leads. La primera, el nombre del lead, no se mueve. Cada usuario puede cambiarlo para si; en pantallas estrechas se ocultan primero las ultimas."),
                ),
                UiForm(
                    "listColumns", fields, values,
                    submit = UiButton(tr("Guardar orden"), UiRequest(CrmScreens.UiRoute + "/settings", params = mapOf("op" to "listColumns"), formId = "listColumns"), style = "secondary"),
                    minFieldWidth = 180,
                ),
                UiRow(
                    listOf(
                        UiButton(
                            tr("Restablecer el orden original"),
                            UiRequest(CrmScreens.UiRoute + "/settings", params = mapOf("op" to "listColumnsReset")), style = "secondary",
                        ),
                    ),
                ),
            ),
            title = tr("Orden de columnas de la lista"),
            collapsible = true,
            expanded = false,
        )
    }

    /** The keys the submitted dropdowns choose, in order: a column named twice counts once and an unknown or empty choice is skipped. */
    fun parse(context: CrmScreens.Context, values: Map<String, String>): List<String> {
        val movable = CrmLeadTable.specs(context).filterNot { it.fixed }
        val byLabel = movable.associateBy { it.label }
        val chosen = movable.indices.mapNotNull { index -> byLabel[values["$SlotPrefix${index + 1}"].orEmpty()]?.key }.distinct()
        // The ones left out keep the CRM's own order after the chosen ones, so the saved list is always complete.
        val complete = chosen + movable.map { it.key }.filter { it !in chosen }
        return if (complete == movable.map { it.key }) emptyList() else complete
    }

    fun save(tenant: Connection, keys: List<String>, actor: ActivityActor) = CrmAudit.atomically(tenant) {
        val before = load(tenant)
        tenant.prepareStatement(
            "INSERT INTO crm_settings (id, list_columns) VALUES (1, ?) ON CONFLICT (id) DO UPDATE SET list_columns = EXCLUDED.list_columns, updated_at = CURRENT_TIMESTAMP",
        ).use { it.setString(1, keys.joinToString(",")); it.executeUpdate() }
        CrmAudit.settingsChanged(
            tenant, actor, "Orden de columnas de la lista", "Cambio el orden de las columnas de la lista de Leads.",
            mapOf("columns" to before.joinToString(", ")), mapOf("columns" to keys.joinToString(", ")), mapOf("columns" to "Columnas"),
        )
    }
}
