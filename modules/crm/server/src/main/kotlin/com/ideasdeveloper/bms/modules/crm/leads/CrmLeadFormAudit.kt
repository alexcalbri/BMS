package com.ideasdeveloper.bms.modules.crm.leads

import com.ideasdeveloper.bms.modules.crm.CrmFields
import com.ideasdeveloper.bms.modules.crm.CrmLeadInput
import com.ideasdeveloper.bms.modules.crm.CrmNames
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmField
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.server.activity.ActivityChange

/**
 * What the company activity log records when the lead form is saved. Internal to the CRM: it works with the CRM's own input types
 * ([CrmLeadInput], [CrmNames]), which are not part of `crm.api`.
 */
internal object CrmLeadFormAudit {
    /** Old → new of the fields of the lead form (the stage and the assigned users have their own rows). */
    fun leadChanges(lead: CrmLead, input: CrmLeadInput, fields: List<CrmField>, names: CrmNames?): List<ActivityChange> {
        val before = mapOf(
            "name" to lead.name, "email" to lead.email, "phone" to lead.phone, "interest" to names?.interest(lead.interestId),
            "source" to lead.source, "language" to lead.language, "message" to lead.message, "details" to lead.details,
            "estimatedValue" to lead.estimatedValue, "followUpOn" to lead.followUpOn,
        )
        val after = mapOf(
            "name" to input.name, "email" to input.email, "phone" to input.phone, "interest" to names?.interest(input.interestId),
            "source" to input.source, "language" to input.language, "message" to input.message, "details" to input.details,
            "estimatedValue" to input.estimatedValue, "followUpOn" to input.followUpOn,
        )
        val labels = CrmAudit.LeadLabels.filterKeys { it != "stage" && it != "owners" && (names != null || it != "interest") }
        return CrmAuditRules.leadDiff(before, after, labels) + CrmFields.activityChanges(fields, lead.customFields, CrmFields.merge(lead.customFields, input.custom))
    }
}
