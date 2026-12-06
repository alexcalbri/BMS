package com.ideasdeveloper.bms.server.navigation

import com.ideasdeveloper.bms.server.auth.domain.SwitchTargetsResponse
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModuleAccessDecision
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.OwnerGroupScope
import com.ideasdeveloper.bms.server.modules.UserModuleAccess
import com.ideasdeveloper.bms.server.modules.UserSessionLookup
import com.ideasdeveloper.bms.server.platform.ServerWorkspace
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.util.UUID

/** Who asks. [companyCode]/[userId]: the company of the session and the user in it (null: a server session outside the workspace). */
class ScopeCaller(
    val companyCode: String?,
    val userId: UUID?,
    val targets: SwitchTargetsResponse?,
    // The session token and the company the switcher knows it by (null: the server); both null when the caller cannot switch.
    val token: String? = null,
    val switchFrom: String? = null,
) {
    // A server owner or administrator (their switcher answers with the server name): they enter companies as the business owner of each.
    val serverPerson: Boolean get() = targets?.serverName != null
}

class ScopeCompany(val code: String, val name: String, val group: String?)

sealed interface ScopeResolution {
    /**
     * [visible]: the companies the caller sees (the session's own first); [own]: the session's own among them; [all]: the answer is for every
     * visible company ([single] is then null); otherwise [single] is the one company asked for.
     */
    class Found(
        val caller: ScopeCaller,
        val visible: List<ScopeCompany>,
        val truncated: Boolean,
        val own: ScopeCompany?,
        val all: Boolean,
        val single: ScopeCompany?,
    ) : ScopeResolution

    class Denied(val decision: ModuleAccessDecision) : ScopeResolution

    // The company is not one the caller may open; it does not say whether it exists.
    data object NotFound : ScopeResolution
}

/**
 * Which companies a request is about and how the caller enters each: the one rule of GET /modules/navigation and GET /home/summaries.
 *
 * Which companies the caller sees is decided by the company switcher (LoginDatabases.switchTargets), the same rule that lets the
 * app switch to them; the company itself is opened as the switcher would: a business owner of a group as the business owner of the
 * other company (ModuleAccessService.groupOwnerAccess), a server owner or administrator as the business owner of that company.
 */
class CompanyScope(
    private val access: ModuleAccessService,
    private val switchTargets: (fromCode: String?, token: String) -> SwitchTargetsResponse?,
    // True when the session has not passed the second step that opening another company asks for (the rule of the switcher).
    private val secondFactorMissing: (fromCode: String?, token: String, toCode: String) -> Boolean,
    // Companies listed at most; the rest is reachable one by one with `company`.
    private val companiesListed: Int = 200,
) {
    private val log = LoggerFactory.getLogger(CompanyScope::class.java)

    suspend fun resolve(call: ApplicationCall, query: NavigationQuery): ScopeResolution {
        val caller = when (val identified = withContext(Dispatchers.IO) { identify(call) }) {
            is Identified.Denied -> return ScopeResolution.Denied(identified.decision)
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
            query is NavigationQuery.Company -> visible.firstOrNull { it.code == query.code } ?: return ScopeResolution.NotFound
            else -> own ?: visible.singleOrNull()
        }
        return ScopeResolution.Found(caller, visible, truncated, own, all, single)
    }

    private sealed interface Identified {
        class Who(val caller: ScopeCaller) : Identified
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
                return Identified.Who(ScopeCaller(granted?.companyCode, granted?.userId, server, token, null))
            }
        }
        return when (lookup) {
            is UserSessionLookup.Granted -> {
                val targets = token?.takeIf { lookup.companyCode != ServerWorkspace.Code }?.let { targetsOf(lookup.companyCode, it) }
                Identified.Who(ScopeCaller(lookup.companyCode, lookup.userId, targets, token, lookup.companyCode))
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

    /** The company of the session and the ones its switcher allows, with their names and owner groups; at most [companiesListed]. */
    private fun visibleCompanies(caller: ScopeCaller): Pair<List<ScopeCompany>, Boolean> {
        val codes = (listOfNotNull(caller.companyCode) + caller.targets?.companies.orEmpty().map { it.code }).distinct()
        if (codes.isEmpty()) return emptyList<ScopeCompany>() to false
        val known = access.centralReadConnection().use { central ->
            central.prepareStatement("SELECT code, name, owner_group::text FROM companies WHERE code = ANY(?) AND is_active").use { query ->
                query.setArray(1, central.createArrayOf("text", codes.toTypedArray()))
                query.executeQuery().use { rows -> buildMap { while (rows.next()) put(rows.getString(1), ScopeCompany(rows.getString(1), rows.getString(2), rows.getString(3))) } }
            }
        }
        val listed = codes.mapNotNull { code ->
            known[code]?.let { if (code == ServerWorkspace.Code) ScopeCompany(code, caller.targets?.serverName ?: tr("Servidor"), null) else it }
        }
        val own = listed.filter { it.code == caller.companyCode }
        val others = listed.filter { it.code != caller.companyCode }.sortedWith(compareBy({ it.name.lowercase() }, { it.code }))
        val ordered = own + others
        return ordered.take(companiesListed) to (ordered.size > companiesListed)
    }

    /**
     * The access of the caller in [company], or null when they could not open it the usual way: their own company with the user
     * of the session; another one only if the switcher offers it, as the business owner it would enter as (and, for a business
     * owner of a group, only with the same checks the group access of their agent makes) and with the second step the switcher asks
     * for there (SwitchNeedsSecondFactorException): a company that needs it is left out like one that is not offered.
     * The caller closes the result, which holds the ONE connection of the company that all its modules reuse; the connection of the
     * session's company is given back before the other one is asked for.
     */
    fun accessIn(caller: ScopeCaller, company: ScopeCompany): CompanyAccess? {
        val code = company.code
        val reopen = { access.tenantConnectionForCompany(code) }
        if (code == caller.companyCode) {
            val userId = caller.userId ?: return null
            val tenant = access.tenantConnectionForCompany(code) ?: return null
            return CompanyAccess.of(tenant, reopen) {
                (if (code == ServerWorkspace.Code) access.userAccess(tenant, code, userId, serverOwner = true) else null)
                    ?: access.userAccess(tenant, code, userId, serverOwner = false)
            }
        }
        val targets = caller.targets ?: return null
        if (targets.companies.none { it.code == code }) return null
        val token = caller.token ?: return null
        if (secondFactorMissing(caller.switchFrom, token, code)) return null
        if (caller.serverPerson) {
            val tenant = access.tenantConnectionForCompany(code) ?: return null
            return CompanyAccess.of(tenant, reopen) {
                val owner = OwnerGroupScope.activeBusinessOwner(tenant) ?: return@of null
                access.userAccess(tenant, code, owner.id, serverOwner = false)?.takeIf { it.businessOwner }
            }
        }
        val from = caller.companyCode ?: return null
        val userId = caller.userId ?: return null
        val origin = access.tenantConnectionForCompany(from) ?: return null
        // closeOrigin: the origin's connection is closed before the target's is asked for (and this closes it on every other way out).
        return origin.use { access.groupOwnerAccess(it, from, userId, code, closeOrigin = true) }?.let { (connection, granted) -> CompanyAccess(granted, connection, reopen) }
    }

    private companion object {
        // Format of a session token of the app (ModuleAccessService): 32 bytes in unpadded base64url.
        val TokenPattern = Regex("^[A-Za-z0-9_-]{43}$")
    }
}
