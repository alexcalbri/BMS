package com.ideasdeveloper.bms.server.outbound

import com.ideasdeveloper.bms.server.extensions.ExtensionPermissions
import java.sql.Connection

/**
 * Conexion con un servicio externo compartida por las extensiones de una empresa (tabla integration_connections, tenant
 * V009). Sirve para que quien instala varias extensiones de un mismo servicio (una por modulo) escriba el token una sola vez:
 * cada extension usa primero su propio token y, si no tiene, el compartido.
 *
 * Solo guarda el valor YA SELLADO (enc:v1:..., con la llave de datos de la empresa): sellar y abrir lo hace la extension
 * con su host, igual que su propio token. Solo debe leerla una extension que declare el permiso [permission] del servicio
 * en su manifiesto (lo revisa el validador de paquetes al instalarla, y la pantalla de instalacion lo muestra). El control
 * es declarativo, como el resto de permisos de extension: declarar "connections.<servicio>" equivale a poder usar el token
 * de ese servicio de toda la empresa. El Core no conoce los servicios: es valido el que declare algun paquete cargado
 * (un paquete quitado ya no lo declara, y sus filas siguen en la tabla). Compartirla es una decision explicita en la
 * pantalla de la extension.
 */
object IntegrationConnections {
    const val Table = "integration_connections"
    private val servicePattern = Regex("^[a-z][a-z0-9_]{0,62}$")

    // Services some loaded package declares as "connections.<service>"; set by the registry when it links the extensions.
    @Volatile private var declared: Set<String> = emptySet()

    /** Set by the extension registry at startup. Not for modules. */
    internal fun receiveDeclared(services: Set<String>) {
        declared = services.filter { servicePattern.matches(it) }.toSet()
    }

    /** Permiso de extension para leer y escribir la conexion compartida de [service], p. ej. "connections.<servicio>". */
    fun permission(service: String): String = "${ExtensionPermissions.ConnectionsPrefix}${requirePattern(service)}"

    /** El valor sellado de la conexion compartida, o null si no hay. */
    fun sealed(tenant: Connection, service: String): String? =
        tenant.prepareStatement("SELECT secret FROM $Table WHERE service = ?").use { query ->
            query.setString(1, requireService(service))
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1)?.takeIf { it.isNotBlank() } else null }
        }

    /** Guarda (upsert) el valor ya sellado; null o vacio quita la conexion compartida. */
    fun save(tenant: Connection, service: String, sealed: String?, updatedBy: String?) {
        val id = requireService(service)
        if (sealed.isNullOrBlank()) {
            tenant.prepareStatement("DELETE FROM $Table WHERE service = ?").use { delete ->
                delete.setString(1, id)
                delete.executeUpdate()
            }
            return
        }
        tenant.prepareStatement(
            """
            INSERT INTO $Table (service, secret, updated_by) VALUES (?, ?, ?)
            ON CONFLICT (service) DO UPDATE SET secret = EXCLUDED.secret, updated_by = EXCLUDED.updated_by, updated_at = CURRENT_TIMESTAMP
            """.trimIndent()
        ).use { upsert ->
            upsert.setString(1, id)
            upsert.setString(2, sealed)
            upsert.setString(3, updatedBy?.take(200))
            upsert.executeUpdate()
        }
    }

    private fun requirePattern(service: String): String {
        require(servicePattern.matches(service)) { "Servicio invalido." }
        return service
    }

    private fun requireService(service: String): String {
        require(servicePattern.matches(service) && service in declared) { "Servicio invalido." }
        return service
    }
}
