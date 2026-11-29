package com.ideasdeveloper.bms.modules.crm.routes

import com.ideasdeveloper.bms.server.notifications.ModuleNotifier
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.mail.SmtpSettings
import com.ideasdeveloper.bms.server.modules.UserIdentity
import com.ideasdeveloper.bms.ui.UiNotice
import java.sql.Connection
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.screens.CrmAdminScreens
import com.ideasdeveloper.bms.modules.crm.api.CrmChannel
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.modules.crm.CrmScreens

/** Lo que una accion de pantalla del CRM necesita de la peticion: la empresa, quien actua y los parametros; el resto del CRM la recibe ya resuelta. */
internal class CrmActionRequest(
    val tenant: Connection,
    val permissions: ModulePermissions,
    val serverMail: SmtpSettings?,
    val publicBase: String,
    val screen: String,
    val params: Map<String, String>,
    val values: Map<String, String>,
    val identity: UserIdentity?,
    val notifier: ModuleNotifier,
) {
    val context = CrmScreens.Context.load(tenant, permissions, serverMail, publicBase)
    val actor = CrmRepository.actor(tenant, permissions, identity)

    fun show(target: String, notice: UiNotice, targetParams: Map<String, String> = params - "op", submitted: Map<String, String>? = null) =
        CrmScreens.build(target, CrmScreens.Context.load(tenant, permissions, serverMail, publicBase), targetParams, notice, submitted)

    fun uuid(key: String) = params[key]?.let { runCatching { UUID.fromString(it) }.getOrNull() }

    // Inside the user's scope: what EVERY action that changes a lead asks. A lead seen only through a mention is not here.
    fun visibleLead(key: String) = uuid(key)?.let { CrmRepository.lead(tenant, it) }?.takeIf { context.scope.canSee(it.interestId, it.ownerUserIds) }

    // Scope or an active mention: only to read the lead and add notes.
    fun readableLead(key: String) = uuid(key)?.let { CrmRepository.lead(tenant, it) }?.takeIf { context.readAccess(it).canRead }

        // The template chosen in the reply form and who an email goes to, for the activity log of the message (never its text).
        fun chosenTemplate(values: Map<String, String>): String? = values["template"]?.takeIf { it.isNotBlank() && it != CrmAdminScreens.NoTemplate }

        fun recipient(channel: CrmChannel, lead: CrmLead): String? = lead.email.takeIf { channel.id == "email" && it.isNotBlank() }

}
