package com.ideasdeveloper.bms.modules.empresa

import com.ideasdeveloper.bms.ActivityPermissionIds
import com.ideasdeveloper.bms.PrintingIds
import com.ideasdeveloper.bms.ViewAsIds
import com.ideasdeveloper.bms.server.modules.ModuleDefinition
import com.ideasdeveloper.bms.server.modules.ModuleMcp
import com.ideasdeveloper.bms.server.modules.ModulePermissionDefinition
import com.ideasdeveloper.bms.server.modules.ServerModule
import com.ideasdeveloper.bms.server.modules.ServerModuleProvider

/**
 * Base module that is always installed, like Clientes. Company administration routes and screens
 * belong to Core (company api and the app's Empresa screens), so this module declares no routes;
 * it exists so the server lists Empresa as an installed base module. It declares the company-level
 * permission to read the activity log and the agent tools that read it (ACTIVITY_LOG.md §7), and the one to see the app as
 * another user (0.5.0, VER_COMO_DISENO.md), and (0.7.0) the one to configure the printers of a device (PrintingIds.ManagePrinters). The permission to use the in-app assistant (0.4.0) is gone since 0.6.0: every
 * active user uses it (Core 0.27.0, GLOBAL_AGENT.md).
 */
object EmpresaServerModule : ServerModule {
    override val definition = ModuleDefinition(
        id = EmpresaModule.id,
        displayName = EmpresaModule.displayName,
        description = "Administracion de empresas, identidad y configuracion de cada empresa.",
        version = "0.7.0",
        minCoreVersion = "0.29.0",
        locked = true,
        permissions = listOf(
            ModulePermissionDefinition(
                ActivityPermissionIds.View,
                "Ver el registro de actividad",
                "Permite ver quien hizo cada cambio en la empresa (usuario, modulo, registro y fecha) y exportarlo.",
            ),
            // "Impresoras de este equipo" (Core 0.29.0): quién cambia las impresoras que la app guarda en cada dispositivo. El Core la lee en
            // GET /modules/print-targets (canConfigure); sin ella el usuario imprime con lo ya configurado.
            ModulePermissionDefinition(
                PrintingIds.ManagePrinters,
                "Configurar las impresoras de este equipo",
                "Permite anadir, cambiar y quitar las impresoras que usa la app en este equipo y elegir a cual va cada ticket (recibos, cocina). Sin este permiso el usuario imprime con lo que ya este configurado.",
            ),
            // "Ver como otro usuario" (Core 0.21.0, VER_COMO_DISENO.md): read only, same company, only users who hold no permission the viewer lacks, never the business owner.
            ModulePermissionDefinition(
                ViewAsIds.Permission,
                "Ver la app como otro usuario",
                "Permite ver la app exactamente como la ve otro usuario de la empresa que tenga los mismos permisos que tu o menos, nunca al dueno del negocio (business owner), solo para mirar: no se puede cambiar nada, ni descargar archivos. Queda registrado en el registro de actividad. Riesgo alto: da acceso a todo lo que ese usuario ve.",
            ),
        ),
    )

    override val mcp: ModuleMcp
        get() = EmpresaActivityTools.mcp
}

class EmpresaServerModuleProvider : ServerModuleProvider {
    override fun create(): ServerModule = EmpresaServerModule
}
