package com.ideasdeveloper.bms.modules.crm.routes

import com.ideasdeveloper.bms.modules.crm.fields.CrmFieldTexts

import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiAutosaveProtocol
import com.ideasdeveloper.bms.server.ui.unlessObserving
import com.ideasdeveloper.bms.ui.UiAutosave
import com.ideasdeveloper.bms.ui.UiAutosaveMode
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiColumn
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiGrid
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiRequest
import com.ideasdeveloper.bms.ui.UiRow
import com.ideasdeveloper.bms.ui.UiTone

/**
 * The automatic save of the CRM settings forms (AUTOGUARDADO_CONTRATO.md §6): the screen is rebuilt, the form's values are taken, the patch is applied
 * on them (no conflict control: a setting has one writer at a time) and the button's own handler of [CrmSettingsActions] runs with the whole form.
 */
object CrmSettingsAutosave {
    /** Param the autosave adds to the request of the action: the texts of a field or a section are saved without calling the translation provider. */
    const val Param = "autosave"

    /** Where a form lives: the screen to rebuild, its form id and the params that screen is rebuilt with. */
    data class Target(val screen: String, val formId: String, val screenParams: Map<String, String> = emptyMap())

    /** The form saved by [screen]:[op], or null when that action keeps its button (creating, deleting, mail, templates, automations, extensions...). */
    fun target(screen: String, op: String, params: Map<String, String>): Target? {
        val id = params["id"]?.takeIf { it.isNotBlank() }
        val user = params["user"]?.takeIf { it.isNotBlank() }
        return when ("$screen:$op") {
            "settings:digest" -> Target("settings", "digest")
            "settings:interests" -> Target("settings", "interestsToggle")
            "settings:userInterests" -> user?.let { Target("settings", "user_$it") }
            "settings:listColumns" -> Target("settings", "listColumns")
            "spam:save" -> Target("spam", "spam")
            "team:user" -> user?.let { Target("team", "team_$it") }
            // Only the edition of what exists: adding ("Agregar...") keeps its button.
            "settings:stageSave" -> id?.let { Target("settings", "stage", mapOf("stage" to it)) }
            "settings:interestSave" -> id?.let { Target("settings", "interest", mapOf("interest" to it)) }
            "settings:fieldSave" -> id?.let { Target("settings", "customField", mapOf("field" to it)) }
            "settings:sectionSave" -> id?.let { Target("settings", "fieldSection", mapOf("section" to it)) }
            else -> null
        }
    }

    /**
     * The settings forms of [body] that save by themselves: each form whose button is one of [target]'s actions declares the same request as its autosave.
     * Done once for the whole screen so each form keeps its button as it was; no autosave while observing ("Ver como").
     */
    fun attach(body: List<UiNode>): List<UiNode> = body.map { node ->
        when (node) {
            is UiColumn -> node.copy(children = attach(node.children))
            is UiRow -> node.copy(children = attach(node.children))
            is UiGrid -> node.copy(children = attach(node.children))
            is UiCard -> node.copy(children = attach(node.children))
            is UiForm -> {
                val request = node.submit?.action as? UiRequest
                val screen = request?.route?.substringAfterLast('/')
                if (request != null && screen != null && node.autosave == null && target(screen, request.params["op"].orEmpty(), request.params)?.formId == node.id) {
                    node.copy(autosave = UiAutosave(save = request, mode = UiAutosaveMode.Edit).unlessObserving())
                } else node
            }
            else -> node
        }
    }

    internal fun run(request: CrmActionRequest, body: Map<String, String>): CrmAutosaveResult = with(request) {
        val target = target(screen, params["op"].orEmpty(), params) ?: return CrmAutosaveResult.Unsupported
        val read = { with(CrmAutosave) { formValues(target.screen, target.screenParams, target.formId) } }
        val form = with(CrmAutosave) { form(target.screen, target.screenParams, target.formId) }
        val current = form?.values.orEmpty()
        // The element is not there any more (deleted meanwhile): the screen then draws the form that ADDS, whose button carries no id.
        val drawnFor = (form?.submit?.action as? UiRequest)?.params?.get("id")
        if (current.isEmpty() || (target.screenParams.isNotEmpty() && drawnFor != params["id"])) return CrmAutosaveResult.Gone(tr("Este ajuste ya no esta disponible."))
        val merged = UiAutosaveProtocol.merge(current, UiAutosaveProtocol.fieldsOf(body), emptyMap(), ignore = current.keys + body.keys).values
        if (merged.filter { (key, value) -> current[key].orEmpty() != value }.isEmpty()) return CrmAutosaveResult.Saved(saved = false, values = current)
        val screenAfter = CrmScreenActions.run(tenant, permissions, serverMail, publicBase, screen, params - UiAutosaveProtocol.DraftKey + (Param to "1"), merged, identity, notifier)
        val notice = screenAfter.notice
        when (notice?.tone) {
            UiTone.Danger -> CrmAutosaveResult.Invalid(mapOf("" to notice.text))
            // A field or section saved whose name could not be translated is saved all the same: the note travels with the answer.
            UiTone.Warning -> if (notice.text.contains(CrmFieldTexts.untranslatedNote())) {
                CrmAutosaveResult.Saved(saved = true, values = read().ifEmpty { merged }, notice = notice)
            } else CrmAutosaveResult.Gone(notice.text)
            else -> CrmAutosaveResult.Saved(saved = true, values = read().ifEmpty { merged })
        }
    }
}
