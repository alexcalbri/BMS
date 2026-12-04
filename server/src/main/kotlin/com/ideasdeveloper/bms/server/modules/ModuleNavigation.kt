package com.ideasdeveloper.bms.server.modules

import com.ideasdeveloper.bms.ui.UiNavItem
import java.sql.Connection

/**
 * The functions a module shows in the sidebar of the app (GET /modules/navigation) for one user: the same items it
 * puts in its [com.ideasdeveloper.bms.ui.UiNavigation], already filtered by what the user may use. A module without it
 * appears with one item, its home screen. Declare it in [ServerModule.navigation] with a getter.
 *
 * The Core calls it once per company and user, never for a module that is not installed, not enabled in the company or
 * not reachable by the user, with the connection and the permissions of THAT company. Return only names and screens:
 * no business data, and no reads that are not needed to decide what the user may open. Texts go through `tr`.
 * A module that throws or takes too long is left out of the sidebar and logged; it never breaks the others.
 */
interface ModuleNavigation {
    /**
     * The items for the user of [access] in the company behind [tenant], in the order they show; empty when the user may
     * use none of them (the module is then left out: the sidebar has no empty groups).
     */
    fun items(tenant: Connection, access: UserModuleAccess): List<UiNavItem>
}
