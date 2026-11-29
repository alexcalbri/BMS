package com.ideasdeveloper.bms.modules.crm.api

import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.extensions.ExtensionAccess
import com.ideasdeveloper.bms.server.extensions.ExtensionManifest
import com.ideasdeveloper.bms.server.extensions.ExtensionSource
import com.ideasdeveloper.bms.server.extensions.ExtensionStatus
import com.ideasdeveloper.bms.server.extensions.ExtensionUninstallDefinition
import com.ideasdeveloper.bms.server.extensions.ExtensionUninstallOption
import com.ideasdeveloper.bms.server.extensions.UninstallItem
import com.ideasdeveloper.bms.server.http.PublicOrigin
import com.ideasdeveloper.bms.server.http.receiveBoundedBytesOr413
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiText
import com.ideasdeveloper.bms.ui.UiTone
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import java.sql.Connection
import java.sql.SQLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.ideasdeveloper.bms.modules.crm.CrmModule
import com.ideasdeveloper.bms.modules.crm.CrmModuleExtensions

/** Permisos propios del CRM que sus extensiones pueden declarar (ModuleDefinition.extensionPermissions). */
object CrmExtensionPermissions {
    const val LeadsCreate = "crm.leads.create"
    const val LeadsUpdate = "crm.leads.update"
    const val FieldsCreate = "crm.fields.create"
    const val MessagesWrite = "crm.messages.write"
    const val ItemsWrite = "crm.items.write"
    const val ReservationsWrite = "crm.reservations.write"

    /** Leer leads, notas y archivos para enviarlos a un servicio externo (extensiones que son OutboundSink del CRM). */
    const val LeadsExport = "crm.leads.export"

    val all = listOf(LeadsCreate, LeadsUpdate, FieldsCreate, MessagesWrite, ItemsWrite, ReservationsWrite, LeadsExport)
}

/** Utilidades comunes de las extensiones del CRM: estado en la empresa, manifiestos y rutas publicas. */
object CrmExtensions {
    // Version de los manifiestos que arma [manifest] (extensiones de prueba); sube cuando cambian sus permisos u opciones. No es contrato.
    private const val ManifestVersion = "2.0.0"

    /** Primera version del CRM con crm.api (CRM 0.40.0, extensionApiSince): las extensiones 2.x la exigen y las 1.x quedan incompatibles. */
    const val MinModuleVersion = "0.40.0"

    /** El nombre de la extension enlazada (su manifiesto); si no esta enlazada, su id. */
    fun displayName(id: String): String =
        CrmModuleExtensions.linkedExtensions().firstOrNull { it.manifest.id == id }?.manifest?.displayName?.takeIf { it.isNotBlank() } ?: id

    fun manifest(
        id: String,
        description: String,
        permissions: List<String>,
        options: List<ExtensionUninstallOption> = emptyList(),
    ) = ExtensionManifest(
        id = id,
        module = CrmModule.id,
        displayName = displayName(id),
        description = description,
        version = ManifestVersion,
        minModuleVersion = MinModuleVersion,
        source = ExtensionSource(),
        permissions = permissions,
        // La configuracion vive en las pantallas y tablas del CRM: ningun ajuste es obligatorio para activarla.
        settings = emptyList(),
        uninstall = ExtensionUninstallDefinition(options),
    )

    // ---- Estado en la empresa ----

    /**
     * tenant_extensions.status de la extension, o nulo si no esta instalada (o la tabla aun no existe). Igual que el Core
     * (ExtensionStorage.activeStatus): una fila `enabled` cuyo esquema es de otra version que la del codigo enlazado cuenta como
     * `incompatible`, y el codigo de una version nunca corre contra una empresa cuyas migraciones van atrasadas.
     */
    fun status(tenant: Connection, id: String): String? = try {
        tenant.prepareStatement("SELECT status, version FROM tenant_extensions WHERE extension_id = ?").use { query ->
            query.setString(1, id)
            query.executeQuery().use { rows ->
                if (!rows.next()) {
                    null
                } else {
                    val status = rows.getString(1)
                    val loaded = CrmModuleExtensions.linkedExtensions().firstOrNull { it.manifest.id == id }?.manifest?.version
                    if (status == ExtensionStatus.Enabled && loaded != null && rows.getString(2) != loaded) ExtensionStatus.Incompatible else status
                }
            }
        }
    } catch (failure: SQLException) {
        null
    }

    fun isEnabled(tenant: Connection, id: String): Boolean = status(tenant, id) == ExtensionStatus.Enabled

    /** Mensaje de las acciones y trabajos cuando la extension no esta activa en la empresa. */
    fun inactiveMessage(id: String) = tr("La extension {0} no esta activa en esta empresa.", displayName(id))

    /** El mensaje de [inactiveMessage] si la extension no esta activa, o nulo. */
    fun inactive(tenant: Connection, id: String): String? = if (isEnabled(tenant, id)) null else inactiveMessage(id)

    /** Lo que muestran las pantallas de integraciones cuando la extension no esta activa; nulo si lo esta. */
    fun missingNodes(tenant: Connection, id: String): List<UiNode>? = when (status(tenant, id)) {
        ExtensionStatus.Enabled -> null
        ExtensionStatus.Installed, ExtensionStatus.Disabled -> listOf(notice(id, tr("La extension {0} esta desactivada. Activala desde Empresa > Extensiones.", displayName(id))))
        ExtensionStatus.Incompatible -> listOf(notice(id, tr("La extension {0} es incompatible con esta version del CRM. Revisala desde Empresa > Extensiones.", displayName(id))))
        else -> listOf(notice(id, tr("Instala la extension {0} desde Empresa > Extensiones.", displayName(id))))
    }

    private fun notice(id: String, text: String): UiNode = UiCard(listOf(UiText(text, tone = UiTone.Warning)), title = displayName(id))

    // ---- Conteos para la vista previa de desinstalacion ----

    fun count(tenant: Connection, sql: String, vararg binds: String): Int = try {
        tenant.prepareStatement(sql).use { query ->
            binds.forEachIndexed { index, value -> query.setString(index + 1, value) }
            query.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) else 0 }
        }
    } catch (failure: SQLException) {
        0
    }

    fun update(tenant: Connection, sql: String, vararg binds: String): Int =
        tenant.prepareStatement(sql).use { statement ->
            binds.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeUpdate()
        }

    fun item(optionId: String?, label: String, count: Int, action: String) = UninstallItem(optionId, label, count, action)

    // ---- Rutas publicas ----

    /** Maximo del cuerpo de un webhook entrante. */
    const val MaxWebhookBytes = 1024 * 1024

    /** Cuerpo del webhook, a lo sumo [MaxWebhookBytes]; si es mayor responde 413 y devuelve nulo (nunca lo lee entero en memoria). */
    suspend fun readBody(call: ApplicationCall): ByteArray? = call.receiveBoundedBytesOr413(MaxWebhookBytes)

    // https://host de este servidor como lo vio el cliente: la base configurada (BMS_PUBLIC_BASE_URL) o el Host validado; ver PublicOrigin.
    fun publicBase(call: ApplicationCall): String = PublicOrigin.forRequest(call)

    /**
     * Abre la base de la empresa de un webhook y corre [block]; responde 404 (y devuelve nulo) cuando la empresa no existe o la
     * extension no esta activa en ella. [block] devuelve lo que responde la ruta.
     */
    suspend fun <T> withEnabledTenant(
        call: ApplicationCall,
        access: ExtensionAccess,
        company: String,
        // Los webhooks publicos responden igual (403, sin cuerpo) cuando la empresa no existe y cuando la firma es invalida.
        missing: HttpStatusCode = HttpStatusCode.NotFound,
        block: (Connection) -> T,
    ): T? {
        val connection = withContext(Dispatchers.IO) { access.enabledTenant(company) }
        if (connection == null) {
            call.respond(missing)
            return null
        }
        return try {
            connection.use { tenant -> withContext(Dispatchers.IO) { block(tenant) } }
        } catch (failure: SQLException) {
            call.respond(HttpStatusCode.InternalServerError)
            null
        }
    }
}
