package com.ideasdeveloper.bms.modules.mantenimiento

import com.ideasdeveloper.bms.modules.mantenimiento.api.*
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.texts.RecordTextForm
import com.ideasdeveloper.bms.server.texts.RecordTexts
import com.ideasdeveloper.bms.server.texts.ThreadShown
import com.ideasdeveloper.bms.ui.UiButton
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiField
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiTimeline
import com.ideasdeveloper.bms.ui.UiTimelineEntry
import java.sql.Connection
import java.util.UUID

/**
 * What the screens of Mantenimiento show of its free texts (TRADUCCION_FASES_FINALES.md F-E): what the reader sees of the notes of an asset, the description of a plan, the
 * texts of an order and its notes (the original of the client or its translation, from the cache), and the way a form that comes back keeps the Spanish a text was saved in.
 */
internal object MantenimientoTexts {
    /** The fields of the order form that are free texts (the reason of rejection has its own form). */
    val OrderFormFields: List<String> = listOf("description", "resolution")

    fun order(access: ModuleAccessService, permissions: ModulePermissions, tenant: Connection, order: Order, opening: Boolean = true): RecordTextForm.View =
        RecordTextForm.view(access.textTranslation.records, permissions.companyCode, tenant, MantenimientoTextSpecs.Order, order.id, orderTexts(order), opening)

    fun orderTexts(order: Order): Map<String, String> =
        mapOf("description" to order.description, "resolution" to order.resolution, "rejected_reason" to order.rejectedReason).filterValues { it.isNotBlank() }

    fun asset(access: ModuleAccessService, permissions: ModulePermissions, tenant: Connection, asset: Asset): RecordTextForm.View =
        RecordTextForm.view(access.textTranslation.records, permissions.companyCode, tenant, MantenimientoTextSpecs.Asset, asset.id, mapOf("notes" to asset.notes).filterValues { it.isNotBlank() }, opening = true)

    fun plan(access: ModuleAccessService, permissions: ModulePermissions, tenant: Connection, plan: Plan): RecordTextForm.View =
        RecordTextForm.view(access.textTranslation.records, permissions.companyCode, tenant, MantenimientoTextSpecs.Plan, plan.id, mapOf("description" to plan.description).filterValues { it.isNotBlank() }, opening = true)

    /** The notes of an order (the ones written by people, not the lines of the system) as the reader sees them. */
    fun thread(access: ModuleAccessService, permissions: ModulePermissions, tenant: Connection, notes: List<OrderNote>): ThreadShown {
        val written = notes.filter { it.kind == "note" }
        return access.textTranslation.records.thread(
            permissions.companyCode, tenant, MantenimientoTextSpecs.OrderNote, "body", written.associate { it.id to it.body }, RecordTexts.originals(tenant, MantenimientoTextSpecs.OrderNote, written.map { it.id }),
        )
    }

    /** What a form that comes back sends, once the texts shown and not touched are the Spanish they were saved as ([spec]'s record [id]; [texts] the saved ones). */
    fun resolve(
        access: ModuleAccessService, permissions: ModulePermissions, tenant: Connection, spec: com.ideasdeveloper.bms.server.texts.RecordTextSpec, id: UUID,
        texts: Map<String, String>, params: Map<String, String>, values: Map<String, String>,
    ) = RecordTextForm.resolve(access.textTranslation.records, permissions.companyCode, tenant, spec, id, texts.filterValues { it.isNotBlank() }, params, values)

    /** The notes and the history of an order: the notes written by people as the reader sees them, the lines of the system as they were saved. */
    fun notesCard(context: MantenimientoScreens.Context, order: Order, notes: List<OrderNote>, thread: ThreadShown?, canNote: Boolean): UiNode {
        val children = buildList<UiNode> {
            add(
                UiTimeline(
                    notes.map { note ->
                        val stamp = MantenimientoScreens.stamp(note.createdAt, context.zone)
                        val caption = listOf(note.authorName, stamp).filter { it.isNotBlank() }.joinToString(" - ")
                        if (note.kind == "note") {
                            UiTimelineEntry(note.authorName.ifBlank { tr("Nota") }, thread?.texts?.get(note.id) ?: note.body, listOf(stamp, thread?.caption(note.id).orEmpty()).filter { it.isNotBlank() }.joinToString(" - "))
                        } else {
                            UiTimelineEntry(note.body, caption = caption)
                        }
                    },
                    emptyText = tr("Aún no hay notas."),
                ),
            )
            if (canNote) {
                add(
                    UiForm(
                        id = "note",
                        fields = listOf(UiField("body", tr("Nota"), type = "textarea", required = true)),
                        submit = UiButton(tr("Anotar"), MantenimientoScreens.orderRequest("note", order, formId = "note"), style = "secondary"),
                    ),
                )
            }
        }
        return UiCard(children, title = tr("Notas e historial ({0})", notes.size))
    }
}
