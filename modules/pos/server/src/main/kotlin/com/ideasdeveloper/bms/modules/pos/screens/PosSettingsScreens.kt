// Pantallas de ajustes del Punto de venta: moneda y recibo, impuestos con sus exoneraciones, estaciones de preparacion, numeracion e impresion de prueba.
// Solo las abre quien tiene pos.settings.manage. Cada cambio de impuestos recuerda que las ventas ya hechas no cambian.

package com.ideasdeveloper.bms.modules.pos.screens

import com.ideasdeveloper.bms.modules.pos.api.Actor
import com.ideasdeveloper.bms.modules.pos.api.PosValidationException
import com.ideasdeveloper.bms.modules.pos.printing.PosPrintActions
import com.ideasdeveloper.bms.modules.pos.printing.PosPrintTargets
import com.ideasdeveloper.bms.modules.pos.settings.PosSettingsService
import com.ideasdeveloper.bms.modules.pos.settings.PosTaxRate
import com.ideasdeveloper.bms.modules.pos.settings.PosTaxService
import com.ideasdeveloper.bms.modules.pos.settings.TaxStatus
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.numbering.ResetPolicy
import com.ideasdeveloper.bms.ui.UiBadge
import com.ideasdeveloper.bms.ui.UiButton
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiField
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiPrint
import com.ideasdeveloper.bms.ui.UiRow
import com.ideasdeveloper.bms.ui.UiScreen
import com.ideasdeveloper.bms.ui.UiText
import com.ideasdeveloper.bms.ui.UiTextStyle
import com.ideasdeveloper.bms.ui.UiTone
import java.math.BigDecimal
import java.sql.Connection
import java.time.LocalDate

object PosSettingsScreens {
    val Screens = setOf("general", "taxes", "tax-rate", "stations", "series", "printing")

    // Lo que se elige para reiniciar una serie y la politica que guarda.
    private val Resets = linkedMapOf(msg("Nunca") to ResetPolicy.Never, msg("Cada ano") to ResetPolicy.Yearly, msg("Cada mes") to ResetPolicy.Monthly, msg("Cada dia") to ResetPolicy.Daily)

    fun resetOf(label: String): ResetPolicy? = Resets[label]

    fun build(tenant: Connection, actor: Actor, ctx: PosContext, screen: String, params: Map<String, String>, notice: UiNotice? = null, draft: PosDraft? = null): UiScreen = when (screen) {
        "general" -> general(tenant, actor, notice, draft)
        "taxes" -> taxes(tenant, actor, notice, draft)
        "tax-rate" -> taxRate(tenant, actor, params, notice, draft)
        "stations" -> stations(tenant, actor, notice, draft)
        "series" -> series(tenant, actor, ctx, notice, draft)
        "printing" -> printing(tenant, actor, notice)
        else -> throw PosValidationException(tr("Seccion no encontrada."))
    }

    private fun op(name: String, params: Map<String, String> = emptyMap(), formId: String? = null, confirm: String? = null) =
        PosScreens.request(PosScreens.SettingsRoute, name, params, formId, confirm)

    // ── Moneda y recibo ──

    private fun general(tenant: Connection, actor: Actor, notice: UiNotice?, draft: PosDraft?): UiScreen {
        val settings = PosSettingsService.settings(tenant)
        val base = mapOf(
            "currency" to settings.currency,
            "pricesIncludeTax" to settings.pricesIncludeTax.toString(),
            "timeZone" to settings.timeZone,
            "serviceChargePercent" to settings.serviceChargePercent.stripTrailingZeros().toPlainString(),
            "serviceChargeTaxable" to settings.serviceChargeTaxable.toString(),
            "tips" to settings.tipSuggestions.joinToString(", ") { it.stripTrailingZeros().toPlainString() },
        )
        val receipt = tr("Moneda y precios")
        val service = tr("Cargo por servicio y propinas")
        val form = UiForm(
            "general",
            listOf(
                UiField("currency", tr("Moneda"), required = true, placeholder = "USD", help = tr("Codigo de 3 letras, por ejemplo USD."), section = receipt),
                UiField("pricesIncludeTax", tr("Los precios del catalogo incluyen impuesto"), type = "boolean", help = tr("Cambia como se teclea y se muestra el precio; lo guardado y las ventas hechas no cambian."), section = receipt),
                UiField("timeZone", tr("Zona horaria"), required = true, placeholder = "America/Panama", help = tr("Decide el dia de las exoneraciones y de la numeracion diaria."), section = receipt),
                UiField("serviceChargePercent", tr("Cargo por servicio (%)"), type = "number", help = tr("0 = sin cargo por servicio."), section = service),
                UiField("serviceChargeTaxable", tr("El cargo por servicio paga impuesto"), type = "boolean", section = service),
                UiField("tips", tr("Propinas sugeridas (%)"), help = tr("Hasta 4 porcentajes separados por coma, por ejemplo 10, 15, 20."), section = service),
            ),
            PosScreens.values(draft, "general", base),
            submit = UiButton(tr("Guardar ajustes"), op("general-save", formId = "general")),
        )
        return PosScreens.frame(actor::can, "general", PosScreens.title("general"), notice, listOf(form))
    }

    // ── Impuestos ──

    private fun statusBadge(rate: PosTaxRate) = when (rate.status) {
        TaxStatus.Active -> UiBadge(tr("Se cobra"), UiTone.Success)
        TaxStatus.Off -> UiBadge(tr("Apagado"), UiTone.Neutral)
        TaxStatus.Exempt -> UiBadge(tr("Exonerado hasta {0}", rate.exemptUntil.toString()), UiTone.Warning)
    }

    private fun taxes(tenant: Connection, actor: Actor, notice: UiNotice?, draft: PosDraft?): UiScreen {
        val rates = PosTaxService.listRates(tenant)
        val cards = rates.map { rate ->
            val params = mapOf("id" to rate.id.toString())
            UiCard(
                listOf(
                    UiText(listOfNotNull("${rate.percent.stripTrailingZeros().toPlainString()} %", rate.code, tr("Por defecto").takeIf { rate.isDefault }).joinToString(" · "), UiTextStyle.Caption),
                    UiRow(
                        listOf(
                            UiButton(tr("Editar y exonerar"), UiNavigate("tax-rate", params), style = "secondary"),
                            if (rate.active) {
                                UiButton(tr("Apagar"), op("tax-rate-active", params + ("active" to "false"), confirm = tr("Las ventas nuevas dejaran de cobrar este impuesto. Continuar?")), style = "danger")
                            } else {
                                UiButton(tr("Activar"), op("tax-rate-active", params + ("active" to "true")))
                            },
                        ),
                    ),
                ),
                title = if (rate.status == TaxStatus.Active) rate.name else tr("{0} ({1})", rate.name, statusLabel(rate)),
            )
        }
        val create = UiCard(
            listOf(
                UiForm(
                    "tax-new", rateFields(creating = true), PosScreens.values(draft, "tax-new", mapOf("isDefault" to "false")),
                    submit = UiButton(tr("Agregar impuesto"), op("tax-rate-save", formId = "tax-new")),
                ),
            ),
            title = tr("Nuevo impuesto"), collapsible = true, expanded = draft?.form == "tax-new",
        )
        val body = listOf<UiNode>(
            UiText(tr("Los cambios de impuestos no afectan las ventas ya hechas; solo las nuevas."), UiTextStyle.Caption),
        ) + cards + create
        return PosScreens.frame(actor::can, "taxes", PosScreens.title("taxes"), notice, body)
    }

    private fun statusLabel(rate: PosTaxRate) = if (rate.status == TaxStatus.Exempt) tr("exonerado hasta {0}", rate.exemptUntil.toString()) else tr("apagado")

    private fun rateFields(creating: Boolean) = listOf(
        UiField("code", tr("Codigo"), required = true, readOnly = !creating, help = if (creating) tr("De 1 a 16 letras mayusculas, numeros o guion bajo. No se puede cambiar despues.") else ""),
        UiField("name", tr("Nombre"), required = true),
        UiField("percent", tr("Porcentaje"), type = "number", required = true),
        UiField("isDefault", tr("Impuesto por defecto"), type = "boolean", help = tr("Se ofrece en los productos nuevos y en los modificadores.")),
    )

    private fun taxRate(tenant: Connection, actor: Actor, params: Map<String, String>, notice: UiNotice?, draft: PosDraft?): UiScreen {
        val id = PosScreens.uuid(params["id"]) ?: throw PosValidationException(tr("La tasa no existe."))
        val rate = PosTaxService.listRates(tenant).firstOrNull { it.id == id } ?: throw PosValidationException(tr("La tasa no existe."))
        val exemptions = PosTaxService.listExemptions(tenant, id).filter { !it.cancelled }
        val base = mapOf("code" to rate.code, "name" to rate.name, "percent" to rate.percent.stripTrailingZeros().toPlainString(), "isDefault" to rate.isDefault.toString())
        val form = UiForm(
            "tax-rate", rateFields(creating = false), PosScreens.values(draft, "tax-rate", base),
            submit = UiButton(tr("Guardar impuesto"), op("tax-rate-save", mapOf("id" to id.toString()), "tax-rate")),
        )
        val list = exemptions.map { exemption ->
            UiCard(
                listOf(
                    UiText(tr("Del {0} al {1}", exemption.startsOn.toString(), exemption.endsOn.toString()), UiTextStyle.Caption),
                    UiRow(listOf(UiButton(tr("Cancelar exoneracion"), op("tax-exemption-cancel", mapOf("rate" to id.toString(), "id" to exemption.id.toString()), confirm = tr("El impuesto volvera a cobrarse en esas fechas. Continuar?")), style = "danger"))),
                ),
                title = exemption.label,
            )
        }
        val create = UiForm(
            "exemption-new",
            listOf(
                UiField("label", tr("Motivo"), required = true, placeholder = tr("Feriado, promocion...")),
                UiField("startsOn", tr("Desde"), type = "date", required = true),
                UiField("endsOn", tr("Hasta (incluido)"), type = "date", required = true),
            ),
            PosScreens.values(draft, "exemption-new", emptyMap()),
            submit = UiButton(tr("Agregar exoneracion"), op("tax-exemption", mapOf("rate" to id.toString()), "exemption-new")),
        )
        val body = listOf<UiNode>(
            UiRow(listOf(UiButton(tr("Volver a los impuestos"), UiNavigate("taxes"), style = "secondary"))),
            UiText(tr("Hoy: {0}", statusText(rate)), UiTextStyle.Caption, if (rate.status == TaxStatus.Active) UiTone.Success else UiTone.Warning),
            form,
            UiCard(list.ifEmpty { listOf(UiText(tr("No hay exoneraciones vigentes ni futuras."), UiTextStyle.Caption)) } + create, title = tr("Exoneraciones por fechas")),
        )
        return PosScreens.frame(actor::can, "tax-rate", rate.name, notice, body)
    }

    private fun statusText(rate: PosTaxRate) = when (rate.status) {
        TaxStatus.Active -> tr("se cobra")
        TaxStatus.Off -> tr("apagado")
        TaxStatus.Exempt -> tr("exonerado hasta {0}", rate.exemptUntil.toString())
    }

    // ── Estaciones ──

    private fun stations(tenant: Connection, actor: Actor, notice: UiNotice?, draft: PosDraft?): UiScreen {
        val stations = PosSettingsService.listStations(tenant, includeInactive = true)
        val cards = stations.map { station ->
            val form = "station-${station.id}"
            val params = mapOf("id" to station.id.toString())
            UiCard(
                listOf(
                    UiForm(
                        form, listOf(UiField("name", tr("Nombre"), required = true)), PosScreens.values(draft, form, mapOf("name" to station.name)),
                        submit = UiButton(tr("Guardar"), op("station-save", params, form), style = "secondary"),
                    ),
                    UiRow(
                        listOf(
                            if (station.active) {
                                UiButton(tr("Desactivar"), op("station-active", params + ("active" to "false"), confirm = tr("La estacion deja de ofrecerse como destino de comandas. Continuar?")), style = "danger")
                            } else {
                                UiButton(tr("Activar"), op("station-active", params + ("active" to "true")))
                            },
                        ),
                    ),
                ),
                title = if (station.active) station.name else tr("{0} (inactiva)", station.name),
            )
        }
        val create = UiCard(
            listOf(
                UiForm(
                    "station-new", listOf(UiField("name", tr("Nombre"), required = true)), PosScreens.values(draft, "station-new", emptyMap()),
                    submit = UiButton(tr("Agregar estacion"), op("station-save", formId = "station-new")),
                ),
            ),
            title = tr("Nueva estacion"), collapsible = true, expanded = draft?.form == "station-new",
        )
        val body = listOf<UiNode>(UiText(tr("Cada estacion activa es un destino de impresion: la comanda de sus productos sale ahi."), UiTextStyle.Caption)) + cards + create
        return PosScreens.frame(actor::can, "stations", PosScreens.title("stations"), notice, body)
    }

    // ── Numeracion ──

    private fun series(tenant: Connection, actor: Actor, ctx: PosContext, notice: UiNotice?, draft: PosDraft?): UiScreen {
        val cards = PosSettingsService.listSeries(tenant, ctx.numbers).map { series ->
            val form = "series-${series.spec.key}"
            val base = mapOf(
                "prefix" to series.spec.prefix, "padding" to series.spec.padding.toString(),
                "reset" to (Resets.entries.firstOrNull { it.value == series.spec.reset }?.key ?: Resets.keys.first()), "next" to series.nextValue.toString(),
            )
            UiCard(
                listOf(
                    UiForm(
                        form,
                        listOf(
                            UiField("prefix", tr("Prefijo"), help = tr("Admite las marcas YYYY, YY y MM entre llaves.")),
                            UiField("padding", tr("Digitos"), type = "number", required = true),
                            UiField("reset", tr("Reiniciar"), type = "dropdown", options = Resets.keys.toList()),
                            UiField("next", tr("Siguiente numero"), type = "number", help = tr("Solo puede subir.")),
                        ),
                        PosScreens.values(draft, form, base),
                        submit = UiButton(tr("Guardar serie"), op("series-save", mapOf("key" to series.spec.key), form)),
                    ),
                ),
                title = tr(series.spec.label),
            )
        }
        return PosScreens.frame(actor::can, "series", PosScreens.title("series"), notice, cards)
    }

    // ── Impresion ──

    private fun printing(tenant: Connection, actor: Actor, notice: UiNotice?): UiScreen {
        val targets = PosPrintTargets.targets(tenant, actor.permissions)
        val cards = targets.map { target ->
            UiCard(listOf(UiRow(listOf(UiButton(tr("Imprimir prueba"), UiPrint(PosPrintActions.TestRoute, params = mapOf("target" to target.key)), style = "secondary")))), title = target.label)
        }
        val body = listOf<UiNode>(UiText(tr("Elige la impresora de cada destino en la app de este equipo; aqui se manda una prueba."), UiTextStyle.Caption)) + cards
        return PosScreens.frame(actor::can, "printing", PosScreens.title("printing"), notice, body)
    }

    internal fun parseDecimal(text: String, message: String): BigDecimal =
        text.trim().replace(',', '.').toBigDecimalOrNull() ?: throw PosValidationException(message)

    internal fun parseDate(text: String?, message: String): LocalDate =
        runCatching { LocalDate.parse(text.orEmpty().trim()) }.getOrNull() ?: throw PosValidationException(message)
}
