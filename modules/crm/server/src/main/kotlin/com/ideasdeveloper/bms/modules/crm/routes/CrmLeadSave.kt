package com.ideasdeveloper.bms.modules.crm.routes

import com.ideasdeveloper.bms.modules.crm.CrmAssignees
import com.ideasdeveloper.bms.modules.crm.CrmForms
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.modules.crm.CrmScreens
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.modules.crm.automation.CrmPreflight
import com.ideasdeveloper.bms.modules.crm.leads.CrmDeferredEvents
import com.ideasdeveloper.bms.modules.crm.people.CrmNotify
import com.ideasdeveloper.bms.modules.crm.texts.CrmTextSpecs
import com.ideasdeveloper.bms.server.texts.RecordTextShown
import com.ideasdeveloper.bms.server.texts.RecordTexts
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.ui.UiAutosaveKeys
import java.util.UUID

/** What saving the lead form did: refused (the message and the field it is about, "" for the whole form) or saved. */
internal sealed interface CrmLeadSaved {
    data class Invalid(val field: String, val message: String) : CrmLeadSaved

    /** The new stage has automations whose actions ask for a confirmation (CrmPreflight) and the request did not bring it: nothing was saved. */
    data class NeedsConfirmation(val notices: List<String>) : CrmLeadSaved

    /** [visible]: the lead is still inside the user's scope (a new interest can take it out of it). */
    data class Saved(val visible: Boolean) : CrmLeadSaved
}

/**
 * The save of the lead form, the same for the button (lead:save) and the automatic save: [values] are the complete values of the form. With
 * [mergeHistory] the history row joins the previous one of the user (CrmHistoryMerge). The users added are told, except while the lead still holds back its
 * notices of a new lead (CrmDeferredEvents tells them with the rest).
 */
internal fun CrmActionRequest.saveLeadForm(lead: CrmLead, formValues: Map<String, String>, mergeHistory: Boolean): CrmLeadSaved {
    // A text the form showed in the reader's language (the original of the client or its translation) and the person did not change is the saved Spanish
    // as it was (nothing is lost); one they did change is theirs: it is saved as written and its entry of text_original goes with it (RecordTextShown).
    // Only what is saved and cached is read: a save never queues, asks the provider nor writes the cache before it is accepted.
    val texts = RecordTextShown.resolve(CrmTextSpecs.state(tenant, lead, context.fields), params, formValues) {
        RecordTexts.cachedOnly { CrmTextSpecs.view(tenant, permissions.companyCode, lead, context.fields, opening = false).shown }
    }
    val values = texts.values
    val parsed = try {
        // Assigned users without access can be unchecked in the form (their labels end in "(sin acceso)"), never added.
        CrmForms.parseLead(
            values, context.stages, context.interests, context.interestsEnabled,
            context.users + CrmRepository.legacyUsers(tenant, context.users, lead.ownerUserIds), context.fields, lead.customFields, context.stay,
        )
    } catch (failure: CrmValidationException) {
        return CrmLeadSaved.Invalid(failure.field.orEmpty(), failure.message.orEmpty())
    }
    // Only assigners change the assigned users; for the rest they are not touched at all (null).
    val input = parsed.copy(ownerUserIds = CrmAssignees.wanted(context.canAssign, parsed.ownerUserIds))
    // The list the form was drawn with: only the difference with the new one is applied.
    val before = params[CrmScreens.OwnersBeforeKey]?.let { raw -> raw.split(',').mapNotNull { runCatching { UUID.fromString(it.trim()) }.getOrNull() } }
    if (input.interestId != lead.interestId && !context.scope.canUseInterest(input.interestId)) {
        return CrmLeadSaved.Invalid("interest", tr("No puedes asignar ese interes."))
    }
    val confirmed = CrmPreflight.confirmed(params)
    if (!confirmed && input.stageId != lead.stageId) {
        // The lead as this save leaves it (the email may be corrected in the same save).
        val after = lead.copy(name = input.name, email = input.email, phone = input.phone)
        val notices = context.stage(input.stageId)?.let { CrmPreflight.forStageChange(tenant, after, it) }.orEmpty()
        if (notices.isNotEmpty()) return CrmLeadSaved.NeedsConfirmation(notices)
    }
    val change = try {
        CrmRepository.updateLead(
            tenant, lead, input, context.stages, context.names, actor, context.fields, before, mergeHistory = mergeHistory, confirmed = confirmed, resetOriginals = texts.reset,
        )
    } catch (failure: CrmValidationException) {
        return CrmLeadSaved.Invalid(failure.field.orEmpty(), failure.message.orEmpty())
    }
    // Only the users really added are told (not a stale picture of the list).
    if (!CrmDeferredEvents.pending(tenant, lead.id)) CrmNotify.assigned(tenant, notifier, lead.id, change.added, context.scope.userId)
    val owners = CrmAssignees.of(tenant, lead.id)
    return CrmLeadSaved.Saved(context.scope.canSee(input.interestId, owners))
}

/** What creating a lead from the new-lead form did: refused ([warning]: the customer picked is gone, not a mistake of the user) or created. */
internal sealed interface CrmLeadCreated {
    data class Invalid(val field: String, val message: String, val warning: Boolean = false) : CrmLeadCreated

    data class Created(val id: UUID, val owners: List<UUID>) : CrmLeadCreated
}

/**
 * The creation of the new-lead form, the same for the button (new:create) and the automatic save: the email is required (or "usar uno generico").
 * With [deferNotices] the notices of a new lead wait (CrmDeferredEvents) and the caller sends none of its own; [draftKey] is marked done with the lead.
 */
internal fun CrmActionRequest.createLeadForm(values: Map<String, String>, deferNotices: Boolean, draftKey: UUID? = null): CrmLeadCreated {
    val input = try {
        CrmForms.parseLead(values, context.stages, context.interests, context.interestsEnabled, context.users, context.fields, stay = context.stay, requireEmail = true)
    } catch (failure: CrmValidationException) {
        return CrmLeadCreated.Invalid(failure.field.orEmpty(), failure.message.orEmpty())
    }
    if (!context.scope.canUseInterest(input.interestId)) return CrmLeadCreated.Invalid("interest", tr("No puedes crear leads de ese interes."))
    val stage = context.stage(input.stageId)!!
    // Without the assign permission the assigned user stays as the form defaulted it (the user).
    val owned = if (context.canAssign) input else input.copy(ownerUserIds = listOfNotNull(context.scope.userId?.takeIf { id -> context.users.any { it.id == id } }))
    val chosen = values["customerId"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
    // A customer picked by id must pass the same filter as the suggestions (otherwise it is "not found").
    if (chosen != null && !CrmRepository.customerInScope(tenant, context.scope, chosen)) {
        return CrmLeadCreated.Invalid("", tr("Ese cliente ya no esta disponible."), warning = true)
    }
    val id = try {
        CrmRepository.createLead(
            tenant, owned, stage, actor, chosen, context.fields, context.scope, deferNotices = deferNotices,
            // The key of the draft is marked in the same transaction as the lead: a crash in between cannot leave a lead its retry would create again.
            onInserted = draftKey?.let { key -> { id -> UiAutosaveKeys.complete(tenant, key, id.toString()) } },
        )
    } catch (failure: CrmValidationException) {
        return CrmLeadCreated.Invalid(failure.field.orEmpty(), failure.message.orEmpty())
    }
    return CrmLeadCreated.Created(id, owned.ownerUserIds.orEmpty())
}
