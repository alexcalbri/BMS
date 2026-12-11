// Punto de venta: definicion del modulo (permisos, migraciones, tablas de ejecucion, copia al duplicar una empresa) y su proveedor.
// Paso 1: solo las piezas comunes (catalogo, impuestos, ajustes y series). Pantallas, rutas, herramientas del asistente y tickets llegan despues.

package com.ideasdeveloper.bms.modules.pos

import com.ideasdeveloper.bms.modules.pos.api.PosModule
import com.ideasdeveloper.bms.modules.pos.mcp.PosMcpTools
import com.ideasdeveloper.bms.modules.pos.printing.PosPrintTargets
import com.ideasdeveloper.bms.modules.pos.screens.PosNavigation
import com.ideasdeveloper.bms.modules.pos.screens.PosScreens
import com.ideasdeveloper.bms.modules.pos.settings.PosSeries
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.ModuleDefinition
import com.ideasdeveloper.bms.server.modules.ModuleJob
import com.ideasdeveloper.bms.server.modules.ModuleMcp
import com.ideasdeveloper.bms.server.modules.ModuleNavigation
import com.ideasdeveloper.bms.server.modules.ModulePermissionDefinition
import com.ideasdeveloper.bms.server.modules.ServerModule
import com.ideasdeveloper.bms.server.modules.ServerModuleProvider
import com.ideasdeveloper.bms.server.modules.SettingsTable
import com.ideasdeveloper.bms.server.printing.ModulePrintTargets
import com.ideasdeveloper.bms.ui.ModuleUiEntry
import io.ktor.server.routing.Route
import org.slf4j.LoggerFactory
import java.time.Duration

object PosServerModule : ServerModule {
    private val log = LoggerFactory.getLogger(PosServerModule::class.java)

    // ── Datos ──

    override val migrationPaths = listOf(
        "modules/pos/migrations/V001__create_pos.sql",
        "modules/pos/migrations/V002__image_size_and_cleanup.sql",
    )

    override val runtimeTables = listOf(
        "pos_settings",
        "pos_tax_rates",
        "pos_tax_exemptions",
        "pos_prep_stations",
        "pos_categories",
        "pos_products",
        "pos_product_variants",
        "pos_product_taxes",
        "pos_modifier_groups",
        "pos_modifiers",
        "pos_product_modifier_groups",
    )

    /**
     * Una empresa duplicada recibe ajustes, tasas, estaciones, categorias, productos, variantes, enlaces, grupos y modificadores (padres primero).
     * Las exoneraciones no se copian (son de un momento) y las imagenes quedan sin asignar (son archivos de la empresa original).
     */
    override val duplicatedSettings = listOf(
        SettingsTable("pos_settings"),
        SettingsTable("pos_tax_rates"),
        SettingsTable("pos_prep_stations"),
        SettingsTable("pos_categories"),
        SettingsTable("pos_products", reset = mapOf("image_backend" to null, "image_ref" to null, "image_size" to null)),
        SettingsTable("pos_product_variants"),
        SettingsTable("pos_product_taxes"),
        SettingsTable("pos_modifier_groups"),
        SettingsTable("pos_modifiers"),
        SettingsTable("pos_product_modifier_groups"),
    )

    // ── Definicion ──

    override val definition = ModuleDefinition(
        id = PosModule.id,
        displayName = PosModule.displayName,
        description = "Catalogo de productos con modificadores y variantes, precios sin impuesto con tasas que se activan o se exoneran por fechas, estaciones de preparacion y series de numeracion para recibos y comandas.",
        version = "0.2.1",
        minCoreVersion = "0.29.0",
        ui = ModuleUiEntry(type = "native", entry = PosScreens.UiRoute, home = "home"),
        permissions = listOf(
            ModulePermissionDefinition(PosModule.View, "Ver el punto de venta", "Permite entrar al punto de venta y ver el catalogo."),
            ModulePermissionDefinition(PosModule.CatalogManage, "Administrar el catalogo", "Permite crear y editar productos, categorias, variantes, modificadores, precios e impuestos de cada producto."),
            ModulePermissionDefinition(PosModule.CatalogAvailability, "Marcar agotados", "Permite marcar un producto o un modificador como agotado o disponible."),
            ModulePermissionDefinition(PosModule.SettingsManage, "Configurar el punto de venta", "Permite cambiar la moneda, las tasas de impuesto y sus exoneraciones, el cargo por servicio, las propinas sugeridas, las estaciones y la numeracion."),
        ),
    )

    // ── Impresion ──

    // Los destinos que la app ofrece para asignar impresoras del equipo: Recibos y una comanda por estacion activa.
    override val printTargets: ModulePrintTargets
        get() = PosPrintTargets

    // ── Herramientas del asistente ──

    override val mcp: ModuleMcp
        get() = PosMcpTools.mcp

    // ── Menu ──

    override val navigation: ModuleNavigation
        get() = PosNavigation

    // ── Rutas ──

    override fun routes(route: Route, access: ModuleAccessService) = PosRoutes.install(route, access)

    // ── Tareas ──

    override val jobs = listOf(
        // Las series de numeracion existen desde el arranque y en cada empresa que usa el modulo; no pisa las ya configuradas.
        ModuleJob("document-series", Duration.ofHours(24)) { context ->
            try {
                PosSeries.ensure(context.tenant, context.access.documentNumbersFor(PosModule.id))
            } catch (failure: Exception) {
                log.warn("No se pudieron definir las series de numeracion del punto de venta en {}.", context.companyCode, failure)
            }
        },
    )
}

class PosServerModuleProvider : ServerModuleProvider {
    override fun create(): ServerModule = PosServerModule
}
