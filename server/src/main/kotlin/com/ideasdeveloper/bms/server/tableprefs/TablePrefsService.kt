package com.ideasdeveloper.bms.server.tableprefs

import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.UserSessionLookup
import com.ideasdeveloper.bms.server.platform.ServerWorkspace
import com.ideasdeveloper.bms.server.preferences.PrefsPrincipal
import com.ideasdeveloper.bms.ui.UiJson
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory
import java.sql.SQLException

sealed interface TablePrefsResult<out T> {
    data class Ok<T>(val value: T) : TablePrefsResult<T>
    data class Denied(val lookup: UserSessionLookup.Denied) : TablePrefsResult<Nothing>
    data object NotFound : TablePrefsResult<Nothing>
    data object Unavailable : TablePrefsResult<Nothing>
    data object TooMany : TablePrefsResult<Nothing>
}

/**
 * Order of the columns and groups of the grouped tables, per person (UiGroupedTable.prefsId). It reads and writes only the row of the person of
 * the session, in the database of the company of the session: the company's user, or the server owner working in the server workspace (no row
 * among its users: their own table, by their id in the control database); nothing else decides whose preference it is.
 * [isModule]: whether an id is an installed module (a table id is "<module>.<table>").
 */
class TablePrefsService(private val access: ModuleAccessService, private val isModule: (String) -> Boolean) {
    private val log = LoggerFactory.getLogger(TablePrefsService::class.java)

    suspend fun get(call: ApplicationCall, tableId: String): TablePrefsResult<TablePrefs> = withContext(Dispatchers.IO) {
        run(call, tableId) { tenant, person -> TablePrefsStore.get(tenant, person, tableId) }
    }

    suspend fun put(call: ApplicationCall, tableId: String, prefs: TablePrefs): TablePrefsResult<Unit> = withContext(Dispatchers.IO) {
        when (val result = run(call, tableId) { tenant, person -> TablePrefsStore.put(tenant, person, tableId, prefs) }) {
            is TablePrefsResult.Ok -> if (result.value) TablePrefsResult.Ok(Unit) else TablePrefsResult.TooMany
            is TablePrefsResult.Denied -> result
            TablePrefsResult.NotFound -> TablePrefsResult.NotFound
            TablePrefsResult.Unavailable -> TablePrefsResult.Unavailable
            TablePrefsResult.TooMany -> TablePrefsResult.TooMany
        }
    }

    private fun <T> run(call: ApplicationCall, tableId: String, block: (java.sql.Connection, PrefsPrincipal) -> T): TablePrefsResult<T> {
        if (!TablePrefsRules.PrefsId.matches(tableId) || !isModule(tableId.substringBefore('.'))) return TablePrefsResult.NotFound
        val granted = when (val lookup = access.userSession(call)) {
            is UserSessionLookup.Granted -> lookup
            is UserSessionLookup.Denied -> return TablePrefsResult.Denied(lookup)
        }
        return try {
            val tenant = access.tenantConnectionForCompany(granted.companyCode) ?: return TablePrefsResult.Unavailable
            tenant.use { connection ->
                // Somebody the session does not identify as a person of this company has nothing saved and saves nothing (accepted silently).
                val person = principalOf(connection, granted) ?: return@use TablePrefsResult.Ok(block(connection, NoOne))
                TablePrefsResult.Ok(block(connection, person))
            }
        } catch (failure: SQLException) {
            log.warn("Preferencias de tabla: fallo la base de la empresa ({}).", failure.javaClass.simpleName)
            TablePrefsResult.Unavailable
        }
    }

    /**
     * The screen [text] (JSON of a module response, /modules/<module>/...) with its grouped tables ordered for the user of the session.
     * Any problem leaves the screen as the module built it: the order is a convenience, never a reason to fail a screen.
     */
    suspend fun apply(call: ApplicationCall, text: String): String = withContext(Dispatchers.IO) {
        try {
            val moduleId = call.request.path().split('/').getOrNull(2).orEmpty()
            if (!isModule(moduleId)) return@withContext text
            val element = UiJson.parseToJsonElement(text)
            val keys = TablePrefsApply.localKeys(element)
            val saved = if (keys.isEmpty()) emptyMap() else savedFor(call, keys.map { "$moduleId.$it" }.filter { TablePrefsRules.PrefsId.matches(it) }.toSet())
            UiJson.encodeToString(JsonElement.serializer(), TablePrefsApply.rewrite(element, moduleId) { saved[it] })
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            log.warn("Preferencias de tabla: no se aplicaron ({}).", failure.javaClass.simpleName)
            text
        }
    }

    private fun savedFor(call: ApplicationCall, ids: Set<String>): Map<String, TablePrefs> {
        val granted = access.userSession(call) as? UserSessionLookup.Granted ?: return emptyMap()
        val tenant = access.tenantConnectionForCompany(granted.companyCode) ?: return emptyMap()
        return tenant.use { connection -> principalOf(connection, granted)?.let { TablePrefsStore.many(connection, it, ids) }.orEmpty() }
    }

    /**
     * Who the session is for the preferences: a user with a row in this company's application_users, else (only in the server workspace) an
     * active server owner by their central id, else nobody. The user row comes first, so an owner who enters a company as its business
     * owner (switcher) is that user, as always.
     */
    private fun principalOf(tenant: java.sql.Connection, granted: UserSessionLookup.Granted): PrefsPrincipal? {
        val isUser = tenant.prepareStatement("SELECT 1 FROM application_users WHERE id = ?").use { query ->
            query.setObject(1, granted.userId)
            query.executeQuery().use { it.next() }
        }
        return when {
            isUser -> PrefsPrincipal.user(granted.userId)
            granted.companyCode == ServerWorkspace.Code && access.isActiveServerOwner(granted.userId) -> PrefsPrincipal.server(granted.userId)
            else -> null
        }
    }

    // Nobody: a user principal with an id no row has. Reads find nothing and the guarded insert writes nothing.
    private val NoOne = PrefsPrincipal.user(java.util.UUID(0, 0))
}
