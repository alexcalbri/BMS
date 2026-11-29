package com.ideasdeveloper.bms.extensions.unifi

import com.ideasdeveloper.bms.modules.hotspot.api.ControllerSettings
import com.ideasdeveloper.bms.modules.hotspot.api.HotspotControllerHost
import com.ideasdeveloper.bms.modules.hotspot.api.HotspotControllerValidation
import com.ideasdeveloper.bms.modules.hotspot.api.HotspotPermissionIds
import com.ideasdeveloper.bms.modules.hotspot.api.NetworkControllerException
import com.ideasdeveloper.bms.server.modules.McpPreviewRow
import com.ideasdeveloper.bms.server.modules.McpSchema
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.McpToolCall
import com.ideasdeveloper.bms.server.modules.McpToolException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The agent tools to pick the UniFi console and site (the hotspot qualifies them as `hotspot_unifi_*`). The API key is typed in the
 * app and never reaches the agent: the tools use the one saved there.
 */
internal object UnifiMcpTools {
    private const val ConfirmFirst = " Confirma con el usuario antes."

    fun tools(host: HotspotControllerHost): List<McpTool> = listOf(
        McpTool(
            name = "unifi_list_consoles",
            title = "Consolas UniFi",
            description = "Lista las consolas UniFi de la cuenta con la API key guardada en la app, para elegir la del hotspot.",
            permission = HotspotPermissionIds.SettingsManage,
            readOnly = true,
        ) { call -> consoles(host, call) },
        McpTool(
            name = "unifi_choose_console",
            title = "Elegir consola UniFi",
            description = "Guarda la consola UniFi del hotspot y lista sus sitios; si tiene uno solo lo elige.$ConfirmFirst",
            permission = HotspotPermissionIds.SettingsManage,
            // The console is where the portal authorizes every visitor, with the saved API key.
            outbound = true,
            preview = { call -> consolePreview(host, call) },
            inputSchema = McpSchema.obj(mapOf("consoleId" to McpSchema.string("Id de la consola (unifi_list_consoles).")), required = listOf("consoleId")),
        ) { call -> chooseConsole(host, call) },
        McpTool(
            name = "unifi_choose_site",
            title = "Elegir sitio UniFi",
            description = "Guarda el sitio de la consola UniFi donde se autoriza a los visitantes.$ConfirmFirst",
            permission = HotspotPermissionIds.SettingsManage,
            outbound = true,
            preview = { call -> sitePreview(host, call) },
            inputSchema = McpSchema.obj(mapOf("siteId" to McpSchema.string("Id del sitio (unifi_choose_console).")), required = listOf("siteId")),
        ) { call -> chooseSite(host, call) },
    )

    private fun shown(value: String?) = value?.takeIf { it.isNotBlank() } ?: "(vacio)"

    // The UniFi console and site are picked with the API key saved in the app; the key never reaches the agent.
    private fun settings(host: HotspotControllerHost, call: McpToolCall): Pair<ControllerSettings, String> {
        if (!host.isActive(call.tenant, UnifiSettingsUi.Id)) throw McpToolException("Activa la integracion UniFi en Integraciones.")
        val settings = host.settings(call.tenant)
        val apiKey = settings.apiKey ?: throw McpToolException("Escribe la API key de UniFi en la app (Configuracion) y vuelve a intentar.")
        return settings to apiKey
    }

    private fun store(host: HotspotControllerHost, call: McpToolCall, vararg changes: Pair<String, String>): ControllerSettings = try {
        host.store(call.tenant, call.activityActor, changes.toMap())
    } catch (failure: HotspotControllerValidation) {
        throw McpToolException(failure.message.orEmpty())
    }

    private inline fun <T> unifi(block: () -> T): T = try {
        block()
    } catch (failure: NetworkControllerException) {
        throw McpToolException(failure.message.orEmpty())
    }

    private fun consolePreview(host: HotspotControllerHost, call: McpToolCall): List<McpPreviewRow> {
        val (settings, _) = settings(host, call)
        val consoleId = call.requiredString("consoleId", 200)
        return listOf(
            McpPreviewRow("Consola UniFi", "${shown(settings.consoleId)} -> $consoleId"),
            McpPreviewRow("Sitio elegido", if (consoleId != settings.consoleId) "Se borra: hay que elegirlo de nuevo (o se elige solo si la consola tiene uno)" else shown(settings.siteId)),
            McpPreviewRow("Que se envia y a donde", "Se piden los sitios de esa consola a UniFi con la API key guardada. Desde entonces el portal autoriza a los visitantes en esa consola."),
        )
    }

    private fun sitePreview(host: HotspotControllerHost, call: McpToolCall): List<McpPreviewRow> {
        val (settings, _) = settings(host, call)
        if (settings.consoleId == null) throw McpToolException("Elige primero la consola con unifi_choose_console.")
        return listOf(
            McpPreviewRow("Consola UniFi", settings.consoleId.orEmpty()),
            McpPreviewRow("Sitio", "${shown(settings.siteId)} -> ${call.requiredString("siteId", 200)}"),
            McpPreviewRow("Que se envia y a donde", "El portal autorizara a los visitantes en ese sitio de la consola, con la API key guardada."),
        )
    }

    private fun consoles(host: HotspotControllerHost, call: McpToolCall): JsonElement {
        val (settings, apiKey) = settings(host, call)
        val consoles = unifi { UnifiOptions.source.consoles(apiKey) }
        return buildJsonObject {
            put("selected", settings.consoleId?.let(::JsonPrimitive) ?: JsonNull)
            put("consoles", JsonArray(consoles.map { console ->
                buildJsonObject {
                    put("id", console.id)
                    put("name", console.name)
                    put("detail", console.detail)
                }
            }))
        }
    }

    private fun chooseConsole(host: HotspotControllerHost, call: McpToolCall): JsonElement {
        val (settings, apiKey) = settings(host, call)
        val consoleId = call.requiredString("consoleId", 200)
        // Same as the screen: another console clears the site.
        if (consoleId != settings.consoleId) store(host, call, UnifiSettings.ConsoleId to consoleId, UnifiSettings.SiteId to "")
        val sites = unifi { UnifiOptions.source.sites(apiKey, consoleId) }
        if (sites.size == 1) {
            store(host, call, UnifiSettings.SiteId to sites.single().id)
            return buildJsonObject { put("result", "Consola guardada y sitio \"${sites.single().name}\" seleccionado. UniFi quedo configurado.") }
        }
        return buildJsonObject {
            put("result", "Consola guardada. Ahora elige el sitio con unifi_choose_site.")
            put("sites", JsonArray(sites.map { site ->
                buildJsonObject {
                    put("id", site.id)
                    put("name", site.name)
                    put("detail", site.detail)
                }
            }))
        }
    }

    private fun chooseSite(host: HotspotControllerHost, call: McpToolCall): JsonElement {
        val (settings, _) = settings(host, call)
        if (settings.consoleId == null) throw McpToolException("Elige primero la consola con unifi_choose_console.")
        store(host, call, UnifiSettings.SiteId to call.requiredString("siteId", 200))
        return buildJsonObject { put("result", "Sitio guardado. UniFi quedo configurado.") }
    }
}
