package com.ideasdeveloper.bms.extensions.inmobiliaria

import com.ideasdeveloper.bms.modules.crm.api.CrmPermissionIds
import com.ideasdeveloper.bms.modules.crm.api.CrmScreenContext
import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionActionResult
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionPermissions
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionSection
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensions
import com.ideasdeveloper.bms.modules.crm.api.CrmImportKind
import com.ideasdeveloper.bms.modules.crm.api.CrmImportOutcome
import com.ideasdeveloper.bms.modules.crm.api.CrmImportRecord
import com.ideasdeveloper.bms.modules.crm.api.CrmImportTarget
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmScreenProvider
import com.ideasdeveloper.bms.server.extensions.ExtensionAccess
import com.ideasdeveloper.bms.server.extensions.ExtensionContext
import com.ideasdeveloper.bms.server.extensions.ExtensionManifest
import com.ideasdeveloper.bms.server.extensions.ExtensionSource
import com.ideasdeveloper.bms.server.extensions.ExtensionSourceType
import com.ideasdeveloper.bms.server.extensions.ExtensionTextTable
import com.ideasdeveloper.bms.server.extensions.ExtensionUninstallDefinition
import com.ideasdeveloper.bms.server.extensions.ExtensionUninstallOption
import com.ideasdeveloper.bms.server.extensions.ServerExtension
import com.ideasdeveloper.bms.server.extensions.ServerExtensionProvider
import com.ideasdeveloper.bms.server.extensions.UninstallDefault
import com.ideasdeveloper.bms.server.extensions.UninstallItem
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.CustomerReference
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.ui.UiNode
import io.ktor.server.routing.Route
import java.sql.Connection

/**
 * Extension "inmobiliaria": inventario de propiedades, captaciones, transacciones con partes y comisiones, y herramientas MCP
 * para agentes. Aporta sus pantallas al CRM como [CrmScreenProvider]. Sus datos viven en las tablas ext_inmobiliaria__*.
 */
object InmobiliariaServerExtension : ServerExtension, CrmScreenProvider, CrmImportTarget {
    const val ExtensionId = "inmobiliaria"
    const val PropertiesOption = "properties"
    const val DealsOption = "deals"

    // Debe coincidir con extension.json (el cargador compara id, modulo y version).
    override val manifest = ExtensionManifest(
        id = ExtensionId,
        module = "crm",
        displayName = "Inmobiliaria (corretaje)",
        description = "Convierte el CRM en una herramienta de corretaje: inventario de propiedades con enlaces por portal e historial de precios, captaciones, transacciones con partes y comisiones, y herramientas para agentes de IA.",
        version = "2.1.1",
        minModuleVersion = "0.40.0", // the CRM with its crm.api (CRM_EXTENSION_API.md)
        source = ExtensionSource(
            ExtensionSourceType.GitHub,
            "https://github.com/alexcalbri/bms/tree/0000000000000000000000000000000000000000/extensions/inmobiliaria",
        ),
        permissions = listOf(
            CrmExtensionPermissions.ItemsWrite,
            CrmExtensionPermissions.LeadsUpdate,
        ),
        // Los ajustes (moneda y comision por defecto) viven en ext_inmobiliaria__settings: ninguno es obligatorio para activarla.
        settings = emptyList(),
        migrations = listOf("migrations/V001__inmobiliaria.sql", "migrations/V002__text_records.sql"),
        uninstall = ExtensionUninstallDefinition(
            listOf(
                ExtensionUninstallOption(PropertiesOption, "Inventario de propiedades, enlaces e historial de precios", UninstallDefault.Keep),
                ExtensionUninstallOption(DealsOption, "Transacciones y sus partes", UninstallDefault.Keep),
            ),
        ),
    )

    override val migrationPaths = listOf("extensions/inmobiliaria/migrations/V001__inmobiliaria.sql", "extensions/inmobiliaria/migrations/V002__text_records.sql")

    // El Core instala la columna text_original y los disparadores (una migracion de paquete no puede llamar funciones ni crear disparadores).
    override val textTables = listOf(
        ExtensionTextTable(InmobiliariaPropiedadesStore.PropertiesTable, "property", listOf("description", "notes")),
        ExtensionTextTable(InmobiliariaTransaccionesStore.DealsTable, "deal", listOf("comments")),
        ExtensionTextTable(InmobiliariaTransaccionesStore.PartiesTable, "party", listOf("notes")),
        ExtensionTextTable(InmobiliariaPropiedadesStore.PriceChangesTable, "price_change", listOf("note")),
    )

    // El texto libre de propiedades, transacciones, partes y cambios de precio (TRADUCCION_FASES_FINALES.md F-E): lo evalua el trabajo unico `text-intake` del Core.
    override val textSpecs get() = InmobiliariaTextSpecs.all

    // Columnas sin FK que guardan un customers.id: Clientes las reapunta al fusionar y las devuelve al separar empresas.
    override val customerReferences = listOf(
        CustomerReference("ext_inmobiliaria__properties", "owner_customer_id"),
        CustomerReference("ext_inmobiliaria__deals", "buyer_customer_id"),
        CustomerReference("ext_inmobiliaria__deal_parties", "customer_id"),
    )

    override val runtimeTables = listOf(
        InmobiliariaTransaccionesStore.SettingsTable,
        InmobiliariaPropiedadesStore.PropertiesTable,
        InmobiliariaPropiedadesStore.LinksTable,
        InmobiliariaPropiedadesStore.PriceChangesTable,
        InmobiliariaTransaccionesStore.StagesTable,
        InmobiliariaTransaccionesStore.DealsTable,
        InmobiliariaTransaccionesStore.PartiesTable,
    )

    /** Sin rutas propias: solo toma el acceso a Clientes para escribir en el historial del cliente. */
    override fun routes(route: Route, access: ExtensionAccess) {
        InmobiliariaCustomerEvents.access = access.modules
        InmobiliariaTexts.records = access.modules.textTranslation.records
    }

    /** Crea las etapas de la plantilla si la empresa aun no tiene ninguna. */
    override fun onEnable(context: ExtensionContext) {
        InmobiliariaTransaccionesStore.seedTemplate(context.tenant)
    }

    // ---- CrmScreenProvider: lo que el CRM invoca sin depender del codigo de la extension ----

    override val extensionId: String get() = ExtensionId

    override val sections get() = listOf(
        CrmExtensionSection("inmobiliaria_inventory", tr("Propiedades"), CrmPermissionIds.View),
        CrmExtensionSection("inmobiliaria_property", tr("Propiedad"), CrmPermissionIds.View, inMenu = false),
        CrmExtensionSection("inmobiliaria_intake", tr("Captaciones"), CrmPermissionIds.View),
        CrmExtensionSection("inmobiliaria_deals", tr("Cierres"), CrmPermissionIds.View),
        CrmExtensionSection("inmobiliaria_deal", tr("Transaccion"), CrmPermissionIds.View, inMenu = false),
        CrmExtensionSection("inmobiliaria_stages", tr("Etapas de cierres"), CrmPermissionIds.Settings, inMenu = false),
    )

    override val mcpTools: List<McpTool> get() = InmobiliariaMcpTools.tools

    override fun screen(context: CrmScreenContext, screen: String, params: Map<String, String>, submitted: Map<String, String>?): List<UiNode> =
        InmobiliariaScreens.screen(context, screen, params, submitted)

    override fun action(
        context: CrmScreenContext,
        actor: CrmActor,
        screen: String,
        op: String,
        params: Map<String, String>,
        values: Map<String, String>,
    ): CrmExtensionActionResult = InmobiliariaScreens.action(context, actor, screen, op, params, values)

    override fun leadPanel(context: CrmScreenContext, lead: CrmLead): List<UiNode> = InmobiliariaScreens.leadPanel(context, lead)

    // ---- CrmImportTarget: importar propiedades y transacciones desde otra fuente (la llamante comprueba crm.settings) ----

    override val importKinds: List<CrmImportKind> get() = InmobiliariaImport.kinds

    override fun importRecords(tenant: Connection, actor: CrmActor, kind: String, records: List<CrmImportRecord>): CrmImportOutcome =
        InmobiliariaImport.importRecords(tenant, actor, kind, records)

    // ---- Desinstalacion ----

    override fun uninstallPreview(context: ExtensionContext): List<UninstallItem> {
        val tenant = context.tenant
        fun count(table: String) = CrmExtensions.count(tenant, "SELECT count(*) FROM $table")
        return listOf(
            CrmExtensions.item(null, tr("Ajustes de la extension (moneda y comision por defecto, se borran)"), count(InmobiliariaTransaccionesStore.SettingsTable), "delete"),
            CrmExtensions.item(null, tr("Etapas de las transacciones (se borran si no quedan transacciones)"), count(InmobiliariaTransaccionesStore.StagesTable), "delete"),
            CrmExtensions.item(PropertiesOption, tr("Inventario de propiedades, enlaces e historial de precios (si se borran, tambien las transacciones y los intereses de leads con esas propiedades)"), count(InmobiliariaPropiedadesStore.PropertiesTable), UninstallDefault.Keep),
            CrmExtensions.item(DealsOption, tr("Transacciones y sus partes"), count(InmobiliariaTransaccionesStore.DealsTable), UninstallDefault.Keep),
        )
    }

    override fun uninstall(context: ExtensionContext, choices: Map<String, String>) {
        val tenant = context.tenant
        val deleteProperties = choices[PropertiesOption] == UninstallDefault.Delete
        // Las transacciones apuntan a las propiedades (restrict): borrar las propiedades obliga a borrar tambien las transacciones.
        val deleteDeals = deleteProperties || choices[DealsOption] == UninstallDefault.Delete
        // Orden por claves foraneas: partes -> transacciones -> etapas -> (enlaces e historial caen con la propiedad) -> propiedades.
        if (deleteDeals) {
            CrmExtensions.update(tenant, "DELETE FROM ${InmobiliariaTransaccionesStore.PartiesTable}")
            CrmExtensions.update(tenant, "DELETE FROM ${InmobiliariaTransaccionesStore.DealsTable}")
        }
        // Las etapas se borran siempre; si se conservan transacciones, sus etapas tambien (las referencian).
        CrmExtensions.update(
            tenant,
            "DELETE FROM ${InmobiliariaTransaccionesStore.StagesTable} WHERE NOT EXISTS (SELECT 1 FROM ${InmobiliariaTransaccionesStore.DealsTable} d WHERE d.stage_id = ${InmobiliariaTransaccionesStore.StagesTable}.id)",
        )
        if (deleteProperties) {
            CrmExtensions.update(tenant, "DELETE FROM ${InmobiliariaPropiedadesStore.PropertiesTable}")
            // Los intereses de leads con propiedades de la extension se van con las propiedades; los leads se conservan.
            CrmExtensions.update(tenant, "DELETE FROM crm_lead_items WHERE source = ?", InmobiliariaService.Source)
        }
        CrmExtensions.update(tenant, "DELETE FROM ${InmobiliariaTransaccionesStore.SettingsTable} WHERE id = 1")
    }
}

/** Punto de entrada que el servidor instancia al cargar el paquete de la extension. */
class InmobiliariaServerExtensionProvider : ServerExtensionProvider {
    override fun create(): ServerExtension = InmobiliariaServerExtension
}
