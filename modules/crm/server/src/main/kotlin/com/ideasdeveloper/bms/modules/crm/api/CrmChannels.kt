package com.ideasdeveloper.bms.modules.crm.api

import com.ideasdeveloper.bms.server.mail.SmtpSettings
import java.sql.Connection

class CrmChannelException(message: String) : Exception(message)

/** A channel the CRM can reply through. Channel integrations register themselves in [CrmChannels]. */
interface CrmChannel {
    val id: String
    val label: String

    // Why the lead cannot be reached on this channel, or null when it can.
    fun unavailable(context: CrmChannelContext, lead: CrmLead): String?

    // Sends the message and returns the channel's message id when it gives one.
    fun send(context: CrmChannelContext, lead: CrmLead, email: CrmEmail): String?
}

class CrmChannelContext(val tenant: Connection, val serverMail: SmtpSettings?)
