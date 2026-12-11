package com.ideasdeveloper.bms.modules.crm.routes

import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiScreen
import com.ideasdeveloper.bms.ui.UiTone
import java.util.UUID
import kotlinx.serialization.json.put
import com.ideasdeveloper.bms.modules.crm.CrmActionNotice
import com.ideasdeveloper.bms.modules.crm.automation.CrmPreflight
import com.ideasdeveloper.bms.modules.crm.screens.CrmAdminScreens
import com.ideasdeveloper.bms.modules.crm.CrmAssignees
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.actions.CrmBoardActions
import com.ideasdeveloper.bms.modules.crm.actions.CrmBulkActions
import com.ideasdeveloper.bms.modules.crm.screens.CrmButtons
import com.ideasdeveloper.bms.modules.crm.api.CrmChannelContext
import com.ideasdeveloper.bms.modules.crm.api.CrmChannelException
import com.ideasdeveloper.bms.modules.crm.api.CrmFieldType
import com.ideasdeveloper.bms.modules.crm.CrmForms
import com.ideasdeveloper.bms.modules.crm.screens.CrmImportScreens
import com.ideasdeveloper.bms.modules.crm.CrmInbox
import com.ideasdeveloper.bms.modules.crm.sendFrom
import com.ideasdeveloper.bms.modules.crm.CrmItems
import com.ideasdeveloper.bms.modules.crm.CrmLeadItemActions
import com.ideasdeveloper.bms.modules.crm.CrmMentions
import com.ideasdeveloper.bms.modules.crm.people.CrmNotify
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.modules.crm.CrmRestoreCheck
import com.ideasdeveloper.bms.modules.crm.CrmScreens
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.modules.crm.restoreCheck

/**
 * Where "pipeline:move" and "pipeline:action" come back to: the pipeline, as always, or (with from=list, which the table of the
 * list view sends) the list view, with the same filters. [consumed] are the parameters of the action itself.
 */
private fun CrmActionRequest.back(notice: UiNotice, consumed: Set<String>): UiScreen =
    if (params["from"] == "list") show("leads", notice, params - consumed - "from" + (CrmScreens.ViewKey to CrmScreens.ViewList))
    else show("pipeline", notice, params - consumed)

/** The pipeline (or the list) with the question of a stage change that needs confirmation; "Continuar" repeats the request confirmed, "Cancelar" leaves everything as it was. */
private fun CrmActionRequest.askBack(texts: List<String>, consumed: Set<String>, notice: String): UiScreen {
    val toList = params["from"] == "list"
    val target = if (toList) "leads" else "pipeline"
    val targetParams = (if (toList) params - consumed - "from" + (CrmScreens.ViewKey to CrmScreens.ViewList) else params - consumed)
    return CrmStageConfirm.ask(back(UiNotice(notice, UiTone.Warning), consumed), texts, CrmStageConfirm.again(this), UiNavigate(target, targetParams))
}

/** Las acciones de pantalla de los leads (tablero, alta, ficha, notas, envios, elementos y reservas); [handle] devuelve nulo si la accion no es de este grupo. */
internal object CrmLeadActions {
    fun handle(request: CrmActionRequest, key: String): UiScreen? = with(request) {
        when (key) {
            "pipeline:move" -> {
                val moved = setOf("op", "card", "column", CrmPreflight.ConfirmParam)
                val lead = visibleLead("card") ?: return back(
                    UiNotice(
                        if (readableLead("card") != null) tr("Ves ese lead porque te mencionaron: puedes leerlo y responder con notas, no moverlo.") else tr("Ese lead ya no esta disponible."),
                        UiTone.Warning,
                    ),
                    moved,
                )
                // The "Archivados" column is not a stage: archived leads stay put.
                if (lead.archivedAt != null || params["column"] == "archived") {
                    return back(UiNotice(tr("{0} esta archivado: no se mueve entre etapas.", lead.name), UiTone.Warning), moved)
                }
                val stage = uuid("column")?.let { context.stage(it) } ?: return back(UiNotice(tr("Esa etapa ya no existe."), UiTone.Warning), moved)
                // With rooms chosen in the reservations extension the lead is won by confirming the reservation, not by dragging it.
                if (CrmRepository.wonNeedsReservation(tenant, lead.id, stage)) {
                    return back(UiNotice(tr("{0} tiene habitaciones asignadas: confirma la reserva desde su ficha.", lead.name), UiTone.Warning), moved)
                }
                val confirmed = CrmPreflight.confirmed(params)
                // An automation of the new stage asks first (the extension's preflight): nothing moves until the person continues.
                val notices = if (confirmed) emptyList() else CrmPreflight.forStageChange(tenant, lead, stage)
                if (notices.isNotEmpty()) return askBack(notices, moved, tr("{0} no se movio a {1}: falta confirmar.", lead.name, stage.name))
                CrmRepository.moveLead(tenant, lead, stage, context.stages, actor, confirmed = confirmed)
                back(UiNotice(tr("{0} paso a {1}.", lead.name, stage.name), UiTone.Success), moved)
            }
            "pipeline:action" -> {
                val consumed = setOf("op", "action", "cards", "value", CrmPreflight.ConfirmParam)
                fun notice(text: String, tone: String) = back(UiNotice(text, tone), consumed)
                try {
                    val actionId = params["action"].orEmpty()
                    // Only the actions the board offers this user (same rule as its declaration; "remove_owner" is the list's, with the same permission as the others of assigning).
                    val offered = CrmBoardActions.available(
                        canManage = permissions.has(CrmScreens.Manage), canAssign = context.canAssign,
                        canDelete = permissions.has(CrmScreens.Delete), isUser = context.users.any { it.id == context.scope.userId },
                        archivedColumn = true, removeOwner = true,
                    )
                    if (actionId !in offered) throw CrmActionNotice(tr("Elige la accion."))
                    val cards = CrmBoardActions.parseCards(params["cards"])
                    // Leads outside the user's scope (or gone) are never touched: CrmBulkActions leaves out the mention-only ones.
                    val found = cards.ids.mapNotNull { CrmRepository.lead(tenant, it) }
                        .filter { context.readAccess(it).canRead }
                    val value = CrmBoardActions.checkValue(
                        actionId, params["value"],
                        when (actionId) {
                            CrmBoardActions.Move -> context.stages.map { it.name }
                            // Removing also accepts the assigned users that no longer have access (they are offered in the list).
                            CrmBoardActions.RemoveOwner -> (context.users + CrmBulkActions.legacyOf(context, found)).map { it.name }
                            else -> context.users.map { it.name }
                        },
                    )
                    var rejected = cards.invalid + (cards.ids.size - found.size)
                    val requested = when (actionId) {
                        // Archived leads stay put (they are not in a stage).
                        CrmBoardActions.Move -> found.filter { it.archivedAt == null }.also { rejected += found.size - it.size }
                        CrmBoardActions.Restore -> found.filter { it.archivedAt != null }.also { rejected += found.size - it.size }
                        else -> found
                    }
                    val confirmed = CrmPreflight.confirmed(params)
                    if (actionId == CrmBoardActions.Move && !confirmed) {
                        val notices = CrmBulkActions.stageNotices(context, requested, value)
                        if (notices.isNotEmpty()) return askBack(notices, consumed, tr("No se movio ningun lead: falta confirmar."))
                    }
                    val message = if (actionId == CrmBoardActions.AssignMe) {
                        val me = context.users.first { it.id == context.scope.userId }
                        CrmBulkActions.assign(context, requested, CrmAssignees.Mode.Add, listOf(me.id), actor, notifier)
                    } else {
                        CrmBulkActions.apply(context, requested, CrmBoardActions.bulkAction(actionId)!!, value, actor, notifier, confirmed = confirmed)
                    }
                    val extra = if (rejected > 0) tr(" {0} rechazados (no disponibles para esta accion).", rejected) else ""
                    notice("$message$extra", UiTone.Success)
                } catch (failure: CrmActionNotice) {
                    notice(failure.message.orEmpty(), if (failure.warning) UiTone.Warning else UiTone.Danger)
                }
            }
            "new:create" -> when (val created = createLeadForm(values, deferNotices = false)) {
                is CrmLeadCreated.Invalid -> show("new", UiNotice(created.message, if (created.warning) UiTone.Warning else UiTone.Danger), emptyMap(), values)
                is CrmLeadCreated.Created -> {
                    CrmNotify.newLead(tenant, created.id)
                    CrmNotify.assigned(tenant, notifier, created.id, created.owners, context.scope.userId)
                    show("lead", UiNotice(tr("Lead creado."), UiTone.Success), mapOf("id" to created.id.toString()))
                }
            }
            "lead:save" -> {
                val lead = visibleLead("id") ?: return show("leads", UiNotice(tr("Ese lead ya no esta disponible."), UiTone.Warning), emptyMap())
                when (val saved = saveLeadForm(lead, values, mergeHistory = false)) {
                    is CrmLeadSaved.Invalid -> show("lead", UiNotice(saved.message, UiTone.Danger), submitted = values)
                    // The form keeps what was typed; "Continuar" sends it again (formId) confirmed, "Cancelar" goes back to the lead as it is.
                    is CrmLeadSaved.NeedsConfirmation -> CrmStageConfirm.ask(
                        show("lead", UiNotice(tr("No se guardo el cambio de etapa: falta confirmar."), UiTone.Warning), params - "op" - CrmPreflight.ConfirmParam, values),
                        saved.notices, CrmStageConfirm.again(this, formId = "lead"), UiNavigate("lead", params - "op" - CrmPreflight.ConfirmParam),
                    )
                    is CrmLeadSaved.Saved ->
                        if (saved.visible) show("lead", UiNotice(tr("Cambios guardados."), UiTone.Success))
                        else show("leads", UiNotice(tr("Cambios guardados. El lead paso a un interes que no ves."), UiTone.Success), emptyMap())
                }
            }
            "lead:restore" -> {
                val lead = visibleLead("id") ?: return show("leads", UiNotice(tr("Ese lead ya no esta disponible."), UiTone.Warning), emptyMap())
                val check = restoreCheck(lead.archivedAt != null, permissions.has(CrmScreens.Manage))
                // Back to the view the button was in; "lead" (the detail) when it came from there.
                val back = params["from"]?.takeIf { it == "pipeline" || it == "leads" || it == "list" }
                fun after(notice: UiNotice) = if (back == "list") show("leads", notice, params - setOf("op", "id", "from") + (CrmScreens.ViewKey to CrmScreens.ViewList))
                    else if (back != null) show(back, notice, params - setOf("op", "id", "from")) else show("lead", notice, mapOf("id" to lead.id.toString()))
                when (check) {
                    CrmRestoreCheck.Restore ->
                        // False: someone restored it between the check and the update.
                        if (CrmRepository.restoreLead(tenant, lead.id, actor)) {
                            after(UiNotice(tr("{0} se restauro en {1}.", lead.name, context.stage(lead.stageId)?.name ?: tr("su etapa")), UiTone.Success))
                        } else {
                            after(UiNotice(tr("{0} ya estaba abierto.", lead.name), UiTone.Warning))
                        }
                    CrmRestoreCheck.AlreadyOpen -> after(UiNotice(tr("{0} ya estaba abierto.", lead.name), UiTone.Warning))
                    CrmRestoreCheck.NoPermission -> after(UiNotice(tr("No tienes permiso para restaurar leads."), UiTone.Danger))
                }
            }
            "lead:note" -> {
                // The one write a mention allows. Scope: needs crm.leads.manage like before; mention: only the active mention.
                val lead = readableLead("id") ?: return show("leads", UiNotice(tr("Ese lead ya no esta disponible."), UiTone.Warning), emptyMap())
                if (!permissions.has(CrmScreens.View) || !CrmMentions.canAddNote(context.readAccess(lead), permissions.has(CrmScreens.Manage))) {
                    return show("lead", UiNotice(tr("No tienes permiso para agregar notas a este lead."), UiTone.Danger), mapOf("id" to lead.id.toString()))
                }
                val body = CrmForms.note(values)
                val chosen = CrmForms.mentionNames(values)
                val unmatched = CrmAssignees.match(chosen, context.mentionable).unmatched
                if (unmatched.isNotEmpty()) {
                    return show("lead", UiNotice(tr("Ya no se puede mencionar a: {0}.", unmatched.joinToString()), UiTone.Danger), mapOf("id" to lead.id.toString()))
                }
                val result = CrmMentions.addNote(tenant, lead.id, body, chosen, context.mentionable, actor, CrmMentions.canGrant(context.readAccess(lead)))
                CrmNotify.mentioned(tenant, notifier, lead.id, body, actor, result.mentioned)
                val told = if (result.mentioned.isEmpty()) "" else tr(" Se aviso a {0}.", result.mentioned.joinToString { it.name })
                val plain = if (result.granted) "" else tr(" Tus @ quedan como texto: solo quien gestiona el lead puede dar acceso al mencionar.")
                val unknown = if (result.unknown.isEmpty()) "" else tr(" No se reconocio: {0}.", result.unknown.joinToString { "@$it" })
                show("lead", UiNotice(tr("Nota agregada.{0}{1}{2}", told, unknown, plain), if (result.unknown.isEmpty()) UiTone.Success else UiTone.Warning), mapOf("id" to lead.id.toString()))
            }
            "lead:unmention" -> {
                // Whoever manages the lead (permission + lead inside their scope) takes a mention's access away.
                val lead = visibleLead("id") ?: return show("leads", UiNotice(tr("Ese lead ya no esta disponible."), UiTone.Warning), emptyMap())
                val user = uuid("user") ?: return show("lead", UiNotice(tr("Usuario invalido."), UiTone.Danger), mapOf("id" to lead.id.toString()))
                val revoked = CrmMentions.revoke(tenant, lead.id, user, context.names, actor)
                show("lead", UiNotice(if (revoked) tr("Acceso quitado.") else tr("Ese usuario ya no tenia acceso por mencion."), if (revoked) UiTone.Success else UiTone.Warning), mapOf("id" to lead.id.toString()))
            }
            "lead:send" -> {
                val lead = visibleLead("id") ?: return show("leads", UiNotice(tr("Ese lead ya no esta disponible."), UiTone.Warning), emptyMap())
                val translationNotes = mutableListOf<String>()
                val (channel, email) = try {
                    CrmAdminScreens.composeReply(context, lead, values, translationNotes)
                } catch (failure: CrmValidationException) {
                    return show("lead", UiNotice(failure.message.orEmpty(), UiTone.Danger), submitted = values)
                }
                // A template that could not be translated goes out in its original language; the lead's activity says so.
                translationNotes.forEach { CrmRepository.addActivity(tenant, lead.id, "item", it, actor) }
                val body = email.text
                try {
                    val externalId = channel.sendFrom(CrmChannelContext(tenant, serverMail), lead, email, actor)
                    CrmInbox.addMessage(tenant, lead.id, "out", channel.id, email.subject, body, externalId, "sent", "", actor.userId, actor.name, actor.activity, template = chosenTemplate(values), to = recipient(channel, lead))
                    show("lead", UiNotice(tr("Mensaje enviado por {0}.", channel.label), UiTone.Success))
                } catch (failure: CrmChannelException) {
                    CrmInbox.addMessage(tenant, lead.id, "out", channel.id, email.subject, body, null, "failed", failure.message.orEmpty(), actor.userId, actor.name, actor.activity, template = chosenTemplate(values), to = recipient(channel, lead))
                    show("lead", UiNotice(failure.message.orEmpty(), UiTone.Danger), submitted = values)
                }
            }
            "lead:approve", "lead:discard" -> {
                if (!context.canAssign) return show("lead", UiNotice(tr("No tienes permiso para asignar leads."), UiTone.Danger))
                val lead = visibleLead("id") ?: return show("reception", UiNotice(tr("Ese lead ya no esta disponible."), UiTone.Warning), emptyMap())
                val approve = params["op"] == "approve"
                val resolved = CrmRepository.resolveSuggestion(tenant, lead, approve, context.names, actor)
                CrmNotify.assigned(tenant, notifier, lead.id, listOfNotNull(resolved.added), context.scope.userId)
                val notice = when {
                    resolved.noAccess -> UiNotice(tr("El usuario sugerido ya no tiene acceso: se descarto la sugerencia y no se asigno a nadie."), UiTone.Warning)
                    approve -> UiNotice(tr("Asignado: se anadio a los asignados del lead."), UiTone.Success)
                    else -> UiNotice(tr("Sugerencia descartada."), UiTone.Success)
                }
                // From "Sin calificar" the user goes back to the list; from the lead, stays on it.
                if (params["from"] == "reception" && CrmScreens.canOpen("reception", permissions)) show("reception", notice, emptyMap()) else show("lead", notice)
            }
            "lead:button" -> {
                // A button field of the lead detail: its template or manual automations run as the user who pressed it.
                val lead = visibleLead("id") ?: return show("leads", UiNotice(tr("Ese lead ya no esta disponible."), UiTone.Warning), emptyMap())
                val back = mapOf("id" to lead.id.toString())
                val field = context.fields.firstOrNull { it.key == params["field"] && it.type == CrmFieldType.Button }
                    ?: return show("lead", UiNotice(tr("Ese boton ya no existe."), UiTone.Warning), back)
                if (!context.readAccess(lead).canWrite) return show("lead", UiNotice(tr("No tienes permiso para ejecutar este boton en este lead."), UiTone.Danger), back)
                val result = CrmButtons.press(tenant, lead, field, actor, notifier)
                show("lead", UiNotice(result.text, result.tone), back)
            }
            "lead:reviewed" -> {
                val lead = visibleLead("id") ?: return show("leads", UiNotice(tr("Ese lead ya no esta disponible."), UiTone.Warning), emptyMap())
                CrmRepository.clearReview(tenant, lead, actor)
                show("lead", UiNotice(tr("Lead marcado como revisado."), UiTone.Success))
            }
            "lead:itemStatus", "lead:itemRemove", "lead:itemSold" -> {
                val lead = visibleLead("id") ?: return show("leads", UiNotice(tr("Ese lead ya no esta disponible."), UiTone.Warning), emptyMap())
                val item = uuid("item")?.let { CrmItems.find(tenant, lead.id, it) } ?: return show("lead", UiNotice(tr("Ese interes ya no existe."), UiTone.Warning), mapOf("id" to lead.id.toString()))
                val back = mapOf("id" to lead.id.toString())
                when (params["op"]) {
                    "itemRemove" -> {
                        CrmAudit.atomically(tenant) {
                            CrmItems.remove(tenant, item)
                            CrmRepository.addActivity(tenant, lead.id, "item", "Quitado: ${item.title}.", actor)
                        }
                        show("lead", UiNotice(tr("{0} quitado.", item.title), UiTone.Success), back)
                    }
                    "itemStatus" -> {
                        val status = params["status"].orEmpty().takeIf { it in setOf("offered", "chosen", "discarded", "interested") }
                            ?: return show("lead", UiNotice(tr("Estado invalido."), UiTone.Danger), back)
                        CrmAudit.atomically(tenant) {
                            CrmItems.setStatus(tenant, item, status)
                            CrmRepository.addActivity(tenant, lead.id, "item", "${item.title}: ${CrmItems.statusLabels[status]}.", actor)
                        }
                        show("lead", UiNotice(tr("{0}: {1}.", item.title, tr(CrmItems.statusLabels.getValue(status))), UiTone.Success), back)
                    }
                    else -> try {
                        show("lead", UiNotice(CrmLeadItemActions.markSold(context, lead, item, values, actor), UiTone.Success), back)
                    } catch (notice: CrmActionNotice) {
                        show("lead", UiNotice(notice.message.orEmpty(), if (notice.warning) UiTone.Warning else UiTone.Danger), back)
                    }
                }
            }
            "leads:bulk", "leads:apply" -> {
                // Back to the list view, with the same filters and page.
                val keep = params - setOf("op") + (CrmScreens.ViewKey to CrmScreens.ViewList)
                // Only the leads of the page the checkboxes were drawn for (same filters and page), never others.
                // The ones seen only through a mention are never part of it: they are read-only.
                val pageLeads = CrmScreens.listPage(context, params).writable(context)
                val chosen = CrmBulkActions.selectedIds(values, pageLeads.map { it.id }).toSet()
                val selected = pageLeads.filter { it.id in chosen }
                val action = values["action"].orEmpty()
                val value = if (action == CrmImportScreens.ActionAddOwner || action == CrmImportScreens.ActionRemoveOwner) values["owner"].orEmpty() else values["stage"].orEmpty()
                try {
                    val confirmed = CrmPreflight.confirmed(params)
                    if (action == CrmImportScreens.ActionStage && !confirmed) {
                        val notices = CrmBulkActions.stageNotices(context, selected, value)
                        if (notices.isNotEmpty()) {
                            val shown = show("leads", UiNotice(tr("No se movio ningun lead: falta confirmar."), UiTone.Warning), keep - CrmPreflight.ConfirmParam, values)
                            // The checkboxes and the action are form values: "Continuar" sends the same form again, confirmed.
                            return CrmStageConfirm.ask(shown, notices, CrmStageConfirm.again(this, formId = "bulk"), UiNavigate("leads", keep - CrmPreflight.ConfirmParam))
                        }
                    }
                    show("leads", UiNotice(CrmBulkActions.apply(context, selected, action, value, actor, notifier, confirmed = confirmed), UiTone.Success), keep - CrmPreflight.ConfirmParam)
                } catch (notice: CrmActionNotice) {
                    show("leads", UiNotice(notice.message.orEmpty(), if (notice.warning) UiTone.Warning else UiTone.Danger), keep)
                }
            }
            "lead:itemManual" -> {
                val lead = visibleLead("id") ?: return show("leads", UiNotice(tr("Ese lead ya no esta disponible."), UiTone.Warning), emptyMap())
                val title = values["title"].orEmpty().trim()
                if (title.isEmpty() || title.length > 300) return show("lead", UiNotice(tr("Escribe el nombre del interes (hasta 300 caracteres)."), UiTone.Danger), mapOf("id" to lead.id.toString()))
                CrmAudit.atomically(tenant) {
                    CrmItems.link(tenant, lead.id, "manual", UUID.randomUUID().toString(), title, values["subtitle"].orEmpty().trim().take(500))
                    CrmRepository.addActivity(tenant, lead.id, "item", "Interes agregado: $title.", actor)
                }
                show("lead", UiNotice(tr("{0} agregado.", title), UiTone.Success), mapOf("id" to lead.id.toString()))
            }
            "lead:delete" -> {
                val lead = visibleLead("id") ?: return show("leads", UiNotice(tr("Ese lead ya no esta disponible."), UiTone.Warning), emptyMap())
                CrmRepository.deleteLead(tenant, lead, actor, context.stage(lead.stageId)?.name)
                show("leads", UiNotice(tr("Lead {0} eliminado.", lead.name), UiTone.Success), emptyMap())
            }
            else -> null
        }
    }
}
