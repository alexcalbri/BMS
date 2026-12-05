package com.ideasdeveloper.bms.modules.crm.routes

import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.notifications.ModuleNotifier
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.mail.SmtpSettings
import com.ideasdeveloper.bms.server.modules.UserIdentity
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiScreen
import com.ideasdeveloper.bms.ui.UiTone
import java.sql.Connection
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensions
import com.ideasdeveloper.bms.modules.crm.CrmScreenProviders
import com.ideasdeveloper.bms.modules.crm.CrmModuleExtensions
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionActionResult
import com.ideasdeveloper.bms.modules.crm.api.CrmIntegrationProvider
import com.ideasdeveloper.bms.modules.crm.api.CrmLeadProvider
import com.ideasdeveloper.bms.modules.crm.providers.CrmProviderGuard
import com.ideasdeveloper.bms.modules.crm.CrmScreens
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.modules.crm.importing.CrmImportSources
/**
 * Los nombres de operacion que el CRM atiende por si mismo en la ficha del lead y en Integraciones: una extension no puede declarar uno
 * (`leadOps`, `integrationOps`) para atenderlo ella, ni para saltarse el permiso que el CRM pide a esa operacion.
 */
internal object CrmOwnOps {
    val lead = setOf(
        "save", "restore", "note", "unmention", "send", "approve", "discard", "button", "reviewed", "itemStatus", "itemRemove", "itemSold",
        "itemManual", "delete", "autosaveDone",
    )
    val integrations = setOf("staySave", "translationSave")
}

/** Las acciones de las pantallas del CRM: primero las de las extensiones y las fuentes de importacion, despues las de cada grupo. */
object CrmScreenActions {
    fun run(
        tenant: Connection,
        permissions: ModulePermissions,
        serverMail: SmtpSettings?,
        publicBase: String,
        screen: String,
        params: Map<String, String>,
        values: Map<String, String>,
        identity: UserIdentity?,
        notifier: ModuleNotifier,
    ): UiScreen = CrmActionRequest(tenant, permissions, serverMail, publicBase, screen, params, values, identity, notifier).dispatch()

    private fun CrmActionRequest.dispatch(): UiScreen {
        val op = params["op"].orEmpty()
        // Every integration action belongs to the extension that declares its op, which must be active in the company (saving settings included).
        // An extension never takes an operation of the CRM itself (its own names are reserved: it would skip the CRM's checks).
        if (screen == "integrations" && op !in CrmOwnOps.integrations) CrmModuleExtensions.integrationProviders().firstOrNull { op in guarded(it.extensionId, "integrationOps", emptySet()) { it.integrationOps } }?.let { return integration(it, op) }
        // The operations of the lead card that an extension attends ("lead:reserve").
        if (screen == "lead" && op !in CrmOwnOps.lead) CrmModuleExtensions.leadProviders().firstOrNull { op in guarded(it.extensionId, "leadOps", emptySet()) { it.leadOps } }?.let { provider ->
            leadOperation(provider, op)?.let { return it }
        }
        return try {
            // Las pantallas de una extension: la accion la atiende su proveedor (con la extension activa en la empresa).
            CrmScreenProviders.section(screen)?.let { (provider, _) ->
                CrmExtensions.inactive(tenant, provider.extensionId)?.let { return show(screen, UiNotice(it, UiTone.Warning), emptyMap()) }
                val result = try {
                    provider.action(context, actor, screen, op, params, values)
                } catch (e: CrmValidationException) {
                    throw e
                } catch (e: Throwable) {
                    if (!CrmProviderGuard.isolates(e)) throw e
                    CrmProviderGuard.report(provider.extensionId, "action", e)
                    return show(screen, UiNotice(tr("No se pudo completar la accion."), UiTone.Danger), emptyMap())
                }
                return finish(screen, result)
            }
            // Las acciones propias de las fuentes externas de importacion (las trae su extension) las atiende la fuente.
            if (screen == "import") {
                CrmImportSources.action(tenant, op, values, actor.userId, actor.activity)?.let { result ->
                    return show(result.screen, UiNotice(result.message, result.tone), result.params)
                }
            }
            val key = "$screen:${params["op"]}"
            CrmLeadActions.handle(this, key) ?: CrmSettingsActions.handle(this, key) ?: CrmIntegrationActions.handle(this, key)
                ?: show(screen, UiNotice(tr("Accion desconocida."), UiTone.Danger))
        } catch (failure: CrmValidationException) {
            show(screen, UiNotice(failure.message.orEmpty(), UiTone.Danger))
        }
    }

    private inline fun <T> guarded(extensionId: String, part: String, fallback: T, block: () -> T): T = CrmProviderGuard.call(extensionId, part, fallback, block)

    /** The screen a provider's answer leads to; if the user cannot open it, the one of the action stays with the notice. */
    private fun CrmActionRequest.finish(from: String, result: CrmExtensionActionResult): UiScreen {
        // Si la extension manda a una pantalla que el usuario no puede abrir, se queda en la de la accion con el aviso.
        if (!CrmScreens.canOpen(result.screen, permissions)) {
            return show(from, result.notice ?: UiNotice(tr("Listo."), UiTone.Success), params - "op")
        }
        return show(result.screen, result.notice ?: UiNotice(tr("Listo."), UiTone.Success), result.params, result.submitted)
    }

    private fun CrmActionRequest.integration(provider: CrmIntegrationProvider, op: String): UiScreen {
        CrmExtensions.inactive(tenant, provider.extensionId)?.let { return show("integrations", UiNotice(it, UiTone.Warning), emptyMap()) }
        val result = try {
            provider.integrationAction(context, actor, op, params, values)
        } catch (e: CrmValidationException) {
            throw e
        } catch (e: Throwable) {
            if (!CrmProviderGuard.isolates(e)) throw e
            CrmProviderGuard.report(provider.extensionId, "integrationAction", e)
            return show("integrations", UiNotice(tr("No se pudo completar la accion."), UiTone.Danger), emptyMap())
        }
        return finish("integrations", result)
    }

    /** An operation of the lead card that [provider] attends; null when it does not (the CRM goes on with its own). */
    private fun CrmActionRequest.leadOperation(provider: CrmLeadProvider, op: String): UiScreen? {
        val lead = visibleLead("id") ?: return show("leads", UiNotice(tr("Ese lead ya no esta disponible."), UiTone.Warning), emptyMap())
        CrmExtensions.inactive(tenant, provider.extensionId)?.let { return show("lead", UiNotice(it, UiTone.Warning), mapOf("id" to lead.id.toString())) }
        val result = try {
            provider.leadAction(context, actor, lead, op, params, values)
        } catch (e: CrmValidationException) {
            throw e
        } catch (e: Throwable) {
            if (!CrmProviderGuard.isolates(e)) throw e
            CrmProviderGuard.report(provider.extensionId, "leadAction", e)
            return show("lead", UiNotice(tr("No se pudo completar la accion."), UiTone.Danger), mapOf("id" to lead.id.toString()))
        }
        return result?.let { finish("lead", it) }
    }
}
