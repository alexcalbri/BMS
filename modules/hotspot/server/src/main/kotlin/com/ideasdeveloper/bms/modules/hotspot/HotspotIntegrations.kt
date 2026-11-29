package com.ideasdeveloper.bms.modules.hotspot

import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import java.sql.Connection

/**
 * An integration the hotspot offers: a network controller ("network") or another module ("module").
 * [namespace] is the catalog that translates [title] and [description] first: the controller's extension
 * (its texts live in that extension's catalog), or null for the hotspot's own.
 */
data class HotspotIntegration(val id: String, val kind: String, val title: String, val description: String, val namespace: String? = null)

/**
 * Integrations of the hotspot; their state lives in hotspot_integrations. Network controllers and
 * Usuarios are defined by the hotspot itself; other modules join as access pass sources
 * ([HotspotPasses]) by registering in hotspot_pass_sources. Only the business owner or a server
 * owner changes them.
 */
object HotspotIntegrations {
    const val Network = "network"
    const val Module = "module"
    // Users of the company connect with their user code on networks set to "Codigo de usuario".
    const val Users = "usuarios"

    // Network controllers come from the enabled extensions; none when no controller extension is installed.
    val controllers: List<LinkedController> get() = HotspotModuleExtensions.controllers()

    // Integrations defined by the hotspot itself (network controllers from extensions + Usuarios).
    val builtIn: List<HotspotIntegration> get() = controllers.map { HotspotIntegration(it.id, Network, it.name, it.description, it.namespace) } +
        HotspotIntegration(
            Users, Module, msg("Usuarios"),
            msg("Los usuarios de la empresa se conectan con su codigo de usuario a las redes con acceso \"Codigo de usuario\"."),
        )

    // Built-in integrations plus the access pass sources registered by other modules.
    fun catalog(connection: Connection): List<HotspotIntegration> = builtIn +
        HotspotPasses.sources(connection).map { source ->
            HotspotIntegration(
                source.id, Module, source.name,
                source.description.ifBlank { msg("Sus clientes se conectan con su codigo de cliente mientras tengan un pase vigente.") },
            )
        }

    fun enabled(connection: Connection): Set<String> = connection.prepareStatement(
        "SELECT id FROM hotspot_integrations WHERE enabled"
    ).use { query ->
        query.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
    }

    fun isEnabled(connection: Connection, id: String): Boolean = id in enabled(connection)

    // The enabled network controller, or null when none is chosen. Two things must hold: the integration is on in hotspot_integrations AND
    // the controller's extension is not explicitly switched off for the company (see [extensionAllows]).
    fun controller(connection: Connection): LinkedController? {
        val enabled = enabled(connection)
        return controllers.firstOrNull { it.id in enabled && extensionAllows(connection, it) }
    }

    /**
     * Whether the company lets the controller's extension run (tenant_extensions, the "Empresa > Extensiones" screen). The portal worked
     * in 1.x with only the integration on, and production uses it with unifi 1.2.0, so the rule is "cut only on an explicit no":
     *  - the controller stops only when the company's row says `disabled` or `removed`;
     *  - no row, or `enabled`, `installed`, `incompatible` or any other status: it keeps working, as in 1.x;
     *  - a controller with its own schema (migrations or runtime tables) must also match the loaded version when the row is `enabled`
     *    (the schema of another version is not safe); one without schema never depends on the version, so there is no cut window while
     *    the company's version catches up at startup.
     * Error reading the table: decided as ALLOWED (with a warning). The portal is the venue's WiFi and must not go down for a read
     * failure; the authorization of each visitor still goes through the controller and its credentials, and an explicit `disabled` is
     * honoured again at the next read. On an open transaction the read runs in a savepoint so a failure does not abort it.
     */
    fun extensionAllows(connection: Connection, controller: LinkedController): Boolean {
        val savepoint = if (connection.autoCommit) null else runCatching { connection.setSavepoint() }.getOrNull()
        return try {
            connection.prepareStatement("SELECT status, version FROM tenant_extensions WHERE extension_id = ?").use { query ->
                query.setString(1, controller.extensionId)
                query.executeQuery().use { rows ->
                    if (!rows.next()) {
                        true
                    } else {
                        val status = rows.getString(1)
                        when {
                            status == "disabled" || status == "removed" -> false
                            status == "enabled" && !controller.schemaFree && controller.extensionVersion.isNotEmpty() ->
                                rows.getString(2) == controller.extensionVersion
                            else -> true
                        }
                    }
                }
            }.also { savepoint?.let { runCatching { connection.releaseSavepoint(it) } } }
        } catch (failure: java.sql.SQLException) {
            savepoint?.let { runCatching { connection.rollback(it) } }
            org.slf4j.LoggerFactory.getLogger(HotspotIntegrations::class.java)
                .warn("No se pudo leer tenant_extensions para {}; el controlador sigue activo", controller.extensionId, failure)
            true
        }
    }

    /**
     * Turns an integration on or off; enabling a network controller disables the other ones. The
     * change is recorded for [actor] in the same transaction when the active set changes.
     */
    fun setEnabled(connection: Connection, id: String, enabled: Boolean, actor: ActivityActor) {
        val known = catalog(connection)
        val integration = known.firstOrNull { it.id == id } ?: throw HotspotValidationException(tr("Integracion desconocida."))
        val titles = known.associate { it.id to it.title }
        val before = HotspotIntegrations.enabled(connection)
        val after = when {
            enabled && integration.kind == Network -> (before - known.filter { it.kind == Network }.map { it.id }.toSet()) + id
            enabled -> before + id
            else -> before - id
        }
        val autoCommit = connection.autoCommit
        connection.autoCommit = false
        try {
            if (enabled && integration.kind == Network) {
                connection.prepareStatement("UPDATE hotspot_integrations SET enabled = FALSE, updated_at = CURRENT_TIMESTAMP WHERE kind = ? AND id <> ?").use { update ->
                    update.setString(1, Network)
                    update.setString(2, id)
                    update.executeUpdate()
                }
            }
            connection.prepareStatement(
                """
                INSERT INTO hotspot_integrations (id, kind, enabled) VALUES (?, ?, ?)
                ON CONFLICT (id) DO UPDATE SET enabled = EXCLUDED.enabled, updated_at = CURRENT_TIMESTAMP
                """.trimIndent()
            ).use { upsert ->
                upsert.setString(1, id)
                upsert.setString(2, integration.kind)
                upsert.setBoolean(3, enabled)
                upsert.executeUpdate()
            }
            HotspotActivity.integrationChanged(connection, actor, integration, enabled, before, after, titles)
            connection.commit()
        } catch (failure: Exception) {
            connection.rollback()
            throw failure
        } finally {
            connection.autoCommit = autoCommit
        }
    }
}
