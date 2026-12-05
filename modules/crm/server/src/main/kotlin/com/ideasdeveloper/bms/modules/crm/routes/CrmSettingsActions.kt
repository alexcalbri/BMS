package com.ideasdeveloper.bms.modules.crm.routes

import com.ideasdeveloper.bms.modules.crm.fields.CrmFieldTexts

import com.ideasdeveloper.bms.modules.crm.CrmReservationNames
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiScreen
import com.ideasdeveloper.bms.ui.UiTone
import com.ideasdeveloper.bms.modules.crm.screens.CrmAdminScreens
import com.ideasdeveloper.bms.modules.crm.screens.CrmListColumns
import com.ideasdeveloper.bms.modules.crm.screens.CrmAutomationScreens
import com.ideasdeveloper.bms.modules.crm.automation.CrmAutomationStore
import com.ideasdeveloper.bms.modules.crm.CrmExit
import com.ideasdeveloper.bms.modules.crm.screens.CrmExitScreens
import com.ideasdeveloper.bms.modules.crm.CrmFieldSections
import com.ideasdeveloper.bms.modules.crm.CrmFields
import com.ideasdeveloper.bms.modules.crm.CrmForms
import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.CrmMail
import com.ideasdeveloper.bms.modules.crm.people.CrmNotify
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.modules.crm.CrmScreens
import com.ideasdeveloper.bms.modules.crm.mail.CrmSpam
import com.ideasdeveloper.bms.modules.crm.CrmStay
import com.ideasdeveloper.bms.modules.crm.CrmTemplateMailer
import com.ideasdeveloper.bms.modules.crm.CrmTemplates
import com.ideasdeveloper.bms.modules.crm.mail.CrmTexts
import com.ideasdeveloper.bms.modules.crm.CrmTriggerType
import com.ideasdeveloper.bms.modules.crm.people.CrmUserSettings
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
/** Las acciones de pantalla de la configuracion (etapas, intereses, campos, plantillas, correo, spam, equipo y automatizaciones); [handle] devuelve nulo si la accion no es de este grupo. */
internal object CrmSettingsActions {
    fun handle(request: CrmActionRequest, key: String): UiScreen? = with(request) {
        when (key) {
            "automations:save" -> {
                val saved = try {
                    CrmAutomationScreens.save(context, uuid("automation"), values)
                } catch (failure: CrmValidationException) {
                    return show("automations", UiNotice(failure.message.orEmpty(), UiTone.Danger), params - "op", values)
                }
                show("automations", UiNotice(saved.message, if (saved.warning) UiTone.Warning else UiTone.Success), emptyMap())
            }
            "automations:toggle" -> {
                val automation = uuid("automation")?.let { CrmAutomationStore.find(tenant, it) }
                    ?: return show("automations", UiNotice(tr("Esa automatizacion ya no existe."), UiTone.Warning), emptyMap())
                val saved = try {
                    CrmAutomationScreens.setEnabled(context, automation, params["enabled"] == "true")
                } catch (failure: CrmValidationException) {
                    return show("automations", UiNotice(failure.message.orEmpty(), UiTone.Danger), emptyMap())
                }
                show("automations", UiNotice(saved.message, if (saved.warning) UiTone.Warning else UiTone.Success), emptyMap())
            }
            "automations:delete" -> {
                val deleted = uuid("automation")?.let { CrmAutomationStore.delete(tenant, it, actor.activity) } == true
                show("automations", UiNotice(if (deleted) tr("Automatizacion eliminada.") else tr("Esa automatizacion ya no existe."), if (deleted) UiTone.Success else UiTone.Warning), emptyMap())
            }
            "automations:welcomeOff" -> {
                CrmHost.setWelcomeEnabled(tenant, false, actor.activity)
                show("automations", UiNotice(tr("Bienvenida de {0} apagada: solo saldra el correo de tus automatizaciones.", CrmReservationNames.system()), UiTone.Success), emptyMap())
            }
            "mail:save" -> {
                val merged = try {
                    CrmMail.merge(CrmMail.load(tenant), values)
                } catch (failure: CrmValidationException) {
                    return show("mail", UiNotice(failure.message.orEmpty(), UiTone.Danger), emptyMap(), values)
                }
                CrmMail.save(tenant, merged, actor.activity)
                show("mail", UiNotice(tr("Correo guardado."), UiTone.Success), emptyMap())
            }
            "templates:save" -> {
                val name = try {
                    CrmMail.saveTemplate(tenant, uuid("id"), values, actor.activity)
                } catch (failure: CrmValidationException) {
                    return show("templates", UiNotice(failure.message.orEmpty(), UiTone.Danger), params - "op", values)
                }
                show("templates", UiNotice(tr("Plantilla {0} guardada.", name), UiTone.Success), emptyMap())
            }
            "templates:preview" -> {
                // Preview of a template for a lead the user can see (translated when the template asks for it).
                val template = uuid("id")?.let { id -> CrmMail.templates(tenant).firstOrNull { it.id == id } }
                    ?: return show("templates", UiNotice(tr("Esa plantilla ya no existe."), UiTone.Warning), emptyMap())
                val back = mapOf("template" to template.id.toString())
                val lead = CrmAdminScreens.previewLead(context, values["previewLead"].orEmpty())
                    ?: return show("templates", UiNotice(tr("Elige un lead para la vista previa."), UiTone.Warning), back, values)
                val mail = CrmTemplateMailer.renderFor(tenant, template, lead)
                show("templates", UiNotice(CrmAdminScreens.previewText(template, lead, mail), if (mail.note == null) UiTone.Success else UiTone.Warning), back, values)
            }
            "templates:delete" -> {
                val deleted = uuid("id")?.let { CrmMail.deleteTemplate(tenant, it, actor.activity) } == true
                show("templates", UiNotice(if (deleted) tr("Plantilla eliminada.") else tr("Esa plantilla ya no existe."), if (deleted) UiTone.Success else UiTone.Warning), emptyMap())
            }
            "spam:save" -> {
                val settings = try {
                    CrmSpam.parse(values)
                } catch (failure: CrmValidationException) {
                    return show("spam", UiNotice(failure.message.orEmpty(), UiTone.Danger), emptyMap(), values)
                }
                CrmSpam.save(tenant, settings, actor.activity)
                show("spam", UiNotice(tr("Reglas anti-spam guardadas."), UiTone.Success), emptyMap())
            }
            "team:user" -> {
                val user = uuid("user")?.let { id -> context.users.firstOrNull { it.id == id } }
                    ?: return show("team", UiNotice(tr("Ese usuario ya no tiene acceso al CRM."), UiTone.Warning), emptyMap())
                CrmNotify.saveUserSettings(
                    tenant,
                    CrmUserSettings(
                        user.id, values["email"].orEmpty().trim(), values["notifyNewLeads"] == "true",
                        values["notifyAssigned"] == "true", values["dailyDigest"] == "true",
                        // Not sent (an old form): keeps what was saved instead of turning it off.
                        values["notifyMentioned"]?.let { it == "true" } ?: CrmNotify.userSettings(tenant)[user.id]?.notifyMentioned ?: true,
                        notifyNewMessage = values["notifyNewMessage"]?.let { it == "true" } ?: CrmNotify.userSettings(tenant)[user.id]?.notifyNewMessage ?: true,
                        notifyFollowUp = values["notifyFollowUp"]?.let { it == "true" } ?: CrmNotify.userSettings(tenant)[user.id]?.notifyFollowUp ?: true,
                    ),
                    actor.activity, user.name,
                )
                show("team", UiNotice(tr("Avisos de {0} guardados.", user.name), UiTone.Success), emptyMap())
            }
            "settings:digest", "team:digest" -> {
                val hour = values["digestHour"].orEmpty().trim().toIntOrNull()?.takeIf { it in 0..23 }
                    ?: return show("settings", UiNotice(tr("La hora debe ser un numero entre 0 y 23."), UiTone.Danger), emptyMap())
                CrmNotify.setDigestHour(tenant, hour, actor.activity)
                show("settings", UiNotice(tr("El resumen diario se enviara a las {0}:00.", hour), UiTone.Success), emptyMap())
            }
            "settings:exitSave" -> {
                val config = try {
                    CrmExitScreens.parse(context, values)
                } catch (failure: CrmValidationException) {
                    return show("automations", UiNotice(failure.message.orEmpty(), UiTone.Danger), params - "op", values)
                }
                // Turning it on archives every lead already past its check-out: ask first.
                val pending = CrmExit.pendingOnActivation(tenant, CrmExit.load(tenant), config, java.time.Instant.now())
                if (pending > 0 && values["exitConfirm"] != "true") {
                    return show(
                        "automations",
                        UiNotice(tr("Al activar se archivaran {0} leads con salida vencida. Marca la confirmacion y guarda de nuevo.", pending), UiTone.Warning),
                        params - "op", values + ("exitConfirm" to "false"),
                    )
                }
                CrmExit.save(tenant, config, actor.activity)
                show("automations", UiNotice(if (config.enabled) tr("Automatizacion de salida guardada.") else tr("Automatizacion de salida desactivada."), UiTone.Success), emptyMap())
            }
            "settings:listColumns" -> {
                CrmListColumns.save(tenant, CrmListColumns.parse(context, values), actor.activity)
                show("settings", UiNotice(tr("Orden de columnas guardado."), UiTone.Success), emptyMap())
            }
            "settings:listColumnsReset" -> {
                CrmListColumns.save(tenant, emptyList(), actor.activity)
                show("settings", UiNotice(tr("Orden de columnas restablecido."), UiTone.Success), emptyMap())
            }
            "settings:interests" -> {
                val enabled = values["enabled"] == "true"
                CrmRepository.setInterestsEnabled(tenant, enabled, actor.activity)
                show("settings", UiNotice(if (enabled) tr("Intereses activados.") else tr("Intereses desactivados: todos los usuarios del CRM ven todos los leads."), UiTone.Success), emptyMap())
            }
            "settings:interestSave" -> {
                val name = try {
                    CrmForms.parseInterestName(values)
                } catch (failure: CrmValidationException) {
                    return show("settings", UiNotice(failure.message.orEmpty(), UiTone.Danger), params - "op", values)
                }
                if (context.interests.any { it.name.equals(name, ignoreCase = true) && it.id != uuid("id") }) {
                    return show("settings", UiNotice(tr("Ya existe el interes {0}.", name), UiTone.Danger), params - "op", values)
                }
                CrmRepository.saveInterest(tenant, uuid("id"), name, actor.activity)
                show("settings", UiNotice(tr("Interes {0} guardado.", name), UiTone.Success), emptyMap())
            }
            "settings:interestDelete" -> {
                val deleted = uuid("id")?.let { CrmRepository.deleteInterest(tenant, it, actor.activity) } == true
                show("settings", UiNotice(if (deleted) tr("Interes eliminado; sus leads estan en Recepcion.") else tr("Ese interes ya no existe."), if (deleted) UiTone.Success else UiTone.Warning), emptyMap())
            }
            "settings:userInterests" -> {
                val user = uuid("user")?.let { id -> context.users.firstOrNull { it.id == id } }
                    ?: return show("settings", UiNotice(tr("Ese usuario ya no tiene acceso al CRM."), UiTone.Warning), emptyMap())
                val chosen = context.interests.filter { values[it.id.toString()] == "true" }.map { it.id }.toSet()
                CrmRepository.setUserInterests(tenant, user.id, chosen, actor.activity, user.name)
                show("settings", UiNotice(tr("Intereses de {0} guardados.", user.name), UiTone.Success), emptyMap())
            }
            "settings:stageSave" -> {
                val input = try {
                    CrmForms.parseStage(values)
                } catch (failure: CrmValidationException) {
                    return show("settings", UiNotice(failure.message.orEmpty(), UiTone.Danger), params - "op", values)
                }
                if (context.stages.any { it.name.equals(input.name, ignoreCase = true) && it.id != uuid("id") }) {
                    return show("settings", UiNotice(tr("Ya existe la etapa {0}.", input.name), UiTone.Danger), params - "op", values)
                }
                CrmRepository.saveStage(tenant, uuid("id"), input, actor.activity)
                // Manual translations of the name: written ones win over the provider; an emptied one goes back to automatic.
                CrmTexts.otherLanguages(permissions.companyCode).forEach { language ->
                    CrmTexts.saveManual(tenant, input.name, language, values["${CrmScreens.StageTranslationPrefix}$language"].orEmpty(), actor.activity)
                }
                show("settings", UiNotice(tr("Etapa {0} guardada.", input.name), UiTone.Success), emptyMap())
            }
            "settings:fieldSave" -> {
                // Saved by the autosave while the person types: no provider (see CrmFieldTexts.envWithoutProvider).
                val autosave = params[CrmSettingsAutosave.Param] == "1"
                val editing = uuid("id")?.let { id -> context.fields.firstOrNull { it.id == id } }
                if (uuid("id") != null && editing == null) return show("settings", UiNotice(tr("Ese campo ya no existe."), UiTone.Warning), emptyMap())
                var untranslated = false
                val field = try {
                    CrmFields.save(
                        tenant, editing?.id,
                        CrmFields.parseDefinition(
                            values, editing, context.sections, CrmMail.templates(tenant),
                            CrmAutomationStore.all(tenant).filter { it.trigger.type == CrmTriggerType.Manual },
                            if (autosave) CrmFieldTexts.envWithoutProvider(tenant, permissions.companyCode) else CrmFieldTexts.env(tenant, permissions.companyCode),
                        ).also { untranslated = it.untranslated && !autosave },
                        context.fields,
                        actor.activity,
                    )
                } catch (failure: CrmValidationException) {
                    return show("settings", UiNotice(failure.message.orEmpty(), UiTone.Danger), params - "op", values)
                }
                if (untranslated) return show("settings", UiNotice(tr("Campo {0} guardado. {1}", field.label, CrmFieldTexts.untranslatedNote()), UiTone.Warning), emptyMap())
                show("settings", UiNotice(tr("Campo {0} guardado.", field.label), UiTone.Success), emptyMap())
            }
            "settings:sectionSave" -> {
                val autosave = params[CrmSettingsAutosave.Param] == "1"
                val id = uuid("id")
                var untranslated = false
                val section = try {
                    CrmFieldSections.save(
                        tenant, id, CrmFieldSections.parse(
                            values, context.sections, id,
                            if (autosave) CrmFieldTexts.envWithoutProvider(tenant, permissions.companyCode) else CrmFieldTexts.env(tenant, permissions.companyCode),
                        ).also { untranslated = it.untranslated && !autosave },
                        context.sections, actor.activity,
                    )
                } catch (failure: CrmValidationException) {
                    return show("settings", UiNotice(failure.message.orEmpty(), UiTone.Danger), params - "op", values)
                }
                if (untranslated) return show("settings", UiNotice(tr("Seccion {0} guardada. {1}", section.name, CrmFieldTexts.untranslatedNote()), UiTone.Warning), emptyMap())
                show("settings", UiNotice(tr("Seccion {0} guardada.", section.name), UiTone.Success), emptyMap())
            }
            "settings:sectionDelete" -> {
                val section = uuid("id")?.let { id -> context.sections.firstOrNull { it.id == id } }
                    ?: return show("settings", UiNotice(tr("Esa seccion ya no existe."), UiTone.Warning), emptyMap())
                try {
                    CrmFieldSections.delete(tenant, section, actor.activity)
                } catch (failure: CrmValidationException) {
                    return show("settings", UiNotice(failure.message.orEmpty(), UiTone.Danger), emptyMap())
                }
                show("settings", UiNotice(tr("Seccion {0} eliminada; sus campos pasaron a {1}.", section.name, context.fieldTexts.section(CrmFieldSections.home(context.sections))), UiTone.Success), emptyMap())
            }
            "settings:sectionMove" -> {
                val moved = uuid("id")?.let { CrmFieldSections.move(tenant, context.sections, it, params["dir"] == "up", actor.activity) } == true
                show("settings", UiNotice(if (moved) tr("Orden de las secciones guardado.") else tr("Esa seccion no se puede mover ahi (Datos del cliente va siempre primero)."), if (moved) UiTone.Success else UiTone.Warning), emptyMap())
            }
            "settings:fieldDelete" -> {
                val field = uuid("id")?.let { id -> context.fields.firstOrNull { it.id == id } }
                    ?: return show("settings", UiNotice(tr("Ese campo ya no existe."), UiTone.Warning), emptyMap())
                val lost = CrmFields.delete(tenant, field, actor.activity)
                show("settings", UiNotice(tr("Campo {0} eliminado.{1}", field.label, CrmStay.lostNote(lost)), if (lost > 0) UiTone.Warning else UiTone.Success), emptyMap())
            }
            "settings:stageDelete" -> {
                val id = uuid("id") ?: return show("settings", UiNotice(tr("Etapa invalida."), UiTone.Danger), emptyMap())
                if (context.stages.size <= 1) return show("settings", UiNotice(tr("El pipeline necesita al menos una etapa."), UiTone.Warning), emptyMap())
                val deleted = CrmRepository.deleteStage(tenant, id, actor.activity)
                show("settings", UiNotice(if (deleted) tr("Etapa eliminada.") else tr("Esa etapa ya no existe."), if (deleted) UiTone.Success else UiTone.Warning), emptyMap())
            }
            "settings:template" -> {
                val template = CrmTemplates.find(params["template"].orEmpty()) ?: return show("settings", UiNotice(tr("Plantilla desconocida."), UiTone.Danger), emptyMap())
                CrmRepository.applyTemplate(tenant, template, actor.activity)
                show("settings", UiNotice(tr("Etapas de {0} aplicadas.", template.label), UiTone.Success), emptyMap())
            }
            else -> null
        }
    }
}
