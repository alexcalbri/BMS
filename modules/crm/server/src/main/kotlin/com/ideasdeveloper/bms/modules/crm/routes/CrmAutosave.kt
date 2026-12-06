package com.ideasdeveloper.bms.modules.crm.routes

import com.ideasdeveloper.bms.modules.crm.CrmModule
import com.ideasdeveloper.bms.modules.crm.CrmScreens
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.leads.CrmDeferredEvents
import com.ideasdeveloper.bms.modules.crm.leads.CrmLeadAutosave
import com.ideasdeveloper.bms.modules.crm.leads.CrmLeadRelink
import com.ideasdeveloper.bms.modules.crm.texts.CrmTextSpecs
import com.ideasdeveloper.bms.server.texts.RecordTextShown
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.server.ui.UiAutosaveKeys
import com.ideasdeveloper.bms.server.ui.UiDraftClaim
import com.ideasdeveloper.bms.ui.UiAutosaveProtocol
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiTone
import com.ideasdeveloper.bms.ui.findUiForm
import com.ideasdeveloper.bms.server.i18n.tr
import java.util.UUID

/**
 * The automatic save of the CRM forms (X-Ui-Autosave: 1, AUTOGUARDADO_CONTRATO.md §2 and §5): the same code as the buttons, with the same permissions
 * (checked by the route before), answering a [CrmAutosaveResult] instead of a screen. The new-lead form creates once its required fields are filled
 * (idempotent by `_draftKey`); the lead form sends only the fields that changed with the values they had (`_base`), and what somebody else changed
 * meanwhile is not overwritten.
 */
object CrmAutosave {
    /** The automatic save of [screen]:op for a user (the route and the tests use this one; permissions of the section are checked by the caller). */
    fun run(
        tenant: java.sql.Connection, permissions: com.ideasdeveloper.bms.server.modules.ModulePermissions, serverMail: com.ideasdeveloper.bms.server.mail.SmtpSettings?,
        publicBase: String, screen: String, params: Map<String, String>, values: Map<String, String>,
        identity: com.ideasdeveloper.bms.server.modules.UserIdentity?, notifier: com.ideasdeveloper.bms.server.notifications.ModuleNotifier,
    ): CrmAutosaveResult = run(CrmActionRequest(tenant, permissions, serverMail, publicBase, screen, params, values, identity, notifier), values)

    /** The result for [screen]:op, or [CrmAutosaveResult.Unsupported] when that action does not save by itself (it keeps its button). */
    internal fun run(request: CrmActionRequest, body: Map<String, String>): CrmAutosaveResult = with(request) {
        when ("$screen:${params["op"]}") {
            "new:create" -> create(body)
            "lead:save" -> visibleLead("id")?.let { edit(it, body, created = false) } ?: CrmAutosaveResult.Gone()
            "lead:autosaveDone" -> done()
            else -> CrmSettingsAutosave.run(this, body)
        }
    }

    // ---- Alta ----

    private fun CrmActionRequest.create(body: Map<String, String>): CrmAutosaveResult {
        val key = body[UiAutosaveProtocol.DraftKey]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?: return CrmAutosaveResult.Invalid(mapOf("" to tr("Falta la clave del borrador.")))
        val fields = UiAutosaveProtocol.fieldsOf(body)
        val actorKey = permissions.userId?.toString() ?: identity?.userId?.toString() ?: "server"
        return when (val claim = UiAutosaveKeys.claim(tenant, key, CrmModule.id, actorKey)) {
            UiDraftClaim.Busy -> CrmAutosaveResult.Busy
            UiDraftClaim.Taken -> CrmAutosaveResult.KeyTaken
            // Created by an earlier attempt whose answer was lost: the same answer as the first one. The body is NOT applied (it is the whole creation
            // form, with no _base: it would overwrite what the user changed since and an empty email would erase the customer's).
            is UiDraftClaim.Existing -> {
                val lead = runCatching { UUID.fromString(claim.recordId) }.getOrNull()?.let { visible(it) } ?: return CrmAutosaveResult.Gone()
                createdReply(lead)
            }
            UiDraftClaim.New -> {
                try {
                    when (val created = createLeadForm(fields, deferNotices = true, draftKey = key)) {
                        is CrmLeadCreated.Invalid -> CrmAutosaveResult.Invalid(mapOf(created.field to created.message))
                        is CrmLeadCreated.Created -> createdReply(visible(created.id) ?: return CrmAutosaveResult.Gone())
                    }.also { if (it is CrmAutosaveResult.Invalid) UiAutosaveKeys.release(tenant, key) }
                } catch (failure: Exception) {
                    // Nothing was created (the key is marked in the transaction of the lead): the key is free so the retry creates.
                    runCatching { UiAutosaveKeys.release(tenant, key) }
                    throw failure
                }
            }
        }
    }

    /** The answer of a creation (the first one and the retry): the lead as the form shows it, the address of the next saves and where the lead is. */
    private fun CrmActionRequest.createdReply(lead: CrmLead): CrmAutosaveResult.Saved = CrmAutosaveResult.Saved(
        saved = true,
        // "genericEmail" is cleared: the generic address is now the lead's email, which the app shows (AUTOGUARDADO_CONTRATO.md §2.1).
        values = leadValues(lead.id) + ("genericEmail" to ""),
        autosave = CrmLeadAutosave.config(lead, created = true),
        location = UiNavigate("lead", mapOf("id" to lead.id.toString())),
    )

    // ---- Cambios ----

    private fun CrmActionRequest.edit(lead: CrmLead, body: Map<String, String>, created: Boolean): CrmAutosaveResult = CrmRepository.transaction(tenant) {
        // The lead row is locked until its save ends: two devices patching the same lead take turns, and the second merges against what the first saved.
        lock(lead.id)
        val locked = visible(lead.id) ?: return@transaction CrmAutosaveResult.Gone()
        editLocked(locked, body, created)
    }

    private fun CrmActionRequest.editLocked(lead: CrmLead, body: Map<String, String>, created: Boolean): CrmAutosaveResult {
        // A customer picked after the creation is not a field of the lead form: it only relinks while the lead still waits to announce itself.
        val patch = UiAutosaveProtocol.fieldsOf(body) - "customerId"
        val relinked = relinkDeferred(lead, UiAutosaveProtocol.fieldsOf(body))
        val own = relinked ?: lead
        val current = leadValues(own.id)
        // What the user typed for the customer's data was merged into the customer already there: it has no base to conflict with.
        val base = UiAutosaveProtocol.decodeBase(body[UiAutosaveProtocol.Base]).let { if (relinked == null) it else it - setOf("name", "email", "phone") }
        // The assigned users are applied by their difference with the list the form was drawn with (owners0), so they have no conflict control.
        val merged = UiAutosaveProtocol.merge(current, patch, base, ignore = setOf("owner"))
        val changed = merged.values.filter { (key, value) -> current[key].orEmpty() != value }
        if (changed.isEmpty()) {
            return CrmAutosaveResult.Saved(saved = relinked != null, values = current, conflicts = merged.conflicts, autosave = CrmLeadAutosave.config(own, created, shownParams(own)))
        }
        return when (val saved = saveLeadForm(own, merged.values, mergeHistory = true)) {
            is CrmLeadSaved.Invalid -> CrmAutosaveResult.Invalid(mapOf(saved.field to saved.message))
            // The automatic save has no way to ask (the app cannot open a question from this answer): the change of stage is not saved and the field says why.
            is CrmLeadSaved.NeedsConfirmation -> CrmAutosaveResult.Invalid(
                mapOf("stage" to (saved.notices.joinToString(" ") + " " + tr("Para continuar, cambia la etapa desde el tablero o la lista de leads."))),
            )
            is CrmLeadSaved.Saved -> {
                val after = visible(own.id)
                if (!saved.visible || after == null) {
                    // The lead moved to an interest the user does not see: this save is done, the next one finds it gone.
                    CrmAutosaveResult.Saved(saved = true, values = merged.values, notice = UiNotice(tr("Cambios guardados. El lead paso a un interes que no ves."), UiTone.Success))
                } else {
                    CrmAutosaveResult.Saved(saved = true, values = leadValues(own.id), conflicts = merged.conflicts, autosave = CrmLeadAutosave.config(after, created, shownParams(after)))
                }
            }
        }
    }

    /**
     * While the lead still waits to announce itself, a customer picked (`customerId`) or found by the email or phone typed now takes the lead over from the one
     * created with it (CrmLeadRelink). The lead as it is after, or null when nothing was relinked.
     */
    private fun CrmActionRequest.relinkDeferred(lead: CrmLead, fields: Map<String, String>): CrmLead? {
        if (!CrmDeferredEvents.pending(tenant, lead.id)) return null
        val chosen = fields["customerId"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val email = fields["email"].orEmpty().trim()
        val phone = fields["phone"].orEmpty().trim()
        val target = CrmLeadRelink.target(tenant, lead, context.scope, chosen, email, phone) ?: return null
        CrmLeadRelink.relink(tenant, lead, target, email, phone, actor)
        return visible(lead.id)
    }

    private fun CrmActionRequest.lock(id: UUID) {
        tenant.prepareStatement("SELECT 1 FROM crm_leads WHERE id = ? FOR UPDATE").use { query ->
            query.setObject(1, id)
            query.executeQuery().use { it.next() }
        }
    }

    // ---- Salida del formulario ----

    private fun CrmActionRequest.done(): CrmAutosaveResult {
        // Only the notices of a lead the user can still see; the answer is the same either way.
        visibleLead("id")?.let { CrmDeferredEvents.flush(tenant, it.id, notifier) }
        return CrmAutosaveResult.Saved(saved = false, values = emptyMap())
    }

    // ---- Lectura del formulario ----

    /** What the next save of the form must know about the texts it shows in the reader's language (RecordTextShown); none when nothing is shown that way. */
    private fun CrmActionRequest.shownParams(lead: CrmLead): Map<String, String> = runCatching {
        RecordTextShown.params(CrmTextSpecs.view(tenant, permissions.companyCode, lead, context.fields, opening = false).shown)
    }.getOrDefault(emptyMap())

    private fun CrmActionRequest.visible(id: UUID): CrmLead? =
        CrmRepository.lead(tenant, id)?.takeIf { context.scope.canSee(it.interestId, it.ownerUserIds) }

    /** The values the lead form would be drawn with now: what the server knows, normalized. */
    private fun CrmActionRequest.leadValues(id: UUID): Map<String, String> =
        formValues("lead", mapOf("id" to id.toString()), "lead")

    /** The form [formId] of the screen [target] rebuilt now (null when the form is not there). */
    internal fun CrmActionRequest.form(target: String, targetParams: Map<String, String>, formId: String): com.ideasdeveloper.bms.ui.UiForm? =
        findUiForm(CrmScreens.build(target, CrmScreens.Context.load(tenant, permissions, serverMail, publicBase), targetParams).body, formId)

    /** The values of form [formId] in the screen [target] rebuilt now (empty when the form is not there). */
    internal fun CrmActionRequest.formValues(target: String, targetParams: Map<String, String>, formId: String): Map<String, String> =
        form(target, targetParams, formId)?.values.orEmpty()
}
