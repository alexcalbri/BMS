package com.ideasdeveloper.bms.extensions.encuentra24

import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.api.CrmRoutes
import com.ideasdeveloper.bms.modules.crm.api.CrmScreenContext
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
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** La tarjeta de Encuentra24 en Configuracion > Integraciones (la pestana la dibuja el CRM, la tarjeta es de esta extension). */
object Encuentra24Screens {
    private const val UiRoute = CrmRoutes.UiRoute
    private val timeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    fun card(context: CrmScreenContext): List<UiNode> = card(Encuentra24SettingsStore.load(CrmHost, context.tenant))

    fun card(settings: CrmEncuentra24Settings): List<UiNode> {
        val on = UiFieldCondition("enabled", listOf("true"))
        val status = when {
            !settings.ready -> UiStatus(tr("Encuentra24 desactivado"), UiTone.Neutral)
            settings.lastError.isNotEmpty() -> UiStatus(tr("Error: {0}", settings.lastError), UiTone.Danger)
            settings.lastSync != null -> UiStatus(tr("Ultima sincronizacion {0}: {1}", timeFormat.format(settings.lastSync.atZone(ZoneId.systemDefault())), settings.lastResult), UiTone.Success)
            else -> UiStatus(tr("Esperando la primera sincronizacion"), UiTone.Warning)
        }
        return listOf(
            UiText("Encuentra24", UiTextStyle.Subtitle),
            UiCard(
                listOf(
                    status,
                    UiText(tr("Cada 5 minutos se importan los mensajes, chats y llamadas de los anuncios, y el anuncio queda en los intereses del lead. La API no permite responder desde el CRM. Un WhatsApp, Messenger, Instagram, correo o formulario con el enlace de un anuncio tambien queda con origen Encuentra24 y con ese anuncio en sus intereses.")),
                    UiForm(
                        "e24",
                        listOf(
                            UiField("enabled", tr("Importar los leads de Encuentra24"), type = "boolean"),
                            UiField("apiKey", tr("API key"), type = "password", visibleWhen = on),
                            UiField("slug", tr("Slug de la empresa"), visibleWhen = on, placeholder = "mi-inmobiliaria"),
                        ),
                        CrmEncuentra24Settings.formValues(settings),
                        submit = UiButton(tr("Guardar"), UiRequest(UiRoute + "/integrations", params = mapOf("op" to "e24Save"), formId = "e24")),
                    ),
                ),
            ),
            UiCard(
                listOf(
                    UiForm(
                        "e24history",
                        listOf(UiField("fromDate", tr("Desde"), type = "date", help = tr("Vacio: desde la ultima sincronizacion."))),
                        submit = UiButton(tr("Importar ahora"), UiRequest(UiRoute + "/integrations", params = mapOf("op" to "e24Sync"), formId = "e24history"), style = "secondary", enabled = settings.ready),
                    ),
                ),
                title = tr("Importar historial"),
            ),
        )
    }
}
