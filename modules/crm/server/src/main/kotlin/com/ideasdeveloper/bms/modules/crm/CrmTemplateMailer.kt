package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.modules.crm.people.CrmGenericEmail
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.translation.TranslatorStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.sql.Connection
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.people.CrmContacts
import com.ideasdeveloper.bms.modules.crm.people.CrmNotify
import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmField
import com.ideasdeveloper.bms.modules.crm.api.CrmFieldType
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmLeadAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmTemplate
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.modules.crm.api.RenderedMail

data class SentMail(val to: String, val mail: RenderedMail)

/**
 * ENTRY POINT to send or render a template for a lead (CRM 0.24.0). Keep these signatures stable: the automations use them.
 *
 *   CrmTemplateMailer.render(tenant, templateId, leadId, extra = emptyMap(), http = CrmJavaHttp): RenderedMail
 *       Fills the template with the lead's data ({campo:key}, {cliente:key} included) and, when the template has
 *       "translate" on, translates it to the guest's language first. Never sends anything.
 *       Throws CrmValidationException when the template or the lead no longer exists.
 *
 *   CrmTemplateMailer.send(tenant, templateId, leadId, requestedBy = null, extra = emptyMap(), http = CrmJavaHttp): SentMail
 *       render + enqueue to the lead's email in the outbox (CrmNotify.enqueue, kind "template") + message in the
 *       conversation + activity of the lead (also the translation note when it failed). Throws CrmValidationException
 *       when the lead has no valid email.
 *
 * RenderedMail(subject, html, text, language, translated, note):
 *   language   = language the mail goes in (the guest's when translated, else the template's base language)
 *   translated = true when the text was translated
 *   note       = "No se pudo traducir: <motivo>" when the translation failed (the original is used), else null
 */
object CrmTemplateMailer {
    const val OutboxKind = "template"

    fun render(tenant: Connection, templateId: UUID, leadId: UUID, extra: Map<String, String> = emptyMap(), http: CrmHttp = CrmJavaHttp): RenderedMail {
        val template = CrmMail.templates(tenant).firstOrNull { it.id == templateId } ?: throw CrmValidationException("Esa plantilla ya no existe.")
        val lead = CrmRepository.lead(tenant, leadId) ?: throw CrmValidationException("Ese lead ya no existe.")
        return renderFor(tenant, template, lead, extra, http)
    }

    /** Same as [render] with the template and the lead already loaded. */
    fun renderFor(
        tenant: Connection, template: CrmTemplate, lead: CrmLead, extra: Map<String, String> = emptyMap(), http: CrmHttp = CrmJavaHttp,
        // false: only a translation already saved is used and nothing is requested from the translator (a preview, an agent).
        remote: Boolean = true,
    ): RenderedMail {
        val names = CrmNames(CrmRepository.users(tenant), CrmRepository.interests(tenant))
        val values = CrmInbox.templateValues(tenant, lead, names, CrmRepository.stages(tenant)) + dynamicValues(tenant, lead) + extra
        val settings = CrmTranslate.load(tenant)
        val guestLanguage = settings.languageField.takeIf { it.isNotEmpty() }?.let { guestValue(lead.customFields[it]) }
        // The translator is Core's (key of the company or of the server, daily limit, its own pause): [http] stays for the callers that pass it.
        return compose(
            template, values, guestLanguage, settings, if (remote) CrmTranslate.coreTranslator(tenant) else null, CrmTranslate.cache(tenant, template.id), remote,
            paused = { CrmTranslate.status(tenant) == TranslatorStatus.Paused },
        )
    }

    fun send(
        tenant: Connection, templateId: UUID, leadId: UUID, requestedBy: CrmActor? = null,
        extra: Map<String, String> = emptyMap(), http: CrmHttp = CrmJavaHttp,
    ): SentMail {
        val template = CrmMail.templates(tenant).firstOrNull { it.id == templateId } ?: throw CrmValidationException("Esa plantilla ya no existe.")
        val lead = CrmRepository.lead(tenant, leadId) ?: throw CrmValidationException("Ese lead ya no existe.")
        if (CrmGenericEmail.isGeneric(lead.email)) throw CrmValidationException(tr("El correo del lead esta por verificar: no se envia."))
        if (!CrmContacts.sendable(lead.email)) throw CrmValidationException("El lead no tiene un correo valido.")
        val mail = renderFor(tenant, template, lead, extra, http)
        val actor = requestedBy ?: CrmActor(null, "Automatizacion", com.ideasdeveloper.bms.server.activity.ActivityActor.automation("Plantilla ${template.name}"))
        // The email in the outbox, its message row (who sent which template to whom, never the body) and the history are saved together.
        CrmAudit.atomically(tenant) {
            CrmNotify.enqueue(tenant, OutboxKind, lead.email, mail.toEmail(), lead.id, replyTo = CrmMail.replyTo(tenant, actor.userId))
            CrmInbox.addMessage(tenant, lead.id, "out", "email", mail.subject, mail.text, null, "sent", "", actor.userId, actor.name, actor.activity, template = template.name, to = lead.email)
            val language = if (mail.translated) " (traducida al ${mail.language})" else ""
            CrmRepository.addActivity(tenant, lead.id, "item", "Plantilla ${template.name} enviada a ${lead.email}$language.", actor, audit = CrmLeadAudit.None)
            mail.note?.let { CrmRepository.addActivity(tenant, lead.id, "item", "${template.name}: $it", actor) }
        }
        return SentMail(lead.email, mail)
    }

    /**
     * Fills [template] with [values] (translated first when the template asks for it and the guest's language is
     * known and differs from the base one). Pure: the database only comes in through [cache].
     */
    fun compose(
        template: CrmTemplate,
        values: Map<String, String>,
        guestLanguage: String?,
        settings: CrmTranslationSettings,
        translator: CrmTranslator?,
        cache: CrmTranslationCache?,
        // false: never call the translator; without a saved translation the base language goes out and [RenderedMail.note] says so.
        remote: Boolean = true,
        // Whether Core's translator is resting after a failure of the provider (asked only when a translation is needed).
        paused: () -> Boolean = { false },
    ): RenderedMail {
        val target = CrmTranslate.resolveLanguage(guestLanguage, settings.languageMap)
        var subject = template.subject
        var body = template.body
        var translated = false
        var note: String? = null
        if (template.translate && target != null && !CrmTranslate.sameLanguage(target, template.baseLanguage)) {
            val hash = CrmTranslate.contentHash(template.subject, template.body, template.baseLanguage)
            val hit = cache?.get(target, hash)
            if (hit != null) {
                subject = hit.first
                body = hit.second
                translated = true
            } else if (!remote) {
                note = "Sin traduccion guardada al idioma $target: se envia en el idioma base (${template.baseLanguage})."
            } else if (translator == null) {
                note = "No se pudo traducir: configura el traductor en Integraciones > Traduccion."
            } else if (paused()) {
                // A translator that just failed is not called again for a while: the original goes out at once.
                note = "No se pudo traducir: el traductor fallo hace poco; se envio el original."
            } else {
                try {
                    val result = CrmTranslate.translateTemplate(translator, template.subject, template.body, template.baseLanguage, target)
                    subject = result.first
                    body = result.second
                    translated = true
                    // A failed cache write must not stop the email.
                    runCatching { cache?.put(target, hash, subject, body) }
                } catch (failure: CrmTranslateException) {
                    note = "No se pudo traducir: ${failure.message}"
                } catch (failure: Exception) {
                    note = "No se pudo traducir: error inesperado"
                }
            }
        }
        val email = CrmMail.render(subject, body, values)
        return RenderedMail(email.subject, email.html, email.text, if (translated) target!! else template.baseLanguage, translated, note)
    }

    /** First value of a list; the text of any other value; "" when empty. */
    fun guestValue(value: JsonElement?): String = when (value) {
        null -> ""
        is JsonArray -> value.firstOrNull()?.let { CrmFields.display(it) }.orEmpty()
        else -> CrmFields.display(value)
    }

    /** Values of {campo:key} and {cliente:key} for a lead, shown as in the lead detail (lists with commas, Si / No). */
    fun dynamicValues(tenant: Connection, lead: CrmLead): Map<String, String> {
        val customer = tenant.prepareStatement("SELECT flexible_attributes::text FROM customers WHERE id = ?").use { query ->
            query.setObject(1, lead.customerId)
            query.executeQuery().use { rows -> if (rows.next()) CrmFields.parseStored(rows.getString(1)) else JsonObject(emptyMap()) }
        }
        return dynamicValues(lead.customFields, CrmFields.all(tenant), customer, CrmImportTargets.customerFields(tenant))
    }

    fun dynamicValues(leadFields: JsonObject, definitions: List<CrmField>, customerAttributes: JsonObject, customerDefinitions: List<CustomerField>): Map<String, String> = buildMap {
        // Files hold ids of attachments: not text.
        definitions.filter { it.type != CrmFieldType.Files && it.type != CrmFieldType.Button }.forEach { put("campo:${it.key}", CrmFields.display(leadFields[it.key])) }
        customerDefinitions.forEach { put("cliente:${it.key}", CrmFields.display(customerAttributes[it.key])) }
    }

    /** Lines "{variable} - description" for the editor: the fixed ones, then one per custom field and customer field. */
    fun variableHelp(fields: List<CrmField>, customerFields: List<CustomerField>): String =
        (CrmMail.placeholders.entries.map { (key, label) -> "{$key} - ${tr(label)}" } +
            fields.filter { it.type != CrmFieldType.Files && it.type != CrmFieldType.Button }.map { tr("{campo:{0}} - Campo del lead: {1}", it.key, it.label) } +
            customerFields.map { tr("{cliente:{0}} - Campo del cliente: {1}", it.key, it.label) }).joinToString("\n")
}
