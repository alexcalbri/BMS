package com.ideasdeveloper.bms.modules.crm.leads

import com.ideasdeveloper.bms.modules.crm.CrmScreens
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.ui.UiAutosave
import com.ideasdeveloper.bms.ui.UiAutosaveMode
import com.ideasdeveloper.bms.ui.UiRequest

/** Where the automatic save of the lead form of an existing lead goes (the same request as its button, with the assigned users and the texts [shown] in the reader's language the form was drawn with). */
internal object CrmLeadAutosave {
    /** [created]: the lead was just created by the automatic save: leaving the form also sends "done" (the notices of a new lead go out then). */
    fun config(lead: CrmLead, created: Boolean, shown: Map<String, String> = emptyMap()): UiAutosave {
        val id = mapOf("id" to lead.id.toString())
        return UiAutosave(
            save = UiRequest(CrmScreens.UiRoute + "/lead", params = id + ("op" to "save") + (CrmScreens.OwnersBeforeKey to lead.ownerUserIds.joinToString(",")) + shown, formId = "lead"),
            mode = UiAutosaveMode.Edit,
            done = if (created) UiRequest(CrmScreens.UiRoute + "/lead", params = id + ("op" to "autosaveDone")) else null,
        )
    }
}
