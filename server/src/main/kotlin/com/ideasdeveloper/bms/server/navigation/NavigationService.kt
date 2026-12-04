package com.ideasdeveloper.bms.server.navigation

import com.ideasdeveloper.bms.server.auth.domain.SwitchTargetsResponse
import com.ideasdeveloper.bms.server.i18n.localized
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.AlwaysEnabledModules
import com.ideasdeveloper.bms.server.modules.ModuleAccessDecision
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.ModuleDefinition
import com.ideasdeveloper.bms.server.modules.ModuleRegistry
import com.ideasdeveloper.bms.server.modules.OwnerGroupScope
import com.ideasdeveloper.bms.server.modules.ServerMcpModuleId
import com.ideasdeveloper.bms.server.modules.UserModuleAccess
import com.ideasdeveloper.bms.server.modules.UserSessionLookup
import com.ideasdeveloper.bms.server.platform.ServerWorkspace
import com.ideasdeveloper.bms.ui.UiAction
import com.ideasdeveloper.bms.ui.UiNavItem
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiSidebar
import com.ideasdeveloper.bms.ui.UiSidebarNode
import com.ideasdeveloper.bms.ui.UiSidebarNodeType
import com.ideasdeveloper.bms.ui.UiSidebarOption
import com.ideasdeveloper.bms.ui.UiSidebarOptionType
import com.ideasdeveloper.bms.ui.UiSidebarSelector
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.util.Optional
import java.util.UUID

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
    private val limits: NavigationLimits = NavigationLimits(),
) {
    private val log = LoggerFactory.getLogger(NavigationService::class.java)

    // Who asks. [companyCode]/[userId]: the company of the session and the user in it (null: a server session outside the workspace).
    private class Caller(val companyCode: String?, val userId: UUID?, val targets: SwitchTargetsResponse?) {
        // A server owner or administrator (their switcher answers with the server name): they enter companies as the business owner of each.
        val serverPerson: Boolean get() = targets?.serverName != null
    }

    private class Company(val code: String, val name: String, val group: String?)

    private sealed interface Load {
        class Ok(val modules: List<UiSidebarNode>) : Load
        data object Denied : Load
        data object Failed : Load
    }

    private class Item(val id: String, val label: String, val action: UiAction?, val children: List<Item> = emptyList())

    suspend fun navigate(call: ApplicationCall, query: NavigationQuery): NavigationResult {
        val caller = when (val identified = withContext(Dispatchers.IO) { identify(call) }) {
            is Identified.Denied -> return NavigationResult.Denied(identified.decision)
            is Identified.Who -> identified.caller
        }
        val (visible, truncated) = withContext(Dispatchers.IO) { visibleCompanies(caller) }
        val own = visible.firstOrNull { it.code == caller.companyCode }
        val all = when (query) {
            NavigationQuery.All -> visible.size > 1
            is NavigationQuery.Company -> false
            NavigationQuery.Default -> own == null && visible.size != 1
        }
        val single = when {
            all -> null
            query is NavigationQuery.Company -> visible.firstOrNull { it.code == query.code } ?: return NavigationResult.NotFound
            else -> own ?: visible.singleOrNull()
        }
        val selector = if (visible.size > 1) selectorOf(visible) else null
        val selected = single?.code ?: UiSidebarOption.AllId
        val nodes = when {
            single != null -> when (val load = load(caller, single)) {
                is Load.Ok -> load.modules
                Load.Denied -> return NavigationResult.NotFound
                Load.Failed -> return NavigationResult.Unavailable
            }
            else -> allNodes(caller, visible, own)
        }
        return NavigationResult.Found(UiSidebar(caller.companyCode, selected, selector, nodes, truncated.takeIf { it }))
    }

    // ---- who asks and which companies they see ----

    private sealed interface Identified {
        class Who(val caller: Caller) : Identified
        class Denied(val decision: ModuleAccessDecision) : Identified
    }

    private fun identify(call: ApplicationCall): Identified {
        val header = access.companyCode(call)
        val token = call.request.header(HttpHeaders.Authorization)?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
            ?.substringAfter(' ')?.trim()?.takeIf { TokenPattern.matches(it) }
        val lookup = if (header != null) access.userSession(call) else null
        // A server person signed in on the server uses no company (or the workspace code, for the owner): the switcher validates the token.
        if (token != null && (header == null || header == ServerWorkspace.Code)) {
            targetsOf(null, token)?.let { server ->
                val granted = lookup as? UserSessionLookup.Granted
                return Identified.Who(Caller(granted?.companyCode, granted?.userId, server))
            }
        }
        return when (lookup) {
            is UserSessionLookup.Granted -> {
                val targets = token?.takeIf { lookup.companyCode != ServerWorkspace.Code }?.let { targetsOf(lookup.companyCode, it) }
                Identified.Who(Caller(lookup.companyCode, lookup.userId, targets))
            }
            is UserSessionLookup.Denied -> Identified.Denied(lookup.decision)
            null -> Identified.Denied(ModuleAccessDecision.Unauthorized("missing_company", tr("La empresa es requerida.")))
        }
    }

    private fun targetsOf(fromCode: String?, token: String): SwitchTargetsResponse? = try {
        switchTargets(fromCode, token)
    } catch (failure: java.sql.SQLException) {
        log.warn("Navegacion: no se pudieron leer las empresas del selector ({}).", failure.javaClass.simpleName)
        null
    }

    /** The company of the session and the ones its switcher allows, with their names and owner groups; at most [NavigationLimits.companiesListed]. */
    private fun visibleCompanies(caller: Caller): Pair<List<Company>, Boolean> {
        val codes = (listOfNotNull(caller.companyCode) + caller.targets?.companies.orEmpty().map { it.code }).distinct()
        if (codes.isEmpty()) return emptyList<Company>() to false
        val known = access.centralConnection().use { central ->
            central.prepareStatement("SELECT code, name, owner_group::text FROM companies WHERE code = ANY(?) AND is_active").use { query ->
                query.setArray(1, central.createArrayOf("text", codes.toTypedArray()))
                query.executeQuery().use { rows -> buildMap { while (rows.next()) put(rows.getString(1), Company(rows.getString(1), rows.getString(2), rows.getString(3))) } }
            }
        }
        val listed = codes.mapNotNull { code ->
            known[code]?.let { if (code == ServerWorkspace.Code) Company(code, caller.targets?.serverName ?: tr("Servidor"), null) else it }
        }
        val own = listed.filter { it.code == caller.companyCode }
        val others = listed.filter { it.code != caller.companyCode }.sortedWith(compareBy({ it.name.lowercase() }, { it.code }))
        val ordered = own + others
        return ordered.take(limits.companiesListed) to (ordered.size > limits.companiesListed)
    }

    private fun selectorOf(visible: List<Company>) = UiSidebarSelector(
        listOf(UiSidebarOption(UiSidebarOption.AllId, tr("Todas"), UiSidebarOptionType.All)) +
            visible.sortedWith(compareBy({ it.name.lowercase() }, { it.code })).map { UiSidebarOption(it.code, it.name, UiSidebarOptionType.Company) },
    )

    // ---- «Todas»: companies (and, for a server owner or administrator, the groups of their business owner) ----

    private suspend fun allNodes(caller: Caller, visible: List<Company>, own: Company?): List<UiSidebarNode> {
        val groupNames = if (caller.serverPerson) ownerNames(visible) else emptyMap()
        // Display order: by group (server persons) and then by name; the modules of the first [companiesLoaded] come in the response, the session's own first.
        fun groupName(company: Company) = company.group?.let { groupNames[it] }.orEmpty().lowercase()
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

    private fun companyNode(company: Company, modules: List<UiSidebarNode>, loaded: Boolean) =
        UiSidebarNode("c:${company.code}", UiSidebarNodeType.Company, company.name, modules, companyCode = company.code, loaded = loaded)

    /** owner group -> name of its business owner (read in the first company of the group), for the groups of [visible]. */
    private suspend fun ownerNames(visible: List<Company>): Map<String, String> {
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

    private suspend fun load(caller: Caller, company: Company): Load {
        return try {
            val outcome = withTimeoutOrNull(limits.companyMillis) {
                val user = runInterruptible(Dispatchers.IO) { accessIn(caller, company) } ?: return@withTimeoutOrNull Load.Denied
                Load.Ok(modules(caller, company, user))
            }
            outcome ?: Load.Failed.also { log.warn("Navegacion: la empresa '{}' tardo mas de {} ms.", company.code, limits.companyMillis) }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            log.warn("Navegacion: no se pudo leer la empresa '{}' ({}).", company.code, failure.javaClass.simpleName)
            Load.Failed
        }
    }

    /**
     * The access of the caller in [company], or null when they could not open it the usual way: their own company with the user
     * of the session; another one only if the switcher offers it, as the business owner it would enter as (and, for a business
     * owner of a group, only with the same checks the group access of their agent makes).
     */
    private fun accessIn(caller: Caller, company: Company): UserModuleAccess? {
        val code = company.code
        if (code == caller.companyCode) {
            val userId = caller.userId ?: return null
            return access.tenantConnectionForCompany(code)?.use { tenant ->
                (if (code == ServerWorkspace.Code) access.userAccess(tenant, code, userId, serverOwner = true) else null)
                    ?: access.userAccess(tenant, code, userId, serverOwner = false)
            }
        }
        val targets = caller.targets ?: return null
        if (targets.companies.none { it.code == code }) return null
        if (caller.serverPerson) {
            return access.tenantConnectionForCompany(code)?.use { tenant ->
                val owner = OwnerGroupScope.activeBusinessOwner(tenant) ?: return@use null
                access.userAccess(tenant, code, owner.id, serverOwner = false)?.takeIf { it.businessOwner }
            }
        }
        val from = caller.companyCode ?: return null
        val userId = caller.userId ?: return null
        return access.tenantConnectionForCompany(from)?.use { origin ->
            access.groupOwnerAccess(origin, from, userId, code)?.let { (connection, granted) ->
                connection.close()
                granted
            }
        }
    }

    private suspend fun modules(caller: Caller, company: Company, user: UserModuleAccess): List<UiSidebarNode> {
        val nodes = mutableListOf<UiSidebarNode>()
        for (moduleId in user.enabledModuleIds().sorted()) {
            if (moduleId in Hidden) continue
            val definition = registry.definition(moduleId) ?: continue
            val node = try {
                val read = withTimeoutOrNull(limits.moduleMillis) { Optional.ofNullable(runInterruptible(Dispatchers.IO) { moduleNode(caller, company, definition, user) }) }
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

    private fun moduleNode(caller: Caller, company: Company, definition: ModuleDefinition, user: UserModuleAccess): UiSidebarNode? {
        val permissions = user.permissions(definition.id) ?: return null
        val navigation = registry.navigation(definition.id)
        val items = if (navigation != null) {
            val tenant = access.tenantConnectionForCompany(company.code) ?: error("Sin conexion a la empresa.")
            tenant.use { connection ->
                withStatementTimeout(connection) { navigation.items(connection, user).map(::itemOf) }
            }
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

    /** Runs [block] with the database cancelling any statement of [connection] that exceeds the module's time, and gives the connection back as it was. */
    private fun <T> withStatementTimeout(connection: Connection, block: () -> T): T {
        connection.createStatement().use { it.execute("SET statement_timeout = ${limits.moduleMillis}") }
        try {
            return block()
        } finally {
            runCatching { connection.createStatement().use { it.execute("RESET statement_timeout") } }
        }
    }

    private companion object {
        // Format of a session token of the app (ModuleAccessService): 32 bytes in unpadded base64url.
        val TokenPattern = Regex("^[A-Za-z0-9_-]{43}$")

        // Base modules the app shows in its own screens, never as a module of the sidebar.
        val Hidden: Set<String> = AlwaysEnabledModules + ServerMcpModuleId
    }
}
