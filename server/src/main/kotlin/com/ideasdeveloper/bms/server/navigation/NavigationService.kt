package com.ideasdeveloper.bms.server.navigation

import com.ideasdeveloper.bms.server.auth.domain.SwitchTargetsResponse
import com.ideasdeveloper.bms.server.i18n.localized
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.AlwaysEnabledModules
import com.ideasdeveloper.bms.server.modules.ModuleAccessDecision
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.ModuleDefinition
import com.ideasdeveloper.bms.server.modules.ModuleRegistry
import com.ideasdeveloper.bms.server.modules.ServerMcpModuleId
import com.ideasdeveloper.bms.ui.UiAction
import com.ideasdeveloper.bms.ui.UiNavItem
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiSidebar
import com.ideasdeveloper.bms.ui.UiSidebarNode
import com.ideasdeveloper.bms.ui.UiSidebarNodeType
import com.ideasdeveloper.bms.ui.UiSidebarOption
import com.ideasdeveloper.bms.ui.UiSidebarOptionType
import com.ideasdeveloper.bms.ui.UiSidebarSelector
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.util.Optional

/**
 * Limits of one navigation request (UI_DEMO_PLAN.md T11). Reading a company opens a connection and runs what each of its
 * modules needs to know which functions the user may open, so it is bounded in companies, in parallelism and in time.
 */
data class NavigationLimits(
    // Companies whose modules come in one response (the session's own first); the others come with `loaded = false` and are asked for one by one.
    val companiesLoaded: Int = 10,
    // Companies a response lists at most; the rest is reachable one by one with `company`.
    val companiesListed: Int = 200,
    // A module that takes longer is left out (and the database cancels its statements at the same time).
    val moduleMillis: Long = 2_000,
    // Everything of one company: its access and its modules.
    val companyMillis: Long = 5_000,
    // Reading the name of the business owner of a group (server owners and administrators).
    val ownerNameMillis: Long = 1_500,
    // Groups whose owner name is read per request; the others are named after their first company.
    val ownerNames: Int = 50,
    // Companies read at the same time.
    val parallel: Int = 4,
    // Functions of a module that are kept.
    val itemsPerModule: Int = 40,
    // Nested functions kept under one function (its submenu).
    val childrenPerItem: Int = 40,
)

/** What the caller asked for: its own company (default), one company, or all it can see (`companies=all`). */
sealed interface NavigationQuery {
    data object Default : NavigationQuery
    data object All : NavigationQuery
    data class Company(val code: String) : NavigationQuery
}

sealed interface NavigationResult {
    data class Found(val sidebar: UiSidebar) : NavigationResult
    data class Denied(val decision: ModuleAccessDecision) : NavigationResult
    // The company is not one the caller may open; it does not say whether it exists.
    data object NotFound : NavigationResult
    // The company did not answer in time or failed.
    data object Unavailable : NavigationResult
    // The session already has an answer for several companies running.
    data object Busy : NavigationResult
}

/**
 * The tree of the sidebar of the app (UiSidebar) for the session of a request.
 *
 * Which companies the caller sees is decided by the company switcher (LoginDatabases.switchTargets), the same rule that lets the
 * app switch to them; the company itself is opened as the switcher would: a business owner of a group as the business owner of the
 * other company (ModuleAccessService.groupOwnerAccess), a server owner or administrator as the business owner of that company.
 * Each company is read with ITS connection and the permissions of the user THERE; a company, module or function the user could not open
 * the usual way is never returned. Switching companies (and the second factor) stays with the app: this only says to which one.
 */
class NavigationService(
    private val access: ModuleAccessService,
    private val registry: ModuleRegistry,
    private val switchTargets: (fromCode: String?, token: String) -> SwitchTargetsResponse?,
    secondFactorMissing: (fromCode: String?, token: String, toCode: String) -> Boolean,
    private val limits: NavigationLimits = NavigationLimits(),
) {
    private val log = LoggerFactory.getLogger(NavigationService::class.java)

    private sealed interface Load {
        // [settings]: the modules the app shows in its settings menu (module.json `placement`), never in [modules].
        class Ok(val modules: List<UiSidebarNode>, val settings: List<UiSidebarNode> = emptyList()) : Load
        data object Denied : Load
        data object Failed : Load
    }

    private class Item(val id: String, val label: String, val action: UiAction?, val children: List<Item> = emptyList())

    private val scope = CompanyScope(access, switchTargets, secondFactorMissing, limits.companiesListed)
    private val gate = SessionGate()

    suspend fun navigate(call: ApplicationCall, query: NavigationQuery): NavigationResult {
        val resolved = when (val result = scope.resolve(call, query)) {
            is ScopeResolution.Denied -> return NavigationResult.Denied(result.decision)
            ScopeResolution.NotFound -> return NavigationResult.NotFound
            is ScopeResolution.Found -> result
        }
        val caller = resolved.caller
        // One answer for several companies at a time per session: it takes a connection of each company.
        val gateKey = caller.token?.takeIf { resolved.single == null }
        if (gateKey != null && !gate.enter(gateKey)) return NavigationResult.Busy
        try {
            return answer(resolved)
        } finally {
            if (gateKey != null) gate.leave(gateKey)
        }
    }

    private suspend fun answer(resolved: ScopeResolution.Found): NavigationResult {
        val caller = resolved.caller
        val visible = resolved.visible
        val single = resolved.single
        val selector = if (visible.size > 1) selectorOf(visible) else null
        val selected = single?.code ?: UiSidebarOption.AllId
        val settings = mutableListOf<UiSidebarNode>()
        val nodes = when {
            single != null -> when (val load = load(caller, single)) {
                is Load.Ok -> load.modules.also { settings += load.settings }
                Load.Denied -> return NavigationResult.NotFound
                Load.Failed -> return NavigationResult.Unavailable
            }
            else -> allNodes(caller, visible, resolved.own, settings)
        }
        return NavigationResult.Found(UiSidebar(caller.companyCode, selected, selector, nodes, resolved.truncated.takeIf { it }, settings.takeIf { it.isNotEmpty() }))
    }

    private fun selectorOf(visible: List<ScopeCompany>) = UiSidebarSelector(
        listOf(UiSidebarOption(UiSidebarOption.AllId, tr("Todas"), UiSidebarOptionType.All)) +
            visible.sortedWith(compareBy({ it.name.lowercase() }, { it.code })).map { UiSidebarOption(it.code, it.name, UiSidebarOptionType.Company) },
    )

    // ---- «Todas»: companies (and, for a server owner or administrator, the groups of their business owner) ----

    private suspend fun allNodes(caller: ScopeCaller, visible: List<ScopeCompany>, own: ScopeCompany?, settings: MutableList<UiSidebarNode>): List<UiSidebarNode> {
        val groupNames = if (caller.serverPerson) ownerNames(visible) else emptyMap()
        // Display order: by group (server persons) and then by name; the modules of the first [companiesLoaded] come in the response, the session's own first.
        fun groupName(company: ScopeCompany) = company.group?.let { groupNames[it] }.orEmpty().lowercase()
        val displayed = if (caller.serverPerson) {
            visible.sortedWith(compareBy({ groupName(it) }, { it.group.orEmpty() }, { it.name.lowercase() }, { it.code }))
        } else {
            visible.sortedWith(compareBy({ it.name.lowercase() }, { it.code }))
        }
        val eager = (listOfNotNull(own) + displayed.filter { it !== own }).take(limits.companiesLoaded)
        val gate = Semaphore(limits.parallel)
        val loads = coroutineScope {
            eager.associateWith { company -> async { gate.withPermit { load(caller, company) } } }.mapValues { it.value.await() }
        }
        // A company the user could not open the usual way is left out; one that failed or was not read keeps its node, to be asked for later.
        // The settings modules of the session's own company only (the app's settings menu acts there).
        own?.let { (loads[it] as? Load.Ok)?.let { load -> settings += load.settings } }
        val nodes = displayed.mapNotNull { company ->
            when (val load = loads[company]) {
                Load.Denied -> null
                is Load.Ok -> company to companyNode(company, load.modules, loaded = true)
                else -> company to companyNode(company, emptyList(), loaded = false)
            }
        }
        if (!caller.serverPerson) return nodes.map { it.second }
        // Server owners and administrators: group by business owner; the workspace is a company of its own (no group).
        val result = nodes.filter { it.first.group == null }.mapTo(mutableListOf()) { it.second }
        nodes.filter { it.first.group != null }.groupBy { it.first.group!! }.forEach { (group, members) ->
            val label = groupNames[group] ?: tr("Grupo de {0}", members.first().first.name)
            result += UiSidebarNode("g:$group", UiSidebarNodeType.OwnerGroup, label, members.map { it.second })
        }
        return result
    }

    private fun companyNode(company: ScopeCompany, modules: List<UiSidebarNode>, loaded: Boolean) =
        UiSidebarNode("c:${company.code}", UiSidebarNodeType.Company, company.name, modules, companyCode = company.code, loaded = loaded)

    /** owner group -> name of its business owner (read in the first company of the group), for the groups of [visible]. */
    private suspend fun ownerNames(visible: List<ScopeCompany>): Map<String, String> {
        val firsts = visible.filter { it.group != null }.groupBy { it.group!! }.mapValues { it.value.first() }.entries.take(limits.ownerNames)
        val gate = Semaphore(limits.parallel)
        return coroutineScope {
            firsts.map { (group, company) ->
                async {
                    gate.withPermit {
                        val name = try {
                            withTimeoutOrNull(limits.ownerNameMillis) { runInterruptible(Dispatchers.IO) { ownerName(company.code) } }
                        } catch (failure: CancellationException) {
                            throw failure
                        } catch (failure: Exception) {
                            log.warn("Navegacion: no se pudo leer el nombre del dueno de un grupo ({}).", failure.javaClass.simpleName)
                            null
                        }
                        name?.let { group to it }
                    }
                }
            }.awaitAll().filterNotNull().toMap()
        }
    }

    private fun ownerName(companyCode: String): String? = access.tenantConnectionForCompany(companyCode)?.use { tenant ->
        tenant.prepareStatement(
            """
            SELECT COALESCE(NULLIF(trim(users.display_name), ''), users.postgres_role)
            FROM business_owner owner JOIN application_users users ON users.id = owner.user_id
            WHERE users.is_active = TRUE
            ORDER BY users.id LIMIT 1
            """.trimIndent()
        ).use { query -> query.executeQuery().use { rows -> if (rows.next()) rows.getString(1)?.takeIf { it.isNotBlank() }?.take(120) else null } }
    }

    // ---- one company ----

    private suspend fun load(caller: ScopeCaller, company: ScopeCompany): Load {
        // One connection per company for its access and all its modules, given back when this ends (or when the thread that still holds it does).
        val slot = CompanyAccessSlot()
        return try {
            val outcome = withTimeoutOrNull(limits.companyMillis) {
                val granted = runInterruptible(Dispatchers.IO) { scope.accessIn(caller, company)?.let(slot::offer) } ?: return@withTimeoutOrNull Load.Denied
                // A settings module goes there only with one function and no submenu (its home); otherwise it stays in the
                // sidebar, so no function becomes unreachable.
                val (settings, sidebar) = modules(caller, company, granted).partition { node ->
                    registry.inSettings(node.moduleId.orEmpty()) && node.children.size == 1 && node.children.single().children.isEmpty()
                }
                Load.Ok(sidebar, settings)
            }
            outcome ?: Load.Failed.also { log.warn("Navegacion: la empresa '{}' tardo mas de {} ms.", company.code, limits.companyMillis) }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            log.warn("Navegacion: no se pudo leer la empresa '{}' ({}).", company.code, failure.javaClass.simpleName)
            Load.Failed
        } finally {
            slot.close()
        }
    }

    private suspend fun modules(caller: ScopeCaller, company: ScopeCompany, granted: CompanyAccess): List<UiSidebarNode> {
        val user = granted.user
        val nodes = mutableListOf<UiSidebarNode>()
        for (moduleId in user.enabledModuleIds().sorted()) {
            if (moduleId in Hidden) continue
            val definition = registry.definition(moduleId) ?: continue
            val node = try {
                val read = withTimeoutOrNull(limits.moduleMillis) { Optional.ofNullable(runInterruptible(Dispatchers.IO) { moduleNode(caller, company, definition, granted) }) }
                if (read == null) log.warn("Navegacion: el modulo '{}' de la empresa '{}' tardo mas de {} ms y se omite.", moduleId, company.code, limits.moduleMillis)
                read?.orElse(null)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Throwable) {
                if (failure is VirtualMachineError) throw failure
                log.warn("Navegacion: el modulo '{}' de la empresa '{}' fallo y se omite ({}).", moduleId, company.code, failure.javaClass.simpleName)
                null
            }
            if (node != null) nodes += node
        }
        return nodes.sortedWith(compareBy({ it.label.lowercase() }, { it.moduleId }))
    }

    private fun itemOf(item: UiNavItem): Item = Item(item.id, item.label, item.action, item.children.orEmpty().map { Item(it.id, it.label, it.action) })

    private fun moduleNode(caller: ScopeCaller, company: ScopeCompany, definition: ModuleDefinition, granted: CompanyAccess): UiSidebarNode? {
        val user = granted.user
        val permissions = user.permissions(definition.id) ?: return null
        val navigation = registry.navigation(definition.id)
        val items = if (navigation != null) {
            granted.read(limits.moduleMillis) { connection -> navigation.items(connection, user).map(::itemOf) }
        } else if (definition.permissions.isEmpty() || definition.permissions.any { permissions.has(it.id) }) {
            listOf(Item("home", tr("Inicio"), definition.ui?.takeIf { it.type == "native" }?.let { UiNavigate(it.home) }))
        } else {
            emptyList()
        }
        fun functionNode(item: Item, children: List<UiSidebarNode>) = UiSidebarNode(
            id = "f:${company.code}:${definition.id}:${item.id}",
            type = UiSidebarNodeType.Function,
            label = item.label.trim().take(120),
            children = children,
            companyCode = company.code,
            moduleId = definition.id,
            action = item.action,
            switchToCompany = company.code.takeIf { it != caller.companyCode },
        )
        // A function may carry one level of functions of its own (CRM-like submenus); deeper ones are dropped.
        val functions = items.filter { it.id.isNotBlank() && it.label.isNotBlank() }.distinctBy { it.id }.take(limits.itemsPerModule).map { item ->
            val nested = item.children.filter { it.id.isNotBlank() && it.label.isNotBlank() && it.id != item.id }.distinctBy { it.id }
                .take(limits.childrenPerItem).map { functionNode(it, emptyList()) }
            functionNode(item, nested)
        }
        if (functions.isEmpty()) return null
        return UiSidebarNode(
            id = "m:${company.code}:${definition.id}",
            type = UiSidebarNodeType.Module,
            label = definition.localized().displayName,
            children = functions,
            companyCode = company.code,
            moduleId = definition.id,
        )
    }

    private companion object {
        // Base modules the app shows in its own screens, never as a module of the sidebar. The modules whose module.json says
        // `"placement": "settings"` (Core 0.28.3) are read the same way (same permissions) and go to UiSidebar.settings.
        val Hidden: Set<String> = AlwaysEnabledModules + ServerMcpModuleId
    }
}
