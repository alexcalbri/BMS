// Pantalla de inicio del Punto de venta: cuanto hay en el catalogo, que impuestos se cobran hoy y los accesos a lo que la persona puede hacer.

package com.ideasdeveloper.bms.modules.pos.screens

import com.ideasdeveloper.bms.modules.pos.api.Actor
import com.ideasdeveloper.bms.modules.pos.api.PosModule
import com.ideasdeveloper.bms.modules.pos.catalog.PosCatalogService
import com.ideasdeveloper.bms.modules.pos.settings.PosTaxService
import com.ideasdeveloper.bms.modules.pos.settings.TaxStatus
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiBadge
import com.ideasdeveloper.bms.ui.UiButton
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiGrid
import com.ideasdeveloper.bms.ui.UiList
import com.ideasdeveloper.bms.ui.UiListItem
import com.ideasdeveloper.bms.ui.UiMetric
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiRow
import com.ideasdeveloper.bms.ui.UiScreen
import com.ideasdeveloper.bms.ui.UiTone
import java.sql.Connection
import java.time.Instant

object PosHomeScreen {
    fun build(tenant: Connection, actor: Actor, notice: UiNotice? = null, at: Instant = Instant.now()): UiScreen {
        val summary = PosCatalogService.summary(tenant, actor)
        val rates = PosTaxService.listRates(tenant, at)
        val body = buildList<UiNode> {
            add(
                UiGrid(
                    listOf(
                        UiMetric(tr("Productos"), summary.products.toString()),
                        UiMetric(tr("Agotados"), summary.unavailable.toString(), captionTone = if (summary.unavailable > 0) UiTone.Warning else UiTone.Neutral),
                        UiMetric(tr("Categorias"), summary.categories.toString()),
                        UiMetric(tr("Grupos de modificadores"), summary.modifierGroups.toString()),
                    ),
                    minItemWidth = 160,
                ),
            )
            add(
                UiCard(
                    listOf(
                        UiList(
                            rates.map { rate ->
                                UiListItem(
                                    title = rate.name,
                                    subtitle = "${rate.percent.stripTrailingZeros().toPlainString()} %",
                                    badges = listOf(
                                        when (rate.status) {
                                            TaxStatus.Active -> UiBadge(tr("Se cobra"), UiTone.Success)
                                            TaxStatus.Off -> UiBadge(tr("Apagado"), UiTone.Neutral)
                                            TaxStatus.Exempt -> UiBadge(tr("Exonerado hasta {0}", rate.exemptUntil.toString()), UiTone.Warning)
                                        },
                                    ),
                                    action = if (actor.can(PosModule.SettingsManage)) UiNavigate("tax-rate", mapOf("id" to rate.id.toString())) else null,
                                )
                            },
                            emptyText = tr("Todavia no hay impuestos."),
                        ),
                    ),
                    title = tr("Impuestos de hoy"),
                ),
            )
            val shortcuts = buildList<UiNode> {
                add(UiButton(tr("Ver el catalogo"), UiNavigate("catalog")))
                if (actor.can(PosModule.CatalogManage)) add(UiButton(tr("Nuevo producto"), UiNavigate("product"), style = "secondary"))
                if (actor.can(PosModule.SettingsManage)) add(UiButton(tr("Impresion"), UiNavigate("printing"), style = "secondary"))
            }
            add(UiRow(shortcuts))
        }
        return PosScreens.frame(actor::can, "home", PosScreens.title("home"), notice, body)
    }
}
