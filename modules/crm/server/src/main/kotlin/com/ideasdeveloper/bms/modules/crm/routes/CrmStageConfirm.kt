package com.ideasdeveloper.bms.modules.crm.routes

import com.ideasdeveloper.bms.modules.crm.CrmScreens
import com.ideasdeveloper.bms.modules.crm.automation.CrmPreflight
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiButton
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiRequest
import com.ideasdeveloper.bms.ui.UiRow
import com.ideasdeveloper.bms.ui.UiScreen
import com.ideasdeveloper.bms.ui.UiText
import com.ideasdeveloper.bms.ui.UiTone

/**
 * The question "continue or cancel" of a stage change that some automation of the new stage wants confirmed (CrmPreflight). The app (0.19.0) has no dialog that
 * a response can open, so the question is a card at the top of the screen the request answers with: "Continuar" sends the same request again with
 * [CrmPreflight.ConfirmParam]; "Cancelar" goes back to [cancel] and nothing was changed.
 */
internal object CrmStageConfirm {
    const val MaxListed = 5

    /** [screen] with the question first. [texts]: one line per notice (already with the name of the lead when there are several). */
    fun ask(screen: UiScreen, texts: List<String>, proceed: UiRequest, cancel: UiNavigate): UiScreen {
        val shown = texts.take(MaxListed) + listOfNotNull(texts.size.takeIf { it > MaxListed }?.let { tr("Y {0} mas.", it - MaxListed) })
        val card = UiCard(
            children = shown.map { UiText(it, tone = UiTone.Warning) } + UiRow(listOf(UiButton(tr("Continuar"), proceed), UiButton(tr("Cancelar"), cancel, style = "secondary"))),
            title = tr("Confirma antes de cambiar la etapa"),
        )
        return screen.copy(body = listOf(card) + screen.body)
    }

    /** The request that sends the same action again, confirmed. */
    fun again(request: CrmActionRequest, extra: Map<String, String> = emptyMap(), formId: String? = null) =
        UiRequest(CrmScreens.UiRoute + "/" + request.screen, params = request.params + extra + (CrmPreflight.ConfirmParam to "1"), formId = formId)
}
