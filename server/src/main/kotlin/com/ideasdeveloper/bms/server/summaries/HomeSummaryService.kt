package com.ideasdeveloper.bms.server.summaries

import com.ideasdeveloper.bms.server.i18n.localized
import com.ideasdeveloper.bms.server.modules.AlwaysEnabledModules
import com.ideasdeveloper.bms.server.modules.ModuleAccessDecision
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.ModuleRegistry
import com.ideasdeveloper.bms.server.modules.ModuleSummaryDefinition
import com.ideasdeveloper.bms.server.modules.ModuleSummaryValue
import com.ideasdeveloper.bms.server.modules.ServerMcpModuleId
import com.ideasdeveloper.bms.server.modules.UserSessionLookup
import com.ideasdeveloper.bms.server.navigation.CompanyAccess
import com.ideasdeveloper.bms.server.navigation.CompanyAccessSlot
import com.ideasdeveloper.bms.server.navigation.CompanyScope
import com.ideasdeveloper.bms.server.navigation.NavigationQuery
import com.ideasdeveloper.bms.server.navigation.ScopeCaller
import com.ideasdeveloper.bms.server.navigation.ScopeCompany
import com.ideasdeveloper.bms.server.navigation.ScopeResolution
import com.ideasdeveloper.bms.server.navigation.SessionGate
import com.ideasdeveloper.bms.server.preferences.ModulePreferences
import com.ideasdeveloper.bms.server.preferences.PrefsPersons
import com.ideasdeveloper.bms.ui.UiHomeSummaries
import com.ideasdeveloper.bms.ui.UiSidebarOption
import com.ideasdeveloper.bms.ui.UiSummaryCompany
import com.ideasdeveloper.bms.ui.UiSummaryDefinition
import com.ideasdeveloper.bms.ui.UiSummaryItem
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.sql.SQLException

/** Limits of one request of GET /home/summaries: one company reads one connection per module, so it is bounded in time, in companies and in parallelism. */
data class SummaryLimits(
    // A module that takes longer is left out (and the database cancels its statements at the same time).
    val moduleMillis: Long = 2_000,
    // Everything of one company: its access and its modules. A company that takes longer is left out and the answer is `partial`.
    val companyMillis: Long = 2_000,
    // Companies summed with «Todas»; more are left out and the answer is `partial`.
    val companiesSummed: Int = 50,
    // Companies read at the same time.
    val parallel: Int = 4,
)

sealed interface SummaryResult {
    data class Found(val summaries: UiHomeSummaries) : SummaryResult
    data class Denied(val decision: ModuleAccessDecision) : SummaryResult
    // The company is not one the caller may open; it does not say whether it exists.
    data object NotFound : SummaryResult
    data object Unavailable : SummaryResult
    // The session already has an answer for several companies running.
    data object Busy : SummaryResult
}

sealed interface SelectionResult {
    data object Saved : SelectionResult
    data class Denied(val decision: ModuleAccessDecision) : SelectionResult
    // Not well-formed, repeated or too many ids.
    data object Invalid : SelectionResult
    // The ids do not fit the 200 characters of a preference, or the person keeps too many preferences already.
    data object TooLong : SelectionResult
    data object Unavailable : SelectionResult
}

/**
 * GET /home/summaries and PUT /home/summaries/selection: the resumenes of the main view (ModuleSummaries).
 *
 * Which companies are read, and how the caller enters each, is [CompanyScope] (the rule of the sidebar). Each company is read with ITS
 * connection and the permissions of the user THERE, one connection per module, never one query over several companies; with «Todas» the value
 * is the sum of the companies read and the answer carries each company's own value and destination. The choice of the person is read in the
 * company of the session. Texts, values and destinations come from the modules; this class only filters by what the modules declared.
 */
class HomeSummaryService(
    private val access: ModuleAccessService,
    private val registry: ModuleRegistry,
    private val scope: CompanyScope,
    private val limits: SummaryLimits = SummaryLimits(),
) {
    private val gate = SessionGate()

    private val log = LoggerFactory.getLogger(HomeSummaryService::class.java)

    // What one company answered: the summaries available there and the values of the chosen ones.
    private class Entry(val definition: ModuleSummaryDefinition, val moduleId: String, val moduleName: String) {
        val id: String get() = "$moduleId.${definition.id}"
    }

    private sealed interface Load {
        class Ok(val entries: List<Entry>, val values: Map<String, ModuleSummaryValue>, val complete: Boolean) : Load
        data object Denied : Load
        data object Failed : Load
    }

    suspend fun summaries(call: ApplicationCall, query: NavigationQuery): SummaryResult {
        val resolved = when (val result = scope.resolve(call, query)) {
            is ScopeResolution.Denied -> return SummaryResult.Denied(result.decision)
            ScopeResolution.NotFound -> return SummaryResult.NotFound
            is ScopeResolution.Found -> result
        }
        // One answer for several companies at a time per session: it takes a connection of each company.
        val gateKey = resolved.caller.token?.takeIf { resolved.single == null }
        if (gateKey != null && !gate.enter(gateKey)) return SummaryResult.Busy
        try {
            return answer(resolved)
        } finally {
            if (gateKey != null) gate.leave(gateKey)
        }
    }

    private suspend fun answer(resolved: ScopeResolution.Found): SummaryResult {
        val caller = resolved.caller
        val selection = withContext(Dispatchers.IO) { savedSelection(caller) }
        val companies = resolved.single?.let { listOf(it) } ?: resolved.visible.take(limits.companiesSummed)
        var partial = resolved.all && (resolved.truncated || resolved.visible.size > companies.size)
        val gate = Semaphore(limits.parallel)
        val loads = coroutineScope {
            companies.map { company -> company to async { gate.withPermit { load(caller, company, selection) } } }.map { (company, load) -> company to load.await() }
        }
        val answered = mutableListOf<Pair<ScopeCompany, Load.Ok>>()
        for ((company, load) in loads) {
            when (load) {
                is Load.Ok -> { answered += company to load; if (!load.complete) partial = true }
                Load.Denied -> if (resolved.single != null) return SummaryResult.NotFound
                Load.Failed -> if (resolved.single != null) return SummaryResult.Unavailable else partial = true
            }
        }
        val catalog = linkedMapOf<String, Entry>()
        answered.forEach { (_, load) -> load.entries.forEach { catalog.putIfAbsent(it.id, it) } }
        val ordered = catalog.values.sortedWith(compareBy { it.moduleName.lowercase() })
        val chosen = if (selection != null) selection.filter { it in catalog } else ordered.filter { it.definition.default }.map { it.id }
        val items = chosen.mapNotNull { id -> itemOf(caller, resolved.all, catalog.getValue(id), answered) }
        return SummaryResult.Found(
            UiHomeSummaries(
                sessionCompany = caller.companyCode,
                selected = resolved.single?.code ?: UiSidebarOption.AllId,
                catalog = ordered.map { UiSummaryDefinition(it.id, it.moduleId, it.moduleName, it.definition.label, it.definition.default, it.definition.color, it.definition.icon) },
                chosen = chosen,
                customized = selection != null,
                items = items,
                partial = partial.takeIf { it },
            ),
        )
    }

    private fun itemOf(caller: ScopeCaller, all: Boolean, entry: Entry, answered: List<Pair<ScopeCompany, Load.Ok>>): UiSummaryItem? {
        val values = answered.mapNotNull { (company, load) -> load.values[entry.id]?.let { company to it } }
        if (values.isEmpty()) return null
        fun switchTo(company: ScopeCompany) = company.code.takeIf { it != caller.companyCode }
        val definition = entry.definition
        if (!all) {
            val (company, value) = values.first()
            return UiSummaryItem(entry.id, entry.moduleId, definition.label, definition.color, definition.icon, value.value, value.action, switchTo(company))
        }
        return UiSummaryItem(
            entry.id, entry.moduleId, definition.label, definition.color, definition.icon, values.sumOf { it.second.value },
            companies = values.map { (company, value) -> UiSummaryCompany(company.code, company.name, value.value, value.action, switchTo(company)) },
        )
    }

    // ---- one company ----

    private suspend fun load(caller: ScopeCaller, company: ScopeCompany, selection: List<String>?): Load {
        // One connection per company for its access and all its modules, given back when this ends (or when the thread that still holds it does).
        val slot = CompanyAccessSlot()
        return try {
            val outcome = withTimeoutOrNull(limits.companyMillis) {
                val granted = runInterruptible(Dispatchers.IO) { scope.accessIn(caller, company)?.let(slot::offer) } ?: return@withTimeoutOrNull Load.Denied
                read(company, granted, selection)
            }
            outcome ?: Load.Failed.also { log.warn("Resumenes: la empresa '{}' tardo mas de {} ms y se omite.", company.code, limits.companyMillis) }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            log.warn("Resumenes: no se pudo leer la empresa '{}' ({}).", company.code, failure.javaClass.simpleName)
            Load.Failed
        } finally {
            slot.close()
        }
    }

    private suspend fun read(company: ScopeCompany, granted: CompanyAccess, selection: List<String>?): Load.Ok {
        val user = granted.user
        val entries = mutableListOf<Entry>()
        val values = linkedMapOf<String, ModuleSummaryValue>()
        var complete = true
        for (moduleId in user.enabledModuleIds().sorted()) {
            if (moduleId in Hidden) continue
            val definition = registry.definition(moduleId) ?: continue
            val summaries = registry.summaries(moduleId) ?: continue
            val moduleName = definition.localized().displayName
            val declared = try {
                withTimeoutOrNull(limits.moduleMillis) { runInterruptible(Dispatchers.IO) { summaries.definitions(user) } }
                    ?.filter { LocalId.matches(it.id) && it.label.isNotBlank() }?.distinctBy { it.id }
                    ?: run {
                        log.warn("Resumenes: el modulo '{}' de la empresa '{}' tardo mas de {} ms al declarar sus resumenes y se omite.", moduleId, company.code, limits.moduleMillis)
                        complete = false
                        continue
                    }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Throwable) {
                if (failure is VirtualMachineError) throw failure
                log.warn("Resumenes: el modulo '{}' de la empresa '{}' fallo al declarar sus resumenes y se omite ({}).", moduleId, company.code, failure.javaClass.simpleName)
                complete = false
                continue
            }
            if (declared.isEmpty()) continue
            val module = declared.map { Entry(it.copy(label = it.label.trim().take(120)), moduleId, moduleName) }
            entries += module
            val wanted = module.filter { if (selection == null) it.definition.default else it.id in selection }.map { it.definition.id }.toSet()
            if (wanted.isEmpty()) continue
            try {
                val read = withTimeoutOrNull(limits.moduleMillis) { runInterruptible(Dispatchers.IO) { moduleValues(granted, summaries, wanted) } }
                if (read == null) {
                    log.warn("Resumenes: el modulo '{}' de la empresa '{}' tardo mas de {} ms y se omite.", moduleId, company.code, limits.moduleMillis)
                    complete = false
                } else {
                    // Only what was asked for and the module declared for this user; one value per summary.
                    read.filter { it.id in wanted }.distinctBy { it.id }.forEach { values["$moduleId.${it.id}"] = it.copy(value = it.value.coerceAtLeast(0)) }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Throwable) {
                if (failure is VirtualMachineError) throw failure
                log.warn("Resumenes: el modulo '{}' de la empresa '{}' fallo y se omite ({}).", moduleId, company.code, failure.javaClass.simpleName)
                complete = false
            }
        }
        return Load.Ok(entries, values, complete)
    }

    private fun moduleValues(granted: CompanyAccess, summaries: com.ideasdeveloper.bms.server.modules.ModuleSummaries, ids: Set<String>): List<ModuleSummaryValue> =
        granted.read(limits.moduleMillis) { connection -> summaries.values(connection, granted.user, ids) }

    // ---- the choice of the person ----

    /** What the person of the session saved, in the company of the session; null when they saved nothing (or the session has no company). */
    private fun savedSelection(caller: ScopeCaller): List<String>? {
        val code = caller.companyCode ?: return null
        val userId = caller.userId ?: return null
        return try {
            access.tenantConnectionForCompany(code)?.use { tenant ->
                PrefsPersons.principalOf(access, tenant, code, userId)?.let { SummarySelection.parse(ModulePreferences.get(tenant, it, SummarySelection.Key)) }
            }
        } catch (failure: SQLException) {
            log.warn("Resumenes: no se pudo leer la eleccion de la persona ({}).", failure.javaClass.simpleName)
            null
        }
    }

    /** Saves the choice of the person of the session (the ids in order; empty = none) in the company of the session. */
    suspend fun saveSelection(call: ApplicationCall, ids: List<String>): SelectionResult = withContext(Dispatchers.IO) {
        val granted = when (val lookup = access.userSession(call)) {
            is UserSessionLookup.Granted -> lookup
            is UserSessionLookup.Denied -> return@withContext SelectionResult.Denied(lookup.decision)
        }
        if (ids.size > SummarySelection.MaxIds || ids.distinct().size != ids.size || ids.any { !SummarySelection.GlobalId.matches(it) }) return@withContext SelectionResult.Invalid
        val value = SummarySelection.format(ids)
        if (value.length > ModulePreferences.MaxValue) return@withContext SelectionResult.TooLong
        try {
            val tenant = access.tenantConnectionForCompany(granted.companyCode) ?: return@withContext SelectionResult.Unavailable
            tenant.use { connection ->
                // Somebody the session does not identify as a person of this company has nothing to save: accepted silently, as the table prefs do.
                val person = PrefsPersons.principalOf(access, connection, granted.companyCode, granted.userId) ?: return@use SelectionResult.Saved
                if (ModulePreferences.set(connection, person, SummarySelection.Key, value)) SelectionResult.Saved else SelectionResult.TooLong
            }
        } catch (failure: SQLException) {
            log.warn("Resumenes: no se pudo guardar la eleccion ({}).", failure.javaClass.simpleName)
            SelectionResult.Unavailable
        }
    }

    private companion object {
        val LocalId = Regex("^[a-z][a-z0-9_]{0,39}$")

        // Base modules the app shows in its own screens, never as a module of the main view.
        val Hidden: Set<String> = AlwaysEnabledModules + ServerMcpModuleId
    }
}
