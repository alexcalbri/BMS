// Operaciones de ajustes que disparan las pantallas del Punto de venta (moneda y recibo, impuestos, exoneraciones, estaciones y series).
// Mismo molde que las del catalogo: leen el formulario como texto, llaman al servicio (que vuelve a comprobar pos.settings.manage) y dicen la pantalla que sigue.

package com.ideasdeveloper.bms.modules.pos.screens

import com.ideasdeveloper.bms.modules.pos.api.Actor
import com.ideasdeveloper.bms.modules.pos.api.PosValidationException
import com.ideasdeveloper.bms.modules.pos.settings.PosSettings
import com.ideasdeveloper.bms.modules.pos.settings.PosSettingsService
import com.ideasdeveloper.bms.modules.pos.settings.PosTaxService
import com.ideasdeveloper.bms.modules.pos.settings.TaxRateInput
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.money.MoneyException
import java.sql.Connection
import java.util.UUID

object PosSettingsActions {
    private val Ops = setOf("general-save", "tax-rate-save", "tax-rate-active", "tax-exemption", "tax-exemption-cancel", "station-save", "station-active", "series-save")

    fun isOperation(op: String) = op in Ops

    // ── Entrada ──

    /** Corre [op]; si el servicio rechaza, la pantalla de origen vuelve con el aviso y lo que la persona habia tecleado. */
    fun run(tenant: Connection, actor: Actor, ctx: PosContext, op: String, params: Map<String, String>, form: Map<String, String>): PosOutcome = try {
        execute(tenant, actor, ctx, op, params, form)
    } catch (failure: PosValidationException) {
        rejected(op, params, form, failure.message.orEmpty())
    } catch (failure: MoneyException) {
        rejected(op, params, form, failure.message.orEmpty())
    }

    private fun rejected(op: String, p: Map<String, String>, form: Map<String, String>, message: String): PosOutcome {
        val id = p["id"]
        val (screen, params, formId) = when (op) {
            "general-save" -> Triple("general", emptyMap(), "general")
            "tax-rate-save" -> if (id == null) Triple("taxes", emptyMap(), "tax-new") else Triple("tax-rate", mapOf("id" to id), "tax-rate")
            "tax-exemption", "tax-exemption-cancel" -> Triple("tax-rate", mapOf("id" to p["rate"].orEmpty()), "exemption-new")
            "tax-rate-active" -> Triple("taxes", emptyMap(), null)
            "station-save" -> Triple("stations", emptyMap(), if (id == null) "station-new" else "station-$id")
            "station-active" -> Triple("stations", emptyMap(), null)
            else -> Triple("series", emptyMap(), "series-${p["key"].orEmpty()}")
        }
        return PosOutcome(screen, params, PosScreens.danger(message), formId?.let { PosDraft(it, form) })
    }

    private fun execute(tenant: Connection, actor: Actor, ctx: PosContext, op: String, p: Map<String, String>, f: Map<String, String>): PosOutcome = when (op) {
        "general-save" -> {
            val tips = f["tips"].orEmpty().split(',', ' ', ';').filter { it.isNotBlank() }.map { PosSettingsScreens.parseDecimal(it, tr("Las propinas sugeridas no son validas.")) }
            PosSettingsService.saveSettings(
                tenant, actor, ctx.numbers,
                PosSettings(
                    currency = text(f, "currency"),
                    pricesIncludeTax = f["pricesIncludeTax"] == "true",
                    timeZone = text(f, "timeZone"),
                    serviceChargePercent = f["serviceChargePercent"].orEmpty().ifBlank { "0" }.let { PosSettingsScreens.parseDecimal(it, tr("El cargo por servicio no es valido.")) },
                    serviceChargeTaxable = f["serviceChargeTaxable"] == "true",
                    tipSuggestions = tips,
                ),
            )
            PosOutcome("general", notice = PosScreens.success(tr("Ajustes guardados.")))
        }
        "tax-rate-save" -> {
            val id = PosScreens.uuid(p["id"])
            val input = TaxRateInput(text(f, "code"), text(f, "name"), PosSettingsScreens.parseDecimal(f["percent"].orEmpty(), tr("El porcentaje no es valido.")), f["isDefault"] == "true")
            val saved = PosTaxService.saveRate(tenant, actor, input, id)
            if (id == null) PosOutcome("taxes", notice = PosScreens.success(tr("Impuesto creado."))) else PosOutcome("tax-rate", mapOf("id" to saved.id.toString()), PosScreens.success(tr("Impuesto guardado.")))
        }
        "tax-rate-active" -> {
            val active = p["active"] != "false"
            PosTaxService.setRateActive(tenant, actor, requireId(p["id"], tr("La tasa no existe.")), active)
            PosOutcome("taxes", notice = PosScreens.success(if (active) tr("Impuesto activado.") else tr("Impuesto apagado.")))
        }
        "tax-exemption" -> {
            val rate = requireId(p["rate"], tr("La tasa no existe."))
            PosTaxService.addExemption(
                tenant, actor, rate,
                PosSettingsScreens.parseDate(f["startsOn"], tr("La fecha inicial no es valida.")), PosSettingsScreens.parseDate(f["endsOn"], tr("La fecha final no es valida.")), text(f, "label"),
            )
            PosOutcome("tax-rate", mapOf("id" to rate.toString()), PosScreens.success(tr("Exoneracion creada.")))
        }
        "tax-exemption-cancel" -> {
            PosTaxService.cancelExemption(tenant, actor, requireId(p["id"], tr("La exoneracion no existe.")))
            PosOutcome("tax-rate", mapOf("id" to p["rate"].orEmpty()), PosScreens.success(tr("Exoneracion cancelada.")))
        }
        "station-save" -> {
            val id = PosScreens.uuid(p["id"])
            PosSettingsService.saveStation(tenant, actor, text(f, "name"), id)
            PosOutcome("stations", notice = PosScreens.success(if (id == null) tr("Estacion creada.") else tr("Estacion guardada.")))
        }
        "station-active" -> {
            val active = p["active"] != "false"
            PosSettingsService.setStationActive(tenant, actor, requireId(p["id"], tr("La estacion no existe.")), active)
            PosOutcome("stations", notice = PosScreens.success(if (active) tr("Estacion activada.") else tr("Estacion desactivada.")))
        }
        "series-save" -> {
            val key = p["key"].orEmpty()
            val reset = PosSettingsScreens.resetOf(text(f, "reset")) ?: throw PosValidationException(tr("Elige cuando se reinicia la serie."))
            val padding = text(f, "padding").toIntOrNull() ?: throw PosValidationException(tr("Los digitos no son validos."))
            val typed = text(f, "next").let { if (it.isEmpty()) null else it.toLongOrNull() ?: throw PosValidationException(tr("El siguiente numero no es valido.")) }
            // Solo se envia el siguiente numero si la persona lo cambio: el mismo valor no es un cambio.
            val current = PosSettingsService.listSeries(tenant, ctx.numbers).firstOrNull { it.spec.key == key }?.nextValue
            PosSettingsService.configureSeries(tenant, actor, ctx.numbers, key, f["prefix"].orEmpty().trim(), padding, reset, typed?.takeIf { it != current })
            PosOutcome("series", notice = PosScreens.success(tr("Serie guardada.")))
        }
        else -> throw PosValidationException(tr("Operacion no encontrada."))
    }

    private fun text(form: Map<String, String>, key: String) = form[key].orEmpty().trim()

    private fun requireId(text: String?, message: String): UUID = PosScreens.uuid(text) ?: throw PosValidationException(message)
}
