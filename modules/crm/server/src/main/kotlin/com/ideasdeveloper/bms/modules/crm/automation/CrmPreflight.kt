package com.ideasdeveloper.bms.modules.crm.automation

import com.ideasdeveloper.bms.modules.crm.CrmAction
import com.ideasdeveloper.bms.modules.crm.CrmAutomationConditions
import com.ideasdeveloper.bms.modules.crm.CrmAutomationRequirements
import com.ideasdeveloper.bms.modules.crm.CrmModuleExtensions
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.modules.crm.CrmStay
import com.ideasdeveloper.bms.modules.crm.CrmTriggerType
import com.ideasdeveloper.bms.modules.crm.api.CrmActionProvider
import com.ideasdeveloper.bms.modules.crm.CrmModule
import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmLeadAudit
import com.ideasdeveloper.bms.modules.crm.customers.CrmLeadEvents
import com.ideasdeveloper.bms.modules.crm.api.CrmPermissionIds
import com.ideasdeveloper.bms.modules.crm.api.CrmStage
import com.ideasdeveloper.bms.modules.crm.people.CrmNotify
import com.ideasdeveloper.bms.modules.crm.providers.CrmProviderGuard
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.notifications.ModuleNotifier
import com.ideasdeveloper.bms.server.notifications.NotificationTarget
import com.ideasdeveloper.bms.server.notifications.NotificationText
import java.sql.Connection
import java.util.UUID
import org.slf4j.LoggerFactory

/** An action of an extension refused to run without the confirmation of a person: its text is the notice of [CrmActionProvider.preflight]. */
class CrmPreflightBlocked(message: String) : Exception(message)

/**
 * The "comprobacion previa" of the actions that extensions bring to the automations ([CrmActionProvider.preflight]). Before a person changes the stage of a
 * lead on screen, [forStageChange] says which notices the "stage changed" rules that would run have; the screen asks the person to continue or cancel and only
 * then moves the lead, with the confirmation carried to the actions (the key of the queued run, CrmAutomationKeys.ConfirmedSuffix). Every other origin
 * (agents, chains of rules, imports, dates, integrations) has no person to ask: the action stops by itself and [tell] leaves the notice.
 */
object CrmPreflight {
    private val log = LoggerFactory.getLogger(CrmPreflight::class.java)

    /** Parameter of the requests of the screens with which the person confirmed the notices. */
    const val ConfirmParam = "confirmPreflight"

    fun confirmed(params: Map<String, String>) = params[ConfirmParam] == "1"

    /** The notice of [action] for [lead], or null (also when its extension has none, or fails: only that extension is left out). */
    fun actionWarning(provider: CrmActionProvider, action: CrmAction, lead: CrmLead): String? =
        CrmProviderGuard.call(provider.javaClass.name, "preflight", null) { provider.preflight(action.kind.id, lead) }?.takeIf { it.isNotBlank() }

    /**
     * The different notices of the active "stage changed" rules that would run if [lead] (as it will be saved) went to [stage]: same rule, conditions
     * and required data as the run itself, so a rule that would not run asks nothing. Empty when the lead is already there.
     */
    fun forStageChange(tenant: Connection, lead: CrmLead, stage: CrmStage): List<String> {
        if (lead.stageId == stage.id || lead.archivedAt != null) return emptyList()
        val after = lead.copy(stageId = stage.id)
        val rules = CrmAutomationStore.enabledOf(tenant, CrmTriggerType.StageChanged)
            .filter { it.trigger.stageId == stage.id && it.actions.any { action -> action.kind.isCloudbeds } && CrmAutomationConditions.failing(it.conditions, after) == null }
        if (rules.isEmpty() || !CrmModuleExtensions.reservationsActive(tenant)) return emptyList()
        val refs = CrmAutomationEngine.loadRefs(tenant)
        val stay = CrmStay.effective(CrmStay.load(tenant), refs.fields)
        return rules.flatMap { rule ->
            val warnings = rule.actions.filter { it.kind.isCloudbeds }.mapNotNull { action ->
                CrmModuleExtensions.providerFor(action.kind.id)?.let { actionWarning(it, action, after) }
            }
            // A rule that lacks data does not run (it only tells), so there is nothing to confirm.
            if (warnings.isEmpty() ||
                CrmAutomationRequirements.missing(rule.actions, CrmAutomationEngine.facts(tenant, after, rule.actions, refs, genericEmailOk = true), CrmAutomationEngine.stayLabels(refs, stay), stay).isNotEmpty()
            ) emptyList() else warnings
        }.distinct()
    }

    /** Users who can edit leads (view + manage, or business owner) and see [lead]; the ones that must hear that an automation could not run. */
    fun recipients(tenant: Connection, lead: CrmLead): List<UUID> {
        val granted = tenant.prepareStatement("SELECT user_id, permission_id FROM application_user_permissions WHERE permission_id IN (?, ?)").use { query ->
            query.setString(1, CrmPermissionIds.View)
            query.setString(2, CrmPermissionIds.Manage)
            query.executeQuery().use { rows ->
                buildMap<UUID, MutableSet<String>> { while (rows.next()) getOrPut(rows.getObject(1, UUID::class.java)) { mutableSetOf() } += rows.getString(2) }
            }
        }
        val owners = tenant.prepareStatement("SELECT user_id FROM business_owner").use { query ->
            query.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getObject(1, UUID::class.java)) } }
        }
        return CrmRepository.users(tenant).map { it.id }.filter { id ->
            (id in owners || granted[id]?.containsAll(listOf(CrmPermissionIds.View, CrmPermissionIds.Manage)) == true) &&
                CrmNotify.userScope(tenant, id).canSee(lead.interestId, lead.ownerUserIds)
        }
    }

    /** Where the bells of [refusal] go (the notifier of the module); tests put their own. */
    var notifierSource: () -> ModuleNotifier? = { CrmLeadEvents.access?.notificationsFor(CrmModule.id) }

    /**
     * Every origin without a person on screen (agents, rule chains, dates, integrations, the sale of an item, `CrmHost.winLead`): when an action that the stage
     * change would fire has a notice, the stage is NOT changed. Returns the notice (null: go ahead) after leaving "Etapa no cambiada: ..." in the history of
     * [lead] and a bell for the people who can edit it. Nothing to refuse when no rule can fire (inside an import, too deep in a chain: CrmAutomationGuard).
     */
    fun refusal(tenant: Connection, lead: CrmLead, stage: CrmStage, actor: CrmActor): String? {
        if (CrmAutomationGuard.blocked()) return null
        val text = forStageChange(tenant, lead, stage).takeIf { it.isNotEmpty() }?.joinToString(" ") ?: return null
        runCatching { CrmRepository.addActivity(tenant, lead.id, "item", "Etapa no cambiada: $text", actor, audit = CrmLeadAudit.None) }
            .onFailure { log.warn("No se pudo anotar una etapa no cambiada en la actividad ({}).", it.javaClass.simpleName) }
        tell(tenant, notifierSource(), lead) { NotificationText(tr("Etapa no cambiada: {0}", lead.name), text) }
        return text
    }

    /** Tells the people who can edit the lead (see [recipients]), once each, in the notification center (the bell; it opens the lead). Never fails the caller. */
    fun tell(tenant: Connection, notifier: ModuleNotifier?, lead: CrmLead, automationName: String, warning: String): Int =
        tell(tenant, notifier, lead) { NotificationText(tr("Accion detenida: {0}", automationName), tr("{0}: {1}", lead.name, warning)) }

    fun tell(tenant: Connection, notifier: ModuleNotifier?, lead: CrmLead, build: () -> NotificationText): Int {
        val who = recipients(tenant, lead)
        who.forEach { userId ->
            runCatching {
                notifier?.notify(tenant, userId, NotificationTarget("lead", mapOf("id" to lead.id.toString())), build)
            }.onFailure { log.warn("No se pudo crear el aviso de una accion detenida ({}).", it.javaClass.simpleName) }
        }
        return who.size
    }
}
