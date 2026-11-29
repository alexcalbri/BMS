package com.ideasdeveloper.bms.extensions.unifi

import com.ideasdeveloper.bms.modules.hotspot.api.ControllerSettingField
import com.ideasdeveloper.bms.modules.hotspot.api.ControllerSettings
import com.ideasdeveloper.bms.server.i18n.tr

/**
 * The three settings of UniFi, stored by the hotspot in hotspot_settings (columns `unifi_*`, kept as they were). The API key is a
 * secret: the hotspot masks it in the form and it never reaches a log or a `toString`.
 */
internal object UnifiSettings {
    const val ConsoleId = "unifiConsoleId"
    const val SiteId = "unifiSiteId"
    const val ApiKey = "unifiApiKey"

    val fields = listOf(
        ControllerSettingField(ConsoleId, "unifi_console_id"),
        ControllerSettingField(SiteId, "unifi_site_id"),
        ControllerSettingField(ApiKey, "unifi_api_key", secret = true),
    )

    // Ids of a console or a site go into the URLs of UniFi: only these characters (the console id keeps its ':').
    private val idPattern = Regex("^[A-Za-z0-9:._-]{1,200}$")

    /** The message of the first invalid id, or null (the hotspot calls it with the merged values before saving). */
    fun validate(values: Map<String, String?>): String? {
        val invalid = listOf(values[ConsoleId], values[SiteId]).any { it != null && !idPattern.matches(it) }
        return if (invalid) tr("El identificador de consola o sitio de UniFi no es valido.") else null
    }
}

internal val ControllerSettings.consoleId: String? get() = value(UnifiSettings.ConsoleId)
internal val ControllerSettings.siteId: String? get() = value(UnifiSettings.SiteId)
internal val ControllerSettings.apiKey: String? get() = value(UnifiSettings.ApiKey)

/** Console, site and API key all set. */
internal val ControllerSettings.configured: Boolean get() = consoleId != null && siteId != null && apiKey != null
