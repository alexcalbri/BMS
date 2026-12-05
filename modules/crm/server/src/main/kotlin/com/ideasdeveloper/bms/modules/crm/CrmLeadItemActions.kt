package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.modules.crm.providers.CrmProviderGuard
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import com.ideasdeveloper.bms.modules.crm.automation.CrmPreflight
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmItem
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.modules.crm.api.StageKind
import java.time.LocalDate

/**
 * Something the user must change before the action can run. [warning] marks rules (not bad input),
 * which the screens show as a warning instead of an error.
 */
class CrmActionNotice(message: String, val warning: Boolean = false) : Exception(message)

/**
 * Integration actions on a lead's items, shared by the screens and the agent tools so both follow
 * the same rules: closing the sale of a website property. They throw [CrmActionNotice] and return the success message.
 * (Assigning a room and creating the reservation are the reservations extension's own.)
 */
object CrmLeadItemActions {
    /**
     * Marks a property as sold where it lives (the extension that manages the item's source) and in the lead, and wins the lead.
     * [values]: price, date.
     */
    fun markSold(context: CrmScreens.Context, lead: CrmLead, item: CrmItem, values: Map<String, String>, actor: CrmActor): String {
        val tenant = context.tenant
        val provider = CrmModuleExtensions.leadProviders().firstOrNull { CrmProviderGuard.call(it.extensionId, "itemSource", null) { it.itemSource } == item.source }
            ?: throw CrmActionNotice(tr("Solo las propiedades del sitio se cierran asi."), warning = true)
        val price = values["price"].orEmpty().trim().ifEmpty { null }?.let {
            it.replace(",", "").toBigDecimalOrNull()?.takeIf { value -> value.signum() >= 0 }
                ?: throw CrmActionNotice(tr("El precio debe ser un numero positivo."))
        }
        val date = try {
            saleDate(values["date"], context.today)
        } catch (failure: CrmValidationException) {
            throw CrmActionNotice(failure.message.orEmpty())
        }
        CrmProviderGuard.attempt(provider.extensionId, "itemSold") { provider.itemSold(tenant, item, price, date, actor) }?.let { failure ->
            // The text of a LinkageError only names classes: the user reads a generic notice, not that.
            throw CrmActionNotice(if (failure is LinkageError) tr("No se pudo completar la accion.") else tr("La venta no se cerro: {0}", failure.message))
        }
        // The sale is made either way; if an action of the won stage asks for a person (CrmPreflight), the lead keeps its stage.
        val won = context.stages.firstOrNull { it.kind == StageKind.Won }?.takeIf { lead.archivedAt == null }
        val refused = won?.let { CrmPreflight.refusal(tenant, lead, it, actor) }
        CrmAudit.atomically(tenant) {
            CrmItems.setStatus(tenant, item, "sold", price ?: item.price)
            CrmRepository.addActivity(tenant, lead.id, "item", "Venta cerrada: ${item.title}${price?.let { " por ${it.toPlainString()}" }.orEmpty()} el $date. Marcada como vendida en el sitio.", actor)
            // The lead is won: first won stage of the pipeline.
            if (won != null && refused == null) CrmRepository.moveLead(tenant, lead, won, context.stages, actor)
        }
        return tr("Venta cerrada y propiedad marcada como vendida.") + refused?.let { " " + tr("El lead no cambio de etapa: {0}", it) }.orEmpty()
    }

    private fun saleDate(raw: String?, today: LocalDate): LocalDate =
        raw?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() ?: throw CrmValidationException(tr("La fecha de venta debe tener el formato AAAA-MM-DD.")) } ?: today
}
