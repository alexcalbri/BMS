// Menu lateral del Punto de venta en la app: las mismas secciones de las pantallas, filtradas con los permisos vivos de quien mira.

package com.ideasdeveloper.bms.modules.pos.screens

import com.ideasdeveloper.bms.modules.pos.PosGuards
import com.ideasdeveloper.bms.modules.pos.api.PosModule
import com.ideasdeveloper.bms.server.modules.ModuleNavigation
import com.ideasdeveloper.bms.server.modules.UserModuleAccess
import com.ideasdeveloper.bms.ui.UiNavItem
import java.sql.Connection

object PosNavigation : ModuleNavigation {
    override fun items(tenant: Connection, access: UserModuleAccess): List<UiNavItem> {
        val permissions = access.permissions(PosModule.id) ?: return emptyList()
        return PosScreens.navItems { PosGuards.allows(permissions, it) }
    }
}
