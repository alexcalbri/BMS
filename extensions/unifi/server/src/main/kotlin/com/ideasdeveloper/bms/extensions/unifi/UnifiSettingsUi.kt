package com.ideasdeveloper.bms.extensions.unifi

import com.ideasdeveloper.bms.modules.hotspot.api.ControllerScreenContext
import com.ideasdeveloper.bms.modules.hotspot.api.ControllerStepResult
import com.ideasdeveloper.bms.modules.hotspot.api.HotspotControllerHost
import com.ideasdeveloper.bms.modules.hotspot.api.HotspotControllerValidation
import com.ideasdeveloper.bms.modules.hotspot.api.NetworkControllerException
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiButton
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiField
import com.ideasdeveloper.bms.ui.UiGrid
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiStatus
import com.ideasdeveloper.bms.ui.UiText
import com.ideasdeveloper.bms.ui.UiTextStyle
import com.ideasdeveloper.bms.ui.UiTone

/** A console or a site offered for choosing, with an optional detail (model and state, or reference). */
data class ControllerOption(val id: String, val name: String, val detail: String = "")

/**
 * Where the pickers (screen and agent tools) and the list of WiFi networks get their answers: UniFi Site Manager. Only tests replace it,
 * so that no call leaves the machine.
 */
internal object UnifiOptions {
    interface Source {
        /** Consoles the API key can reach. Throws [NetworkControllerException]. */
        fun consoles(apiKey: String): List<ControllerOption>

        /** Sites of [consoleId]. Throws [NetworkControllerException]. */
        fun sites(apiKey: String, consoleId: String): List<ControllerOption>

        /** SSIDs of the site. Throws [NetworkControllerException]. */
        fun wifiNetworks(apiKey: String, consoleId: String, siteId: String): List<String>
    }

    private object Live : Source {
        override fun consoles(apiKey: String): List<ControllerOption> = try {
            UnifiClient.consoles(apiKey).map { console ->
                ControllerOption(console.id, console.name, listOf(console.model, console.state).filter { it.isNotBlank() }.joinToString(" - "))
            }
        } catch (failure: UnifiException) {
            throw NetworkControllerException(failure.message.orEmpty())
        }

        override fun sites(apiKey: String, consoleId: String): List<ControllerOption> = try {
            UnifiClient.sites(apiKey, consoleId).map { site ->
                ControllerOption(site.id, site.name, site.reference.takeIf { it.isNotBlank() }?.let { tr("Referencia: {0}", it) }.orEmpty())
            }
        } catch (failure: UnifiException) {
            throw NetworkControllerException(failure.message.orEmpty())
        }

        override fun wifiNetworks(apiKey: String, consoleId: String, siteId: String): List<String> = try {
            UnifiClient.wifiNetworks(apiKey, consoleId, siteId)
        } catch (failure: UnifiException) {
            throw NetworkControllerException(failure.message.orEmpty())
        }
    }

    @Volatile
    var source: Source = Live
}

/** The UniFi connection card of the hotspot's settings screen and its setup steps (consoles, console, site). */
internal object UnifiSettingsUi {
    const val Id = "unifi"

    // Only shown while UniFi is the enabled network controller.
    private fun fields() = listOf(
        UiField(UnifiSettings.ConsoleId, tr("ID de consola"), help = tr("Para cambiar de consola borralo y guarda; volvera a aparecer Buscar consolas.")),
        UiField(UnifiSettings.SiteId, tr("ID de sitio"), help = tr("Se llena al elegir el sitio despues de la consola.")),
        UiField(UnifiSettings.ApiKey, tr("API key de UniFi"), "password", help = tr("Si ya hay una clave guardada se muestra oculta; dejala asi para conservarla.")),
    )

    /**
     * UniFi connection. Buscar consolas shows only while no console is saved; with a console but no site it offers to pick the
     * site. Clearing the console ID and saving brings the search back.
     */
    fun cards(context: ControllerScreenContext, panels: List<UiNode>): List<UiNode> {
        val host = context.host
        val settings = host.settings(context.tenant)
        val consoleId = settings.consoleId
        val (hint, action) = when {
            !context.canManage -> null to null
            consoleId == null -> tr("Escribe la API key y pulsa Buscar consolas para elegir la consola y el sitio por su nombre.") to
                UiButton(tr("Buscar consolas"), host.stepRequest(Id, "consoles"))
            settings.siteId == null -> tr("Falta elegir el sitio de la consola.") to UiButton(tr("Elegir sitio"), host.stepRequest(Id, "console", consoleId))
            else -> null to null
        }
        val card = UiCard(
            title = tr("Conexion con UniFi"),
            actions = listOfNotNull(action),
            children = listOfNotNull(
                hint?.let { UiText(it, UiTextStyle.Caption) },
                host.settingsForm(Id, fields(), context.canManage, context.values),
            ),
        )
        return listOf<UiNode>(card) + panels
    }

    /**
     * Picks the UniFi console and site by name: "consoles" saves a typed API key and lists its consoles, "console" saves one and lists
     * its sites (a single site is chosen right away) and "site" saves the site. Other typed values stay in the form without being saved.
     */
    fun step(context: ControllerScreenContext, actor: ActivityActor, step: String, id: String?, posted: Map<String, String>): ControllerStepResult {
        val host = context.host
        var settings = host.settings(context.tenant)
        fun store(vararg changes: Pair<String, String>) {
            settings = host.store(context.tenant, actor, changes.toMap())
        }
        fun result(text: String, tone: String, panel: UiNode? = null) = ControllerStepResult(text, tone, panel)
        val missingKey = { result(tr("Escribe la API key de UniFi y vuelve a buscar."), UiTone.Warning) }
        return try {
            when (step) {
                "consoles" -> {
                    posted[UnifiSettings.ApiKey]?.let { store(UnifiSettings.ApiKey to it) }
                    val apiKey = settings.apiKey ?: return missingKey()
                    val consoles = UnifiOptions.source.consoles(apiKey)
                    result(tr("{0} consola(s) encontradas. Elige la del hotspot.", consoles.size), UiTone.Success, consolePicker(host, consoles, settings.consoleId))
                }
                "console" -> {
                    val consoleId = id?.takeIf { it.isNotBlank() } ?: return result(tr("Elige una consola de la lista."), UiTone.Warning)
                    if (consoleId != settings.consoleId) store(UnifiSettings.ConsoleId to consoleId, UnifiSettings.SiteId to "") else store(UnifiSettings.ConsoleId to consoleId)
                    val apiKey = settings.apiKey ?: return missingKey()
                    val sites = UnifiOptions.source.sites(apiKey, consoleId)
                    if (sites.size == 1) {
                        store(UnifiSettings.SiteId to sites.single().id)
                        result(tr("Consola guardada y sitio \"{0}\" seleccionado.", sites.single().name), UiTone.Success)
                    } else {
                        result(tr("Consola guardada. Ahora elige el sitio."), UiTone.Success, sitePicker(host, sites, settings.siteId))
                    }
                }
                "site" -> {
                    val siteId = id?.takeIf { it.isNotBlank() } ?: return result(tr("Elige un sitio de la lista."), UiTone.Warning)
                    store(UnifiSettings.SiteId to siteId)
                    result(tr("Sitio guardado. UniFi quedo configurado."), UiTone.Success)
                }
                else -> result(tr("Paso de UniFi desconocido."), UiTone.Danger)
            }
        } catch (failure: HotspotControllerValidation) {
            result(failure.message.orEmpty(), UiTone.Danger)
        } catch (failure: NetworkControllerException) {
            result(failure.message.orEmpty(), UiTone.Danger)
        }
    }

    private fun consolePicker(host: HotspotControllerHost, consoles: List<ControllerOption>, selectedId: String?): UiNode = UiCard(
        title = tr("Selecciona la consola"),
        children = if (consoles.isEmpty()) {
            listOf(UiText(tr("La API key no tiene acceso a ninguna consola."), UiTextStyle.Caption))
        } else {
            listOf(
                UiGrid(
                    minItemWidth = 260,
                    children = consoles.map { console ->
                        UiCard(
                            title = console.name,
                            children = listOfNotNull(
                                UiText(console.detail.ifBlank { tr("Consola UniFi") }, UiTextStyle.Caption),
                                UiText(console.id, UiTextStyle.Caption),
                                if (console.id == selectedId) UiStatus(tr("Seleccionada"), UiTone.Success) else null,
                                UiButton(tr("Usar esta consola"), host.stepRequest(Id, "console", console.id)),
                            ),
                        )
                    },
                ),
            )
        },
    )

    private fun sitePicker(host: HotspotControllerHost, sites: List<ControllerOption>, selectedId: String?): UiNode = UiCard(
        title = tr("Selecciona el sitio"),
        children = if (sites.isEmpty()) {
            listOf(UiText(tr("Esta consola no tiene sitios disponibles en la API de UniFi."), UiTextStyle.Caption))
        } else {
            listOf(
                UiGrid(
                    minItemWidth = 260,
                    children = sites.map { site ->
                        UiCard(
                            title = site.name,
                            children = listOfNotNull(
                                site.detail.takeIf { it.isNotBlank() }?.let { UiText(it, UiTextStyle.Caption) },
                                UiText(site.id, UiTextStyle.Caption),
                                if (site.id == selectedId) UiStatus(tr("Seleccionado"), UiTone.Success) else null,
                                UiButton(tr("Usar este sitio"), host.stepRequest(Id, "site", site.id)),
                            ),
                        )
                    },
                ),
            )
        },
    )
}
