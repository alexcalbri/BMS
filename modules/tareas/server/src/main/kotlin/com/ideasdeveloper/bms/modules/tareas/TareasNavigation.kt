package com.ideasdeveloper.bms.modules.tareas

import com.ideasdeveloper.bms.modules.tareas.api.TareasModule
import com.ideasdeveloper.bms.server.modules.ModuleNavigation
import com.ideasdeveloper.bms.server.modules.UserModuleAccess
import com.ideasdeveloper.bms.ui.UiNavItem
import java.sql.Connection

/**
 * Tareas in the app's sidebar: the items of its own navigation. The screens need tareas.view (Importar, tareas.import), so
 * without them the item is not offered.
 */
object TareasNavigation : ModuleNavigation {
    override fun items(tenant: Connection, access: UserModuleAccess): List<UiNavItem> {
        val permissions = access.permissions(TareasModule.id) ?: return emptyList()
        val import = permissions.has(TareasModule.Import) && TareasImportSources.enabled(tenant, permissions.companyCode).isNotEmpty()
        val canView = permissions.has(TareasModule.View)
        return TareasScreens.navigationItems(TareasService.scope(tenant, permissions), import).filter { canView || it.id == "importar" }
    }
}
