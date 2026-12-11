// Reparte cada id de pantalla del Punto de venta a quien la arma (inicio, catalogo, ajustes) y dibuja la pantalla que sigue a una operacion.

package com.ideasdeveloper.bms.modules.pos.screens

import com.ideasdeveloper.bms.modules.pos.api.Actor
import com.ideasdeveloper.bms.modules.pos.api.PosValidationException
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiScreen
import java.sql.Connection

object PosScreenSet {
    /** La pantalla [screen] con los datos de la empresa de [tenant]; un id que no existe lanza [PosValidationException]. */
    fun build(tenant: Connection, actor: Actor, ctx: PosContext, screen: String, params: Map<String, String>, notice: UiNotice? = null, draft: PosDraft? = null): UiScreen = when (screen) {
        "home" -> PosHomeScreen.build(tenant, actor, notice)
        in PosSettingsScreens.Screens -> PosSettingsScreens.build(tenant, actor, ctx, screen, params, notice, draft)
        in CatalogScreens -> PosCatalogScreens.build(tenant, actor, screen, params, notice, draft)
        else -> throw PosValidationException(tr("Seccion no encontrada."))
    }

    /** La pantalla que sigue a una operacion. */
    fun build(tenant: Connection, actor: Actor, ctx: PosContext, outcome: PosOutcome): UiScreen = build(tenant, actor, ctx, outcome.screen, outcome.params, outcome.notice, outcome.draft)

    private val CatalogScreens = setOf("catalog", "product", "categories", "category", "modifiers", "group")
}
