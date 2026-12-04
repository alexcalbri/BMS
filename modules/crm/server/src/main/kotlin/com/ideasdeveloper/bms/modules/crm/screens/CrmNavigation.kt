package com.ideasdeveloper.bms.modules.crm.screens

import com.ideasdeveloper.bms.modules.crm.CrmModule
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.modules.crm.CrmScreens
import com.ideasdeveloper.bms.server.modules.ModuleNavigation
import com.ideasdeveloper.bms.server.modules.UserModuleAccess
import com.ideasdeveloper.bms.ui.UiNavItem
import java.sql.Connection

/** The CRM in the app's sidebar: the sections of its own menu (and those of its active extensions) that the user may open. */
object CrmNavigation : ModuleNavigation {
    override fun items(tenant: Connection, access: UserModuleAccess): List<UiNavItem> {
        val permissions = access.permissions(CrmModule.id) ?: return emptyList()
        return CrmScreens.menuItems(tenant, permissions, CrmRepository.interestsEnabled(tenant), withSubmenus = true)
    }
}
