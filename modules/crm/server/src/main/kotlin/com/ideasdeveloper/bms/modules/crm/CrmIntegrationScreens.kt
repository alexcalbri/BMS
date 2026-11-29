package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.modules.crm.providers.CrmProviderGuard
import com.ideasdeveloper.bms.server.i18n.localizedFor
import com.ideasdeveloper.bms.server.i18n.tr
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

    // ---- Traduccion de plantillas ----

    // Provider and language mapping used by the templates that translate to the guest's language.
    private fun translation(context: CrmScreens.Context, submitted: Map<String, String>?): List<UiNode> {
        val settings = CrmTranslate.load(context.tenant)
        val fields = CrmTranslate.languageFields(context.fields)
        val ai = UiFieldCondition("provider", listOf(CrmTranslate.providerLabels.getValue("anthropic")))
        val on = UiFieldCondition("provider", CrmTranslate.providerLabels.filterKeys { it.isNotEmpty() }.values.toList())
        val status = when {
            settings.provider.isEmpty() -> UiStatus(tr("Traduccion desactivada"), UiTone.Neutral)
            !settings.ready -> UiStatus(tr("Falta la clave de API"), UiTone.Warning)
            settings.languageField.isEmpty() -> UiStatus(tr("Falta el campo de idioma del huesped"), UiTone.Warning)
            else -> UiStatus(tr("Traduccion lista"), UiTone.Success)
        }
        return listOf(
            UiText(tr("Traduccion"), UiTextStyle.Subtitle),
            UiCard(
                listOf(
                    status,
                    UiText(
                        tr("Las plantillas con \"Traducir al idioma del huesped\" se traducen al idioma del huesped antes de enviarse. Solo se envia al traductor el texto de la plantilla: las variables (nombre, codigo, fechas...) se protegen y nunca salen del servidor. Si la traduccion falla, se envia el original y queda anotado en la actividad del lead."),
                    ),
                    UiForm(
                        "translation",
                        listOf(
                            UiField("provider", tr("Proveedor"), type = "dropdown", options = CrmTranslate.providerLabels.values.toList()),
                            UiField("apiKey", tr("Clave de API"), type = "password", visibleWhen = on),
                            UiField("model", tr("Modelo de IA"), visibleWhen = ai, help = tr("Por defecto {0}.", CrmTranslate.DefaultModel)),
                            UiField(
                                "languageField", tr("Campo de idioma del huesped"), type = "dropdown", options = listOf(CrmTranslate.NoField) + fields.map { it.label },
                                visibleWhen = on, help = tr("Un campo personalizado de tipo texto o lista del lead."),
                            ),
                            UiField(
                                "languageMap", tr("Equivalencias de idioma"), type = "textarea", visibleWhen = on,
                                help = tr("Una por linea: Valor = codigo. Por ejemplo Ingles = en. Si el valor ya es un codigo (en, fr) no hace falta."),
                            ),
                            UiField(
                                "translateNotes", tr("Traducir notas del personal"), type = "boolean", visibleWhen = on,
                                help = tr("Si se activa, las notas que escribe el personal se envian al proveedor de traduccion configurado para mostrarlas traducidas, y pueden mencionar a clientes. Las notas importadas nunca se envian. Los nombres de etapas y tableros se traducen aparte."),
                            ),
                        ),
                        CrmTranslate.toFormValues(settings, context.fields) + submitted.orEmpty().filterKeys { it in setOf("provider", "model", "languageField", "languageMap", "translateNotes") },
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
