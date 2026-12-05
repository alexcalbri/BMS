package com.ideasdeveloper.bms.server.modules

import com.ideasdeveloper.bms.ui.UiNavigate
import java.sql.Connection

/**
 * What a module offers for the summaries of the main view of the app (GET /home/summaries): numbers the user may want to see at a glance
 * ("Leads nuevos", "Tareas vencidas"). Each user chooses which ones to see and in which order; the Core never names a module. Declare it in
 * [ServerModule.summaries] with a getter.
 *
 * The Core calls it once per company and user, never for a module that is not installed, not enabled in the company or not reachable by the
 * user, with the connection and the permissions of THAT company; with «Todas» it adds the values of the companies the user can see. A summary
 * the user may not see because of their permissions or data scope must not be declared in [definitions] nor valued in [values]: reuse the checks
 * of the screens it leads to. A module that throws or takes too long is left out of the answer and logged; it never breaks the others.
 */
interface ModuleSummaries {
    /**
     * The summaries the user of [access] may see in this company, in the order they are offered. Called on every request, so texts go through
     * `tr` and follow the language of the user. No database: only what the permissions decide.
     */
    fun definitions(access: UserModuleAccess): List<ModuleSummaryDefinition>

    /**
     * The value of each of [ids] (local ids of [definitions]) for this company, with the connection of the company and what the user of
     * [access] may see there (the same scope as the lists the click opens). An id the user may not see, or that is unknown, is simply not returned.
     * Counting only: no business data.
     */
    fun values(tenant: Connection, access: UserModuleAccess, ids: Set<String>): List<ModuleSummaryValue>
}

/**
 * One summary a module offers. [id] is local to the module (lowercase letters, digits and `_`, at most 40); the app sees `<moduleId>.<id>`.
 * [color] is a `UiLabelColor` and [icon] a generic icon name; both optional.
 */
data class ModuleSummaryDefinition(
    val id: String,
    val label: String,
    // Shown while the user has not chosen their own.
    val default: Boolean = false,
    val color: String? = null,
    val icon: String? = null,
)

/** The value of a summary in one company and where its click leads: a screen of the module with its filter (like a function of the navigation). */
data class ModuleSummaryValue(val id: String, val value: Long, val action: UiNavigate)
