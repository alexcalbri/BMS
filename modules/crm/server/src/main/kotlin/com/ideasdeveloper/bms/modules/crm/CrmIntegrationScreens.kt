package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.modules.crm.providers.CrmProviderGuard
import com.ideasdeveloper.bms.server.i18n.localizedFor
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.translation.TranslationProviderIds
import com.ideasdeveloper.bms.server.translation.TranslatorStatus
import com.ideasdeveloper.bms.ui.UiButton
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiField
import com.ideasdeveloper.bms.ui.UiFieldCondition
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiRequest
import com.ideasdeveloper.bms.ui.UiStatus
import com.ideasdeveloper.bms.ui.UiText
import com.ideasdeveloper.bms.ui.UiTextStyle
import com.ideasdeveloper.bms.ui.UiTone
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensions

/** Integrations of the CRM with external channels and systems. */
object CrmIntegrationScreens {
    private const val UiRoute = CrmScreens.UiRoute

    // Each integration is an extension of the company: without it installed and active, its card only says how to install it.
    // The card of each one comes from its provider (CrmIntegrationProvider); a provider that fails leaves only a warning in its place.
    fun integrations(context: CrmScreens.Context, params: Map<String, String>, submitted: Map<String, String>?): List<UiNode> {
        val cards = CrmModuleExtensions.integrationProviders().flatMap { provider ->
            CrmExtensions.missingNodes(context.tenant, provider.extensionId) ?: CrmProviderGuard.callOr(
                provider.extensionId, "integrationCards",
                { listOf<UiNode>(UiText(tr("No se pudo mostrar el bloque de {0}.", CrmExtensions.displayName(provider.extensionId)), tone = UiTone.Warning)) },
            ) { localizedFor(provider, provider.integrationCards(context, params, submitted)) }
        }
        return cards + staySettings(context) + translation(context, submitted)
    }

    // ---- Traduccion ----

    // Core's translator (the server's by default, or a key of the company) and the language of the guest for the templates.
    private fun translation(context: CrmScreens.Context, submitted: Map<String, String>?): List<UiNode> {
        val settings = CrmTranslate.load(context.tenant)
        val core = CrmTranslate.company(context.tenant)
        val fields = CrmTranslate.languageFields(context.fields)
        val own = CrmTranslate.providerLabels.filterKeys { it.isNotEmpty() }
        val ai = UiFieldCondition("provider", listOf(CrmTranslate.providerLabels.getValue(TranslationProviderIds.Claude)))
        val keyed = UiFieldCondition("provider", own.values.toList())
        // The translator of the company translates every module: only the business owner changes it (Core checks it again when saving).
        val owner = context.permissions.businessOwner
        val status = when (CrmTranslate.status(context.tenant)) {
            TranslatorStatus.Ready ->
                if (core.mode == "own") UiStatus(tr("Activo con la clave propia de la empresa"), UiTone.Success) else UiStatus(tr("Activo con el traductor del servidor"), UiTone.Success)
            TranslatorStatus.Paused -> UiStatus(tr("Pausado por un error del proveedor; se reintenta solo"), UiTone.Warning)
            TranslatorStatus.CompanyCapReached, TranslatorStatus.ServerCapReached -> UiStatus(tr("Cuota mensual del traductor agotada; sigue el mes que viene"), UiTone.Warning)
            TranslatorStatus.KeyUnreadable -> UiStatus(tr("No se puede leer la clave guardada (revisa BMS_MASTER_KEY)"), UiTone.Danger)
            TranslatorStatus.NotConfigured -> UiStatus(tr("El servidor aun no tiene traductor"), UiTone.Neutral)
        }
        return listOf(
            UiText(tr("Traduccion"), UiTextStyle.Subtitle),
            UiCard(
                listOfNotNull(
                    status,
                    UiText(tr("Los leads anteriores e importados se traducen al abrirlos."), UiTextStyle.Caption),
                    UiStatus(tr("Falta el campo de idioma del huesped"), UiTone.Warning).takeIf { settings.languageField.isEmpty() },
                    UiText(tr("Solo el business owner puede cambiar el traductor, su clave y su modelo."), UiTextStyle.Caption).takeIf { !owner },
                    UiText(
                        tr("El texto libre de los leads se guarda en espanol y las plantillas con \"Traducir al idioma del huesped\" se traducen al idioma del huesped antes de enviarse. Por defecto traduce el traductor del servidor; si prefieres, pon una clave propia (la pagas tu). Solo se envia al traductor el texto: nombres, correos, telefonos, numeros, fechas y enlaces se tapan o se protegen y nunca salen del servidor. Si la traduccion de una plantilla falla, se envia el original y queda anotado en la actividad del lead."),
                    ),
                    UiForm(
                        "translation",
                        listOf(
                            UiField("provider", tr("Traductor"), type = "dropdown", options = CrmTranslate.providerLabels.values.toList(), readOnly = !owner),
                            UiField("apiKey", tr("Clave de API"), type = "password", visibleWhen = keyed, help = tr("Solo se guarda sellada; nunca se muestra."), readOnly = !owner),
                            UiField("model", tr("Modelo de IA"), visibleWhen = ai, help = tr("Por defecto {0}.", TranslationProviderIds.DefaultClaudeModel), readOnly = !owner),
                            UiField(
                                "languageField", tr("Campo de idioma del huesped"), type = "dropdown", options = listOf(CrmTranslate.NoField) + fields.map { it.label },
                                help = tr("Un campo personalizado de tipo texto o lista del lead."),
                            ),
                            UiField(
                                "languageMap", tr("Equivalencias de idioma"), type = "textarea",
                                help = tr("Una por linea: Valor = codigo. Por ejemplo Ingles = en. Si el valor ya es un codigo (en, fr) no hace falta."),
                            ),
                        ),
                        CrmTranslate.toFormValues(settings, core, context.fields) + submitted.orEmpty().filterKeys { it in setOf("provider", "model", "languageField", "languageMap") },
                        submit = UiButton(tr("Guardar"), UiRequest(UiRoute + "/integrations", params = mapOf("op" to "translationSave"), formId = "translation")),
                        minFieldWidth = 220,
                    ),
                ),
            ),
        )
    }

    // ---- Fechas de estadia ----

    // Which custom date fields are the arrival and the departure: the reservations extension, the hotspot, the exit automation and the pipeline cards use them.
    private fun staySettings(context: CrmScreens.Context): List<UiNode> {
        val options = CrmStay.options(context.fields)
        return listOf(
            UiText(tr("Fechas de estadia"), UiTextStyle.Subtitle),
            UiCard(
                listOf(
                    UiText(
                        tr("Elige cuales de tus campos de fecha son el ingreso y la salida del huesped (los campos y sus secciones se crean en Configuracion > General). {0} los usa como fechas por defecto, la salida automatica archiva el lead al llegar la salida, las plantillas llenan {checkin} y {checkout}, las tarjetas del pipeline los muestran y el hotspot de WiFi los lee para dar acceso durante la estadia. Sin elegir, esas funciones no ven fechas.", CrmReservationNames.systemCapital()),
                    ),
                    if (options.size == 1) UiText(tr("Aun no hay campos de tipo fecha: crea uno en Configuracion > General."), tone = UiTone.Warning) else null,
                    UiForm(
                        "stay",
                        listOf(
                            UiField("start", tr("Campo de ingreso (check-in)"), type = "dropdown", options = options),
                            UiField("end", tr("Campo de salida (check-out)"), type = "dropdown", options = options, help = tr("La salida debe ser igual o posterior al ingreso.")),
                        ),
                        CrmStay.formValues(CrmStay.effective(context.stay, context.fields), context.fields),
                        submit = UiButton(tr("Guardar"), UiRequest(
                            UiRoute + "/integrations", params = mapOf("op" to "staySave"), formId = "stay",
                            // Changing a mapping that is in use can clear the dates the reservations extension, the hotspot and the exit automation read.
                            confirm = CrmStay.confirmClear().takeIf { !CrmStay.effective(context.stay, context.fields).isEmpty },
                        )),
                        minFieldWidth = 220,
                    ),
                ).filterNotNull(),
            ),
        )
    }
}
