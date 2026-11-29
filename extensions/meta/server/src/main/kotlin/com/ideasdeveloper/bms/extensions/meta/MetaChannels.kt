package com.ideasdeveloper.bms.extensions.meta

import com.ideasdeveloper.bms.modules.crm.api.CrmChannel
import com.ideasdeveloper.bms.modules.crm.api.CrmChannelContext
import com.ideasdeveloper.bms.modules.crm.api.CrmChannelException
import com.ideasdeveloper.bms.modules.crm.api.CrmEmail
import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.server.i18n.tr

/**
 * Canales de respuesta de Meta (WhatsApp, Messenger e Instagram). El CRM los lista (CrmChannelProvider) y el envio y los ajustes los
 * hace esta extension. Sin la extension activa en la empresa, ningun canal esta disponible.
 */
object CrmWhatsAppChannel : CrmChannel {
    override val id = "whatsapp"
    override val label = "WhatsApp"

    override fun unavailable(context: CrmChannelContext, lead: CrmLead): String? = when {
        CrmHost.extensionInactiveReason(context.tenant, MetaExtensionId) != null -> inactiveMessage()
        !CrmMeta.loadIfInstalled(context.tenant).whatsAppReady -> tr("Configura WhatsApp en Integraciones.")
        CrmHost.normalizePhone(lead.phone).isEmpty() -> tr("El lead no tiene un telefono valido.")
        else -> null
    }

    override fun send(context: CrmChannelContext, lead: CrmLead, email: CrmEmail): String? = try {
        CrmHost.extensionInactiveReason(context.tenant, MetaExtensionId)?.let { throw CrmMetaException(it) }
        CrmMeta.sendWhatsApp(CrmMeta.loadIfInstalled(context.tenant), CrmHost.normalizePhone(lead.phone).removePrefix("+"), email.text)
    } catch (failure: CrmMetaException) {
        logIfActive(context.tenant, "wa_envio_error", failure.message.orEmpty())
        throw CrmChannelException(failure.message.orEmpty())
    }
}

class CrmPageChannel(override val id: String, override val label: String) : CrmChannel {
    override fun unavailable(context: CrmChannelContext, lead: CrmLead): String? {
        val settings = CrmMeta.loadIfInstalled(context.tenant)
        return when {
            CrmHost.extensionInactiveReason(context.tenant, MetaExtensionId) != null -> inactiveMessage()
            !settings.ready(id) -> if (settings.sharedTokens) tr("Conecta la pagina de Facebook en Integraciones.") else tr("Configura el token de {0} en Integraciones.", label)
            CrmHost.inboxIdentity(context.tenant, lead.customerId, id) == null -> tr("El lead no ha escrito por {0}.", label)
            else -> null
        }
    }

    override fun send(context: CrmChannelContext, lead: CrmLead, email: CrmEmail): String? {
        val recipient = CrmHost.inboxIdentity(context.tenant, lead.customerId, id) ?: throw CrmChannelException(tr("El lead no ha escrito por {0}.", label))
        return try {
            CrmHost.extensionInactiveReason(context.tenant, MetaExtensionId)?.let { throw CrmMetaException(it) }
            CrmMeta.sendPage(CrmMeta.loadIfInstalled(context.tenant), recipient, email.text, id).also { CrmMeta.log(context.tenant, "enviado", "$label $recipient") }
        } catch (failure: CrmMetaException) {
            logIfActive(context.tenant, "envio_error", "$label: ${failure.message}")
            throw CrmChannelException(failure.message.orEmpty())
        }
    }
}

// The message the CRM gives when the extension is not active in the company.
private fun inactiveMessage(): String = com.ideasdeveloper.bms.modules.crm.api.CrmExtensions.inactiveMessage(MetaExtensionId)

// The log lives in the tables of the extension: where it is not active in the company there may be none, and nothing is written.
private fun logIfActive(tenant: java.sql.Connection, event: String, detail: String) {
    if (CrmHost.extensionInactiveReason(tenant, MetaExtensionId) == null) CrmMeta.log(tenant, event, detail)
}
