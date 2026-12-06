package com.ideasdeveloper.bms.modules.mantenimiento

import com.ideasdeveloper.bms.modules.mantenimiento.api.MantenimientoModule
import com.ideasdeveloper.bms.server.texts.RecordTextSpec
import com.ideasdeveloper.bms.server.texts.RecordValues

/**
 * The free text of Mantenimiento in the common mechanism of the Core (TRADUCCION_FASES_FINALES.md F-E): the notes of an asset, the description of a plan, the
 * description, resolution and reason of rejection of an order, and the notes of an order. The names, locations, titles, checklists, who requests or quotes and the
 * activity are never translated. The job `text-intake` runs [all]. What is hidden from the translator before a text goes out are the names of the property, the
 * asset and the people involved, and the titles (one query for the whole batch).
 */
object MantenimientoTextSpecs {
    // The orders of the asset `a` with a value in [column], RecordValues.Cut at most.
    private fun assetOrders(column: String) = "ARRAY(SELECT o.$column FROM mantenimiento_orders o WHERE o.asset_id = a.id AND o.$column <> '' LIMIT ${RecordValues.Cut})"

    val Asset: RecordTextSpec = RecordTextSpec(
        moduleId = MantenimientoModule.id, entity = "asset", table = "mantenimiento_assets", columns = listOf("notes"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                // An asset has no person of its own: the people of its orders (who asked, quoted, did them) are the ones its notes may name. Each list reads
                // RecordValues.Cut orders at most (never all the orders of the asset): with more the asset is never sent (RecordValues.complete).
                "SELECT a.id, ${assetOrders("requested_by_name")}, ${assetOrders("quoted_by")}, " +
                    "ARRAY(SELECT u.display_name FROM mantenimiento_orders o JOIN application_users u ON u.id = o.assignee_id WHERE o.asset_id = a.id LIMIT ${RecordValues.Cut}), " +
                    "a.name, a.location, p.name FROM mantenimiento_assets a LEFT JOIN mantenimiento_properties p ON p.id = a.property_id WHERE a.id = ANY(?)",
                ids, nameColumns = 3,
            )
        },
    )

    val Plan: RecordTextSpec = RecordTextSpec(
        moduleId = MantenimientoModule.id, entity = "plan", table = "mantenimiento_plans", columns = listOf("description"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT pl.id, assignee.display_name, creator.display_name, pl.title, p.name, a.name, a.location FROM mantenimiento_plans pl " +
                    "LEFT JOIN mantenimiento_properties p ON p.id = pl.property_id LEFT JOIN mantenimiento_assets a ON a.id = pl.asset_id " +
                    "LEFT JOIN application_users assignee ON assignee.id = pl.default_assignee LEFT JOIN application_users creator ON creator.id = pl.created_by WHERE pl.id = ANY(?)",
                ids, nameColumns = 2,
            )
        },
    )

    // The people of an order and its titles, the same for the order and for its notes.
    private const val OrderPeople = "o.requested_by_name, o.quoted_by, requester.display_name, assignee.display_name, creator.display_name, approver.display_name, completer.display_name"
    private const val OrderJoins = """
        LEFT JOIN mantenimiento_properties p ON p.id = o.property_id LEFT JOIN mantenimiento_assets a ON a.id = o.asset_id
        LEFT JOIN application_users requester ON requester.id = o.requested_by LEFT JOIN application_users assignee ON assignee.id = o.assignee_id
        LEFT JOIN application_users creator ON creator.id = o.created_by LEFT JOIN application_users approver ON approver.id = o.approved_by
        LEFT JOIN application_users completer ON completer.id = o.completed_by"""

    val Order: RecordTextSpec = RecordTextSpec(
        moduleId = MantenimientoModule.id, entity = "order", table = "mantenimiento_orders", columns = listOf("description", "resolution", "rejected_reason"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant, "SELECT o.id, $OrderPeople, o.title, o.department, p.name, a.name, a.location FROM mantenimiento_orders o $OrderJoins WHERE o.id = ANY(?)", ids, nameColumns = 7,
            )
        },
    )

    val OrderNote: RecordTextSpec = RecordTextSpec(
        moduleId = MantenimientoModule.id, entity = "order_note", table = "mantenimiento_order_notes", columns = listOf("body"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT n.id, n.author_name, $OrderPeople, o.title, o.department, p.name, a.name, a.location FROM mantenimiento_order_notes n " +
                    "JOIN mantenimiento_orders o ON o.id = n.order_id $OrderJoins WHERE n.id = ANY(?)",
                ids, nameColumns = 8,
            )
        },
    )

    /** What the job `text-intake` of Mantenimiento evaluates. */
    val all: List<RecordTextSpec> = listOf(Asset, Plan, Order, OrderNote)
}
