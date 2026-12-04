package com.ideasdeveloper.bms.modules.hotspot

import com.ideasdeveloper.bms.modules.hotspot.api.ControllerSettings
import com.ideasdeveloper.bms.modules.hotspot.api.GuestLimits
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.time.LocalTime
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

class HotspotValidationException(message: String) : Exception(message)

data class HotspotSettings(
    val domain: String?,
    val networkName: String,
    val portalTitle: String,
    val portalSubtitle: String,
    val logoUrl: String?,
    val consentText: String,
    val termsUrl: String?,
    val privacyUrl: String?,
    val footerText: String,
    val successUrl: String?,
    val accessMinutes: Int,
    val dataLimitMb: Int,
    val rxKbps: Int,
    val txKbps: Int,
    val reconnectMinutes: Int,
    val codeTtlMinutes: Int,
    val emailSubject: String,
    val crmAccessEnabled: Boolean,
    val crmStageId: UUID?,
    val crmScheduleMode: String,
    val crmCheckIntervalMinutes: Int,
    val crmCheckTime: LocalTime,
    // Ceiling of NEW customers the public form creates per hour in the whole company (an abuse brake, generous on purpose).
    val newCustomersPerHour: Int = DefaultNewCustomersPerHour,
    // Colors set in Hotspot > Diseno; a missing one uses the company's.
    val portalColors: PortalColors = PortalColors(),
    // Colors the portal uses (own, else the company's, else BMS's), set by the portal for each request.
    val brand: PortalBrand = PortalBrand.Bms,
    // Custom HTML of the entry views by view id (hotspot_portal_templates), loaded by the portal.
    val templates: Map<String, String> = emptyMap(),
    // Values of the fields the network controller extensions declare (form key -> value, secrets included), read from their columns.
    // Only the columns that exist are here; nothing outside these keys is ever written for a controller.
    val controllerValues: Map<String, String?> = emptyMap(),
    // Secret fields whose stored value is sealed and could not be opened (form key -> the stored sealed value): the controller sees them
    // as empty, and a save writes the stored value back instead of erasing it.
    val unreadableSecrets: Map<String, String> = emptyMap(),
) {
    // Pages opened after connecting; the setting holds them separated by commas.
    val successUrls: List<String>
        get() = successUrl.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /** What controller [controller] receives: its own values and the guest limits, nothing else. */
    fun forController(controller: LinkedController) = ControllerSettings(
        controller.fields.associate { it.key to controllerValues[it.key] },
        GuestLimits(accessMinutes, dataLimitMb, rxKbps, txKbps),
    )

    // Never prints the controller's values: they can be secrets (API keys), opened or sealed.
    override fun toString(): String = "HotspotSettings(domain=$domain, networkName=$networkName)"
}

const val DefaultNewCustomersPerHour = 300

object HotspotSettingsRepository {
    private val domainPattern = Regex("^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]$")

    fun load(connection: Connection): HotspotSettings = connection.prepareStatement(
        "SELECT * FROM hotspot_settings WHERE id = 1"
    ).use { query ->
        query.executeQuery().use { rows ->
            if (!rows.next()) throw IllegalStateException("hotspot_settings is empty")
            val columns = (1..rows.metaData.columnCount).map { rows.metaData.getColumnName(it) }.toSet()
            // The controllers' columns that exist (a declared column that is missing is ignored, so it is never written).
            val fields = HotspotModuleExtensions.fields().filter { it.column in columns && it.column !in ReservedSettingsColumns }
            // A secret is opened here (the stored one is sealed with the company's data key); a legacy plain value is used as it is.
            val opened = fields.associate { it.key to if (it.secret) HotspotSecrets.open(connection, it.key, rows.getString(it.column)) else HotspotSecrets.Opened(rows.getString(it.column)) }
            rows.toSettings().copy(
                controllerValues = opened.mapValues { it.value.value },
                unreadableSecrets = opened.mapNotNull { (key, value) -> value.unreadableRaw?.let { key to it } }.toMap(),
            )
        }
    }

    /**
     * Applies the editable fields present in [values] over [current] and validates the result.
     * Blank secret fields keep the stored secret so the client never needs to read it back. Of the network controllers' fields
     * only those of [activeController] are applied: a key of another controller (or of none) is ignored.
     */
    fun merge(current: HotspotSettings, values: JsonObject, activeController: String? = null): HotspotSettings {
        fun text(key: String): String? = values[key]?.jsonPrimitive?.contentOrNull?.trim()
        fun optional(key: String, fallback: String?): String? = if (values.containsKey(key)) text(key)?.takeIf { it.isNotBlank() } else fallback
        fun required(key: String, fallback: String, label: String): String {
            if (!values.containsKey(key)) return fallback
            return text(key)?.takeIf { it.isNotBlank() } ?: throw HotspotValidationException(tr("{0} es obligatorio.", tr(label)))
        }
        fun number(key: String, fallback: Int, range: IntRange, label: String): Int {
            if (!values.containsKey(key)) return fallback
            val value = text(key)?.toIntOrNull() ?: throw HotspotValidationException(tr("{0} debe ser un numero entero.", tr(label)))
            if (value !in range) throw HotspotValidationException(tr("{0} debe estar entre {1} y {2}.", tr(label), range.first, range.last))
            return value
        }
        fun boolean(key: String, fallback: Boolean): Boolean {
            if (!values.containsKey(key)) return fallback
            return values[key]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
                ?: throw HotspotValidationException(tr("El valor de {0} no es valido.", key))
        }
        // Empty or the unchanged mask keeps the saved secret.
        // The "unreadable" notice of the form also keeps it. A typed value is never a sealed one (rejected before anything else is saved).
        fun secret(key: String, fallback: String?): String? {
            val typed = text(key)?.takeIf { it.isNotBlank() && it != SecretMask && !HotspotSecrets.isUnreadableFormText(it) }
            if (typed != null) HotspotSecrets.rejectSealedPrefix(typed)
            return typed ?: fallback
        }

        val merged = HotspotSettings(
            domain = optional("domain", current.domain)?.lowercase()?.removeSuffix("."),
            networkName = required("networkName", current.networkName, msg("El nombre de la red")),
            portalTitle = required("portalTitle", current.portalTitle, msg("El titulo del portal")),
            portalSubtitle = if (values.containsKey("portalSubtitle")) text("portalSubtitle").orEmpty() else current.portalSubtitle,
            logoUrl = optional("logoUrl", current.logoUrl),
            consentText = required("consentText", current.consentText, msg("El texto de consentimiento")),
            termsUrl = optional("termsUrl", current.termsUrl),
            privacyUrl = optional("privacyUrl", current.privacyUrl),
            footerText = if (values.containsKey("footerText")) text("footerText").orEmpty() else current.footerText,
            successUrl = optional("successUrl", current.successUrl)?.let(::normalizeUrlList),
            accessMinutes = number("accessMinutes", current.accessMinutes, 1..10080, msg("El tiempo de acceso")),
            dataLimitMb = number("dataLimitMb", current.dataLimitMb, 0..1048576, msg("El limite de datos")),
            rxKbps = number("rxKbps", current.rxKbps, 0..10000000, msg("La velocidad de descarga")),
            txKbps = number("txKbps", current.txKbps, 0..10000000, msg("La velocidad de subida")),
            reconnectMinutes = number("reconnectMinutes", current.reconnectMinutes, 0..525600, msg("El tiempo de reconexion")),
            codeTtlMinutes = number("codeTtlMinutes", current.codeTtlMinutes, 1..1440, msg("La vigencia del codigo")),
            emailSubject = required("emailSubject", current.emailSubject, msg("El asunto del correo")),
            crmAccessEnabled = boolean("crmAccessEnabled", current.crmAccessEnabled),
            crmStageId = optional("crmStageId", current.crmStageId?.toString())?.let {
                runCatching { UUID.fromString(it) }.getOrNull()
                    ?: throw HotspotValidationException(tr("El estado del CRM no es valido."))
            },
            crmScheduleMode = when (required("crmScheduleMode", current.crmScheduleMode, msg("La programacion del CRM"))) {
                "Cada intervalo" -> "interval"
                "Diario a una hora" -> "daily"
                "interval", "daily" -> required("crmScheduleMode", current.crmScheduleMode, msg("La programacion del CRM"))
                else -> throw HotspotValidationException(tr("Elige una programacion del CRM valida."))
            },
            crmCheckIntervalMinutes = number("crmCheckIntervalMinutes", current.crmCheckIntervalMinutes, 1..10080, msg("El intervalo del CRM")),
            crmCheckTime = if (values.containsKey("crmCheckTime")) {
                runCatching { LocalTime.parse(text("crmCheckTime").orEmpty()) }.getOrNull()
                    ?: throw HotspotValidationException(tr("La hora de revision debe tener el formato HH:mm."))
            } else current.crmCheckTime,
            newCustomersPerHour = number("newCustomersPerHour", current.newCustomersPerHour, 10..100000, msg("El maximo de clientes nuevos por hora")),
            portalColors = current.portalColors,
            controllerValues = controllerValues(current, activeController, ::optional, ::secret),
            // An unreadable secret stays so until a new value is typed.
            unreadableSecrets = current.unreadableSecrets,
        )
        if (merged.crmAccessEnabled && merged.crmStageId == null) {
            throw HotspotValidationException(tr("Selecciona el estado del embudo del CRM que permite el acceso."))
        }
        if (merged.crmScheduleMode !in setOf("daily", "interval")) {
            throw HotspotValidationException(tr("Elige una programacion del CRM valida."))
        }
        validate(merged)
        val controller = activeController?.let(HotspotModuleExtensions::providerFor)
        controller?.validate(controller.fields.associate { it.key to merged.controllerValues[it.key] })?.let { throw HotspotValidationException(it) }
        return merged
    }

    // The values of the active controller's declared fields over what is stored; a secret keeps the stored value when blank or masked.
    private fun controllerValues(
        current: HotspotSettings,
        activeController: String?,
        optional: (String, String?) -> String?,
        secret: (String, String?) -> String?,
    ): Map<String, String?> {
        val fields = activeController?.let(HotspotModuleExtensions::providerFor)?.fields.orEmpty()
        return current.controllerValues + fields.filter { it.key in current.controllerValues }.associate { field ->
            val stored = current.controllerValues[field.key]
            val next = if (field.secret) secret(field.key, stored) else optional(field.key, stored)
            // A new secret can only be saved sealed: without the master key it is refused here, before anything else is saved.
            if (field.secret && next != stored && !next.isNullOrBlank()) HotspotSecrets.requireKey()
            field.key to next
        }
    }

    private fun normalizeUrlList(value: String): String? =
        value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(", ").ifEmpty { null }

    private fun validate(settings: HotspotSettings) {
        settings.domain?.let {
            if (it.length > 253 || !domainPattern.matches(it)) throw HotspotValidationException(tr("El dominio no es valido. Ejemplo: wifi.miempresa.com"))
        }
        (listOfNotNull(settings.logoUrl, settings.termsUrl, settings.privacyUrl) + settings.successUrls).forEach { url ->
            if (!url.startsWith("https://") && !url.startsWith("http://") || url.any { it.isWhitespace() }) {
                throw HotspotValidationException(tr("Las direcciones web deben iniciar con https:// o http:// y no llevar espacios."))
            }
        }
        if (settings.successUrl.orEmpty().length > 4000) throw HotspotValidationException(tr("La lista de direcciones al conectarse es demasiado larga."))
    }

    fun save(connection: Connection, settings: HotspotSettings) {
        // The controllers' own columns: names come from validated declarations (HotspotModuleExtensions), never from a request.
        val controllerColumns = HotspotModuleExtensions.fields().filter { it.key in settings.controllerValues && it.column !in ReservedSettingsColumns }
            .distinctBy { it.column }
        // Secrets go sealed with the company's data key; the rest as they are. Computed before the UPDATE so a refusal changes nothing.
        val controllerValues = controllerColumns.map { column ->
            val value = settings.controllerValues[column.key]
            if (!column.secret || value.isNullOrBlank()) {
                if (column.secret) settings.unreadableSecrets[column.key] ?: value else value
            } else {
                HotspotSecrets.seal(connection, value) { storedRaw(connection, column.column) }
            }
        }
        connection.prepareStatement(
            """
            UPDATE hotspot_settings SET
                ${controllerColumns.joinToString("") { "${it.column} = ?, " }}domain = ?, network_name = ?, portal_title = ?, portal_subtitle = ?, logo_url = ?,
                consent_text = ?, terms_url = ?, privacy_url = ?,
                footer_text = ?, success_url = ?,
                access_minutes = ?, data_limit_mb = ?, rx_kbps = ?, tx_kbps = ?, reconnect_minutes = ?,
                code_ttl_minutes = ?, email_subject = ?,
                crm_access_enabled = ?, crm_stage_id = ?, crm_schedule_mode = ?, crm_check_interval_minutes = ?,
                crm_check_time = ?, new_customers_per_hour = ?,
                updated_at = CURRENT_TIMESTAMP
            WHERE id = 1
            """.trimIndent()
        ).use { update ->
            (controllerValues + listOf<Any?>(
                settings.domain, settings.networkName, settings.portalTitle, settings.portalSubtitle, settings.logoUrl,
                settings.consentText, settings.termsUrl, settings.privacyUrl,
                settings.footerText, settings.successUrl,
                settings.accessMinutes, settings.dataLimitMb, settings.rxKbps, settings.txKbps, settings.reconnectMinutes,
                settings.codeTtlMinutes, settings.emailSubject,
                settings.crmAccessEnabled, settings.crmStageId, settings.crmScheduleMode, settings.crmCheckIntervalMinutes,
                settings.crmCheckTime, settings.newCustomersPerHour,
            )).forEachIndexed { index, value -> update.setObject(index + 1, value) }
            update.executeUpdate()
        }
    }

    // The value as it is stored in [column] (sealed or legacy plain). [column] comes from a validated declaration, never from a request.
    private fun storedRaw(connection: Connection, column: String): String? =
        connection.prepareStatement("SELECT $column FROM hotspot_settings WHERE id = 1").use { query ->
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }

    // Placeholder shown instead of a saved secret; sending it back unchanged keeps the secret.
    private const val SecretMask = "********"

    private fun masked(secret: String?): String = if (secret.isNullOrBlank()) "" else SecretMask

    // Values for the generic form. Secrets are never sent back; a saved one shows as [SecretMask].
    fun toFormValues(
        settings: HotspotSettings,
        domainStatus: String,
        sendingAvailable: Boolean,
        crmStageName: String = "",
        // The enabled network controller: only its own fields are part of the form values.
        activeController: String? = null,
    ): Map<String, String> {
        val own = activeController?.let(HotspotModuleExtensions::providerFor)?.fields.orEmpty().filter { it.key in settings.controllerValues }
        val values = mapOf(
            "domain" to settings.domain.orEmpty(),
            "portalUrl" to settings.domain?.let { "$it/guest/s/default/" }.orEmpty(),
            "domainStatus" to domainStatus,
        ) + own.associate {
            it.key to when {
                !it.secret -> settings.controllerValues[it.key].orEmpty()
                it.key in settings.unreadableSecrets -> HotspotSecrets.UnreadableFormText
                else -> masked(settings.controllerValues[it.key])
            }
        } + mapOf(
            "accessMinutes" to settings.accessMinutes.toString(),
            "dataLimitMb" to settings.dataLimitMb.toString(),
            "rxKbps" to settings.rxKbps.toString(),
            "txKbps" to settings.txKbps.toString(),
            "reconnectMinutes" to settings.reconnectMinutes.toString(),
            "codeTtlMinutes" to settings.codeTtlMinutes.toString(),
            "newCustomersPerHour" to settings.newCustomersPerHour.toString(),
            "mailSource" to if (sendingAvailable) tr("SMTP de la empresa (o del servidor): listo") else tr("Sin SMTP: configura el correo de la empresa"),
            "emailSubject" to settings.emailSubject,
            "networkName" to settings.networkName,
            "portalTitle" to settings.portalTitle,
            "portalSubtitle" to settings.portalSubtitle,
            "logoUrl" to settings.logoUrl.orEmpty(),
            "consentText" to settings.consentText,
            "termsUrl" to settings.termsUrl.orEmpty(),
            "privacyUrl" to settings.privacyUrl.orEmpty(),
            "footerText" to settings.footerText,
            "successUrl" to settings.successUrl.orEmpty(),
            "crmAccessEnabled" to settings.crmAccessEnabled.toString(),
            "crmStageId" to settings.crmStageId?.toString().orEmpty(),
            "crmStage" to crmStageName,
            "crmScheduleMode" to if (settings.crmScheduleMode == "daily") "Diario a una hora" else "Cada intervalo",
            "crmCheckIntervalMinutes" to settings.crmCheckIntervalMinutes.toString(),
            "crmCheckTime" to settings.crmCheckTime.toString(),
        )
        return values
    }

    private fun ResultSet.toSettings() = HotspotSettings(
        domain = getString("domain"),
        networkName = getString("network_name"),
        portalTitle = getString("portal_title"),
        portalSubtitle = getString("portal_subtitle"),
        logoUrl = getString("logo_url"),
        consentText = getString("consent_text"),
        termsUrl = getString("terms_url"),
        privacyUrl = getString("privacy_url"),
        footerText = getString("footer_text"),
        successUrl = getString("success_url"),
        accessMinutes = getInt("access_minutes"),
        dataLimitMb = getInt("data_limit_mb"),
        rxKbps = getInt("rx_kbps"),
        txKbps = getInt("tx_kbps"),
        reconnectMinutes = getInt("reconnect_minutes"),
        codeTtlMinutes = getInt("code_ttl_minutes"),
        emailSubject = getString("email_subject"),
        crmAccessEnabled = getBoolean("crm_access_enabled"),
        crmStageId = getObject("crm_stage_id", UUID::class.java),
        crmScheduleMode = getString("crm_schedule_mode"),
        crmCheckIntervalMinutes = getInt("crm_check_interval_minutes"),
        crmCheckTime = getObject("crm_check_time", java.time.LocalTime::class.java),
        newCustomersPerHour = getInt("new_customers_per_hour"),
        portalColors = PortalColors(
            primary = getString("portal_primary_color")?.trim(),
            secondary = getString("portal_secondary_color")?.trim(),
            text = getString("portal_text_color")?.trim(),
        ),
    )

    /**
     * Validates and saves the portal colors of Hotspot > Diseno; a blank one goes back to the
     * company's color. Values are #RRGGBB.
     */
    fun saveColors(connection: Connection, primary: String?, secondary: String?, text: String?): PortalColors {
        fun color(value: String?, label: String): String? {
            val trimmed = value?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            val normalized = if (trimmed.startsWith("#")) trimmed else "#$trimmed"
            if (!PortalBrand.isColor(normalized)) throw HotspotValidationException(tr("{0} debe tener el formato #RRGGBB, por ejemplo #667EEA.", tr(label)))
            return normalized.uppercase()
        }
        val colors = PortalColors(
            primary = color(primary, msg("El color principal")),
            secondary = color(secondary, msg("El color secundario")),
            text = color(text, msg("El color del texto")),
        )
        connection.prepareStatement(
            "UPDATE hotspot_settings SET portal_primary_color = ?, portal_secondary_color = ?, portal_text_color = ?, updated_at = CURRENT_TIMESTAMP WHERE id = 1"
        ).use { update ->
            update.setString(1, colors.primary)
            update.setString(2, colors.secondary)
            update.setString(3, colors.text)
            update.executeUpdate()
        }
        return colors
    }
}

/** Colors set in Hotspot > Diseno (#RRGGBB); null uses the company's color. */
data class PortalColors(val primary: String? = null, val secondary: String? = null, val text: String? = null)

/**
 * Colors of the portal: the ones set in Hotspot > Diseno, else the company's (Empresa > primary,
 * secondary and accent), which are BMS's own colors until the company changes them.
 */
data class PortalBrand(val primary: String, val secondary: String, val onPrimary: String) {
    /** [own] colors of the hotspot over these (the company's). */
    fun with(own: PortalColors): PortalBrand = PortalBrand(
        primary = own.primary?.takeIf(::isColor) ?: primary,
        secondary = own.secondary?.takeIf(::isColor) ?: secondary,
        onPrimary = own.text?.takeIf(::isColor) ?: onPrimary,
    )

    companion object {
        // Same defaults as a new company and the app theme.
        val Bms = PortalBrand(primary = "#667EEA", secondary = "#764BA2", onPrimary = "#FFFFFF")
        private val colorPattern = Regex("^#[0-9A-Fa-f]{6}$")

        fun isColor(value: String) = colorPattern.matches(value)

        /** The company's colors; any missing or invalid one falls back to BMS's. */
        fun of(primary: String?, secondary: String?, onPrimary: String?): PortalBrand = PortalBrand(
            primary = primary?.trim()?.takeIf { colorPattern.matches(it) } ?: Bms.primary,
            secondary = secondary?.trim()?.takeIf { colorPattern.matches(it) } ?: Bms.secondary,
            onPrimary = onPrimary?.trim()?.takeIf { colorPattern.matches(it) } ?: Bms.onPrimary,
        )
    }
}
