package com.ideasdeveloper.bms.extensions.unifi

import com.ideasdeveloper.bms.modules.hotspot.api.ConnectedGuest
import com.ideasdeveloper.bms.modules.hotspot.api.ControllerScreenContext
import com.ideasdeveloper.bms.modules.hotspot.api.ControllerSettingField
import com.ideasdeveloper.bms.modules.hotspot.api.ControllerSettings
import com.ideasdeveloper.bms.modules.hotspot.api.ControllerStepResult
import com.ideasdeveloper.bms.modules.hotspot.api.HotspotControllerHost
import com.ideasdeveloper.bms.modules.hotspot.api.NetworkController
import com.ideasdeveloper.bms.modules.hotspot.api.NetworkControllerException
import com.ideasdeveloper.bms.modules.hotspot.api.NetworkControllerProvider
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.server.extensions.ExtensionManifest
import com.ideasdeveloper.bms.server.extensions.ExtensionPermissions
import com.ideasdeveloper.bms.server.extensions.ExtensionSource
import com.ideasdeveloper.bms.server.extensions.ExtensionSourceType
import com.ideasdeveloper.bms.server.extensions.ServerExtension
import com.ideasdeveloper.bms.server.extensions.ServerExtensionProvider
import com.ideasdeveloper.bms.server.i18n.tr
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap

/**
 * Extension "unifi": el controlador de red UniFi del hotspot. Autoriza/desconecta visitantes y lista
 * las redes WiFi en una consola UniFi via UniFi Site Manager (api.ui.com). No tiene rutas ni tablas
 * propias: los ajustes (consola/sitio/api key) viven en hotspot_settings, en las columnas que declara
 * [settingFields], y llegan en [ControllerSettings]. Dibuja su tarjeta de conexion, sus pasos y sus herramientas MCP.
 */
object UnifiExtension : ServerExtension, NetworkControllerProvider {
    // Debe coincidir con extension.json (el cargador compara id, modulo y version).
    override val manifest = ExtensionManifest(
        id = "unifi",
        module = "hotspot",
        displayName = "UniFi",
        description = "Controlador de red UniFi: autoriza y desconecta a los visitantes del portal en una consola UniFi a traves de UniFi Site Manager (api.ui.com) y lista sus redes WiFi.",
        version = "2.1.0",
        minModuleVersion = "0.18.0", // the hotspot that seals the secret fields (0.18.0) on top of its hotspot.api (BOUNDARY_CLEANUP.md)
        source = ExtensionSource(
            ExtensionSourceType.GitHub,
            "https://github.com/alexcalbri/bms/tree/0000000000000000000000000000000000000000/extensions/unifi",
        ),
        permissions = listOf(ExtensionPermissions.NetworkOutboundPrefix + "api.ui.com"),
    )

    override fun controller(): NetworkController = UnifiController

    override val settingFields: List<ControllerSettingField> get() = UnifiSettings.fields

    override fun validate(values: Map<String, String?>): String? = UnifiSettings.validate(values)

    override fun settingsCards(context: ControllerScreenContext, panels: List<UiNode>): List<UiNode> = UnifiSettingsUi.cards(context, panels)

    override fun setupStep(context: ControllerScreenContext, actor: ActivityActor, step: String, id: String?, posted: Map<String, String>): ControllerStepResult =
        UnifiSettingsUi.step(context, actor, step, id, posted)

    override fun mcpTools(host: HotspotControllerHost): List<McpTool> = UnifiMcpTools.tools(host)

    override val mcpInstructions: String get() = "La API key de UniFi y la consola se configuran en la app."

    // The console, site and API key change in the hotspot's settings; this records them (secrets masked).
    override fun recordConfiguration(connection: Connection, actor: ActivityActor, before: ControllerSettings, after: ControllerSettings) =
        UnifiActivity.record(connection, actor, before, after)
}

/** El [NetworkController] de UniFi; delega en [UnifiClient] (movido del modulo hotspot). */
object UnifiController : NetworkController {
    override val id = "unifi"
    override val name = "UniFi"
    override val description: String get() = tr("Autoriza a los visitantes en una consola UniFi a traves de UniFi Site Manager (api.ui.com).")

    override fun isConfigured(settings: ControllerSettings) = settings.configured

    override fun authorizeGuest(settings: ControllerSettings, mac: String, ssid: String) = UnifiClient.authorizeGuest(settings, mac, ssid)

    override fun disconnectGuest(settings: ControllerSettings, mac: String) = UnifiClient.unauthorizeGuest(settings, mac)

    override fun connectedGuests(settings: ControllerSettings): List<ConnectedGuest> = try {
        UnifiClient.connectedGuests(settings)
    } catch (failure: Exception) {
        throw NetworkControllerException(failure.message.orEmpty())
    }

    // The settings screen lists the SSIDs on every render; a short cache spares a cloud call each time.
    private const val SsidCacheMillis = 60_000L
    private val ssidCache = ConcurrentHashMap<List<String>, Pair<Long, List<String>>>()

    override fun wifiNetworks(settings: ControllerSettings): List<String> {
        if (!settings.configured) throw NetworkControllerException(tr("Configura la consola y el sitio de UniFi primero."))
        val apiKey = settings.apiKey!!
        // The map never holds the key itself (only a hash of it), so a stale entry does not keep the opened key in memory.
        val key = listOf(sha256(apiKey), settings.consoleId!!, settings.siteId!!)
        val now = System.currentTimeMillis()
        ssidCache.entries.removeIf { now - it.value.first >= SsidCacheMillis }
        ssidCache[key]?.let { (_, ssids) -> return ssids }
        return UnifiOptions.source.wifiNetworks(apiKey, key[1], key[2]).also { ssids -> ssidCache[key] = now to ssids }
    }

    private fun sha256(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}

/** Punto de entrada que el servidor instancia al cargar el paquete de la extension (ServiceLoader). */
class UnifiServerExtensionProvider : ServerExtensionProvider {
    override fun create(): ServerExtension = UnifiExtension
}
