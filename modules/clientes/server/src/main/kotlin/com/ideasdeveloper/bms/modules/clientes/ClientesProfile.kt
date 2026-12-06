package com.ideasdeveloper.bms.modules.clientes

import com.ideasdeveloper.bms.server.i18n.localizedPayload
import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.texts.RecordTextForm
import com.ideasdeveloper.bms.server.modules.CustomerHistoryEntry
import com.ideasdeveloper.bms.server.modules.CustomerNote
import com.ideasdeveloper.bms.server.modules.CustomerHistoryWriter
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.modules.requireModuleAccess
import com.ideasdeveloper.bms.server.texts.RecordTextHelp
import com.ideasdeveloper.bms.server.texts.RecordTexts
import com.ideasdeveloper.bms.server.texts.ThreadShown
import com.ideasdeveloper.bms.ui.UiAction
import com.ideasdeveloper.bms.ui.UiBadge
import com.ideasdeveloper.bms.ui.UiButton
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiField
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiJson
import com.ideasdeveloper.bms.ui.UiList
import com.ideasdeveloper.bms.ui.UiListItem
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiRequest
import com.ideasdeveloper.bms.ui.UiRow
import com.ideasdeveloper.bms.ui.UiScreen
import com.ideasdeveloper.bms.ui.UiText
import com.ideasdeveloper.bms.ui.UiTextStyle
import com.ideasdeveloper.bms.ui.UiTone
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.sql.Connection
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The customer's profile ("ficha"), drawn by the app from these screens (server-driven, so it
 * changes without updating the app): the customer's data, whether it is shared with the other
 * companies of the business owner, a "Notas del cliente" tab (tastes and preferences, anything worth
 * knowing in every company; the CRM shows them in the lead) and one tab per company with what the
 * customer bought or hired there.
 * Modules write those events (ModuleAccessService.recordCustomerEvent, e.g. the CRM when a lead is
 * won) with a link to their record; users add entries by hand.
 */
internal object ClientesProfile {
    const val UiRoute = "/modules/clientes/ui"
    const val NotesTab = "notes"

    // Stores the events modules write (ServerModule.customerHistoryWriter).
    val writer = CustomerHistoryWriter { tenant, event ->
        val kind = event.kind.lowercase().filter { it in 'a'..'z' || it in '0'..'9' || it == '_' }
            .let { if (it.firstOrNull()?.isLetter() == true) it.take(32) else "event" }
        tenant.prepareStatement(
            """
            INSERT INTO customer_history (id, customer_id, module_id, kind, title, detail, author, link, source_ref, created_at)
            SELECT ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?
            WHERE EXISTS (SELECT 1 FROM customers WHERE id = ?)
            ON CONFLICT (module_id, source_ref) WHERE source_ref IS NOT NULL DO NOTHING
            """.trimIndent()
        ).use { insert ->
            insert.setObject(1, UUID.randomUUID())
            insert.setObject(2, event.customerId)
            insert.setString(3, event.moduleId.take(63))
            insert.setString(4, kind)
            insert.setString(5, event.title.trim().ifBlank { "Evento" }.take(300))
            insert.setString(6, event.detail.take(5_000))
            insert.setString(7, event.author.take(200))
            insert.setString(8, event.link?.let { UiJson.encodeToString(UiAction.serializer(), it) })
            insert.setString(9, event.sourceRef?.take(200))
            insert.setObject(10, OffsetDateTime.ofInstant(event.at, java.time.ZoneOffset.UTC))
            insert.setObject(11, event.customerId)
            insert.executeUpdate()
        }
    }

    class Note(val id: UUID, val body: String, val author: String, val companyCode: String, val userId: UUID?, val at: OffsetDateTime)

    class HistoryRow(val id: UUID, val at: OffsetDateTime, val moduleId: String, val kind: String, val title: String, val detail: String, val author: String, val link: UiAction?)

    // Ids of the modules that wrote in the customer's history (a handful): the visible ones are decided once for all of them.
    fun historyModules(tenant: Connection, customerId: UUID): Set<String> =
        tenant.prepareStatement("SELECT DISTINCT module_id FROM customer_history WHERE customer_id = ?").use { query ->
            query.setObject(1, customerId)
            query.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
        }

    // SQL of [history]: the module filter and the limit run in the database.
    const val HistorySql =
        "SELECT id, created_at, module_id, kind, title, detail, author, link::text AS link FROM customer_history WHERE customer_id = ? AND module_id = ANY(?) ORDER BY created_at DESC LIMIT ?"

    // Recorded history of the customer in the company of [tenant] written by [modules], newest first.
    fun history(tenant: Connection, customerId: UUID, modules: Set<String>, limit: Int): List<HistoryRow> = if (modules.isEmpty()) emptyList() else tenant.prepareStatement(
        HistorySql
    ).use { query ->
        query.setObject(1, customerId)
        query.setArray(2, tenant.createArrayOf("text", modules.toTypedArray()))
        query.setInt(3, limit)
        query.executeQuery().use { rows ->
            buildList {
                while (rows.next()) {
                    add(
                        HistoryRow(
                            id = rows.getObject("id", UUID::class.java),
                            at = rows.getObject("created_at", OffsetDateTime::class.java),
                            moduleId = rows.getString("module_id"),
                            kind = rows.getString("kind"),
                            title = rows.getString("title"),
                            detail = rows.getString("detail"),
                            author = rows.getString("author"),
                            link = rows.getString("link")?.let { runCatching { UiJson.decodeFromString(UiAction.serializer(), it) }.getOrNull() },
                        )
                    )
                }
            }
        }
    }

    /** Notes of a customer visible in the company of [tenant], read from its origin company, for other modules. */
    fun notesFor(access: ModuleAccessService, tenant: Connection, customerId: UUID, limit: Int): List<CustomerNote> {
        if (!ClientesSharing.supportsSharing(tenant)) return emptyList()
        val currentCode = access.companyOf(tenant)?.code ?: return emptyList()
        val customer = ClientesSharing.customer(tenant, customerId, currentCode)?.takeIf { it.visible } ?: return emptyList()
        val view = ClientesSharing.onCompany(access, tenant, currentCode, customer.origin) { origin -> notesView(access.textTranslation.records, customer.origin, origin, customerId, limit) }
            ?: throw ClientesSharingException(tr("No se pudo abrir la empresa del cliente."))
        val names = companyNames(access, currentCode)
        return view.notes.map { note ->
            CustomerNote(note.at.toInstant(), withCaption(view.thread.texts[note.id] ?: note.body, view.thread.caption(note.id)), note.author, nameOf(names, note.companyCode))
        }
    }

    /** A text with what goes after it (where it was written, or that its translation is on its way); the text alone when there is nothing to say. */
    fun withCaption(text: String, caption: String): String = if (caption.isBlank()) text else "$text\n$caption"

    /** The notes of a customer and what the reader sees of each one ([thread]). */
    class NotesView(val notes: List<Note>, val thread: ThreadShown)

    /**
     * The newest [limit] notes of the customer read in [origin], the database of the company [originCode] that stores them, as the reader sees them: the original
     * of the client in their language or the saved Spanish translated to it from the cache of that database; what the cache lacks is asked in the background.
     * Opening them counts as opening the notes (TRADUCCION_FASES_FINALES.md F-D): their queue, their cache and their quota are those of [originCode].
     */
    internal fun notesView(records: RecordTexts, originCode: String, origin: Connection, customerId: UUID, limit: Int = 200): NotesView {
        val notes = notes(origin, customerId).take(limit)
        val ids = notes.map { it.id }
        val thread = records.thread(
            originCode, origin, ClientesTextSpecs.Note, "body", notes.associate { it.id to it.body }, RecordTexts.originals(origin, ClientesTextSpecs.Note, ids),
        )
        return NotesView(notes, thread)
    }

    /**
     * The detail of the manual entries of [rows] as the reader sees it, with its caption (the other rows come back as they are): one query for the originals and
     * one for the cache, the provider only in the background. [companyCode] is the company whose database is [tenant].
     */
    fun shownHistory(records: RecordTexts, companyCode: String, tenant: Connection, rows: List<HistoryRow>): List<HistoryRow> {
        val manual = rows.filter { it.moduleId == ClientesModule.id && it.kind == "manual" && it.detail.isNotBlank() }
        if (manual.isEmpty()) return rows
        val thread = records.thread(
            companyCode, tenant, ClientesTextSpecs.History, "detail", manual.associate { it.id to it.detail }, RecordTexts.originals(tenant, ClientesTextSpecs.History, manual.map { it.id }),
        )
        return rows.map { row ->
            if (row in manual) HistoryRow(row.id, row.at, row.moduleId, row.kind, row.title, withCaption(thread.texts[row.id] ?: row.detail, thread.caption(row.id)), row.author, row.link) else row
        }
    }

    private fun notes(tenant: Connection, customerId: UUID): List<Note> = tenant.prepareStatement(
        "SELECT id, body, author, company_code, user_id, created_at FROM customer_notes WHERE customer_id = ? ORDER BY created_at DESC LIMIT 200"
    ).use { query ->
        query.setObject(1, customerId)
        query.executeQuery().use { rows ->
            buildList {
                while (rows.next()) {
                    add(
                        Note(
                            id = rows.getObject("id", UUID::class.java),
                            body = rows.getString("body"),
                            author = rows.getString("author"),
                            companyCode = rows.getString("company_code"),
                            userId = rows.getObject("user_id", UUID::class.java),
                            at = rows.getObject("created_at", OffsetDateTime::class.java),
                        )
                    )
                }
            }
        }
    }

    fun routes(route: Route, access: ModuleAccessService) {
        route.route(UiRoute) {
            get("/customer") {
                val permissions = call.profilePermissions(access, "clientes.view") ?: return@get
                val params = call.request.queryParameters.entries().associate { it.key to it.value.firstOrNull().orEmpty() }
                call.respondProfile(access, permissions, params, notice = null)
            }

            post("/customer") {
                val permissions = call.profilePermissions(access, "clientes.view") ?: return@post
                val params = call.request.queryParameters.entries().associate { it.key to it.value.firstOrNull().orEmpty() }
                val values = runCatching {
                    UiJson.parseToJsonElement(call.receiveText()).jsonObject.mapValues { it.value.jsonPrimitive.contentOrNull.orEmpty() }
                }.getOrNull().orEmpty()
                val notice = try {
                    withContext(Dispatchers.IO) { act(access, permissions, params, values) }
                } catch (failure: ClientesSharingException) {
                    UiNotice(failure.message.orEmpty(), UiTone.Danger)
                }
                call.respondProfile(access, permissions, params, notice)
            }
        }
    }

    // Runs the action of a POST (params["op"]) and says how it went.
    private fun act(access: ModuleAccessService, permissions: ModulePermissions, params: Map<String, String>, values: Map<String, String>): UiNotice {
        val id = params["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: throw ClientesSharingException(tr("Cliente invalido."))
        val currentCode = permissions.companyCode
        val tenant = access.tenantConnectionForCompany(currentCode) ?: throw ClientesSharingException(tr("No se pudo abrir la empresa."))
        return tenant.use { connection ->
            val customer = ClientesSharing.customer(connection, id, currentCode)?.takeIf { it.visible }
                ?: throw ClientesSharingException(tr("Cliente no encontrado."))
            val author = ClientesActivity.author(connection, permissions, access)
            when (params["op"]) {
                "restore" -> {
                    if (!canRestore(permissions, customer, currentCode)) throw ClientesSharingException(tr("No tienes permiso para restaurar este cliente o no se creo en esta empresa."))
                    when (ClientesServerModule.restoreLogged(connection, id, author)) {
                        ClientesServerModule.RestoreResult.NotFound -> throw ClientesSharingException(tr("El cliente no esta archivado."))
                        ClientesServerModule.RestoreResult.EmailTaken -> throw ClientesSharingException(tr("Otro cliente activo ya usa el correo {0}.", customer.email))
                        ClientesServerModule.RestoreResult.Restored -> Unit
                    }
                    ClientesServerModule.propagateLogged(access, connection, currentCode, id, author.actor)
                    UiNotice(tr("Cliente restaurado."), UiTone.Success)
                }
                "note" -> {
                    if (!permissions.has("clientes.edit")) throw ClientesSharingException(tr("No tienes permiso para editar clientes."))
                    val body = values["body"].orEmpty().trim()
                    if (body.isEmpty()) throw ClientesSharingException(tr("Escribe la nota."))
                    if (body.length > 5_000) throw ClientesSharingException(tr("La nota no puede pasar de 5000 caracteres."))
                    // The note lives in the origin company; the activity row goes to the company where the person acted.
                    ClientesLog.atomically(connection) {
                        ClientesSharing.onCompany(access, connection, currentCode, customer.origin) { origin ->
                            val insertNote = {
                                origin.prepareStatement(
                                    "INSERT INTO customer_notes (id, customer_id, body, user_id, author, company_code) VALUES (?, ?, ?, ?, ?, ?)"
                                ).use { insert ->
                                    insert.setObject(1, UUID.randomUUID())
                                    insert.setObject(2, id)
                                    insert.setString(3, body)
                                    // User ids belong to one company's database: only kept for notes written there.
                                    insert.setObject(4, author.userId.takeIf { customer.origin == currentCode })
                                    insert.setString(5, author.name)
                                    insert.setString(6, currentCode)
                                    insert.executeUpdate()
                                }
                            }
                            // A note written from another company is not queued in the origin (its quota pays for what its own people read): it is
                            // evaluated when somebody of the origin opens it.
                            if (customer.origin == currentCode) insertNote() else RecordTexts.systemWriting(origin) { insertNote() }
                        } ?: throw ClientesSharingException(tr("No se pudo abrir la empresa del cliente para guardar la nota."))
                        ClientesLog.record(
                            connection, author.actor, ClientesLog.Customer, id, customer.name, ActivityActions.Commented, "Agrego una nota al cliente ${customer.name}.",
                            listOf(ActivityChange.of("note", "Nota", null, RecordTextForm.lengthOf(body))),
                        )
                    }
                    UiNotice(tr("Nota agregada."), UiTone.Success)
                }
                "deletenote" -> {
                    val noteId = params["note"]?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: throw ClientesSharingException(tr("Nota invalida."))
                    val deletedLength = ClientesLog.atomically(connection) {
                        ClientesSharing.onCompany(access, connection, currentCode, customer.origin) { origin ->
                            val note = notes(origin, id).firstOrNull { it.id == noteId } ?: return@onCompany null
                            if (!canDeleteNote(permissions, note, currentCode)) throw ClientesSharingException(tr("Solo quien escribio la nota o el business owner pueden borrarla."))
                            // The activity row first, with the length of the note (its text never goes to the log).
                            ClientesLog.record(
                                connection, author.actor, ClientesLog.Note, noteId, customer.name, ActivityActions.Deleted, "Borro una nota del cliente ${customer.name}.",
                                listOf(ActivityChange.of("note", "Nota", RecordTextForm.lengthOf(note.body), null), ActivityChange.of("noteAuthor", "Autor de la nota", note.author, null)),
                            )
                            origin.prepareStatement("DELETE FROM customer_notes WHERE id = ? AND customer_id = ?").use { delete ->
                                delete.setObject(1, noteId)
                                delete.setObject(2, id)
                                if (delete.executeUpdate() == 1) note.body.length else null
                            }
                        }?.also { ClientesActivity.record(connection, id, "note_deleted", noteDeletedBody(it), author) }
                    }
                    if (deletedLength == null) throw ClientesSharingException(tr("Nota no encontrada."))
                    UiNotice(tr("Nota borrada."), UiTone.Success)
                }
                "history" -> {
                    if (!permissions.has("clientes.edit")) throw ClientesSharingException(tr("No tienes permiso para editar clientes."))
                    val title = values["title"].orEmpty().trim()
                    if (title.isEmpty()) throw ClientesSharingException(tr("Escribe que contrato o compro el cliente."))
                    if (title.length > 300) throw ClientesSharingException(tr("El titulo no puede pasar de 300 caracteres."))
                    val detail = values["detail"].orEmpty().trim().take(5_000)
                    ClientesLog.atomically(connection) {
                        writer.write(
                            connection,
                            com.ideasdeveloper.bms.server.modules.CustomerHistoryEvent(
                                customerId = id,
                                moduleId = ClientesModule.id,
                                kind = "manual",
                                title = title,
                                detail = detail,
                                author = author.name,
                            ),
                        )
                        ClientesLog.record(
                            connection, author.actor, ClientesLog.HistoryEntry, id, customer.name, ActivityActions.Created,
                            "Agrego una entrada al historial del cliente ${customer.name}.",
                            listOf(ActivityChange.of("title", "Titulo", null, title), ActivityChange.of("detail", "Detalle", null, RecordTextForm.lengthOf(detail))),
                        )
                    }
                    UiNotice(tr("Agregado al historial de {0}.", ClientesSharing.companyName(access, currentCode, currentCode)), UiTone.Success)
                }
                "linkuser" -> {
                    val accountId = params["account"]?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: throw ClientesSharingException(tr("Cuenta invalida."))
                    UiNotice(ClientesAccounts.link(connection, currentCode, permissions, id, accountId, author), UiTone.Success)
                }
                "unlinkuser" -> UiNotice(ClientesAccounts.unlink(connection, id, permissions, author), UiTone.Success)
                "deletehistory" -> {
                    if (!permissions.has("clientes.edit")) throw ClientesSharingException(tr("No tienes permiso para editar clientes."))
                    val entryId = params["entry"]?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: throw ClientesSharingException(tr("Entrada invalida."))
                    val title = ClientesLog.atomically(connection) {
                        val entry = manualEntryOf(connection, id, entryId) ?: return@atomically null
                        // The activity row first: the entry is gone right after.
                        ClientesLog.record(
                            connection, author.actor, ClientesLog.HistoryEntry, entryId, customer.name, ActivityActions.Deleted,
                            "Borro una entrada del historial del cliente ${customer.name}.",
                            listOf(ActivityChange.of("title", "Titulo", entry.first, null), ActivityChange.of("detail", "Detalle", RecordTextForm.lengthOf(entry.second), null)),
                        )
                        deleteManualEntry(connection, id, entryId)?.also { ClientesActivity.record(connection, id, "history_deleted", historyDeletedBody(it), author) }
                    } ?: throw ClientesSharingException(tr("Solo se pueden borrar las entradas agregadas a mano en esta empresa."))
                    UiNotice(tr("Entrada borrada del historial."), UiTone.Success)
                }
                else -> throw ClientesSharingException(tr("Accion desconocida."))
            }
        }
    }

    // Only the company where the customer was created archives and restores it (copies follow it).
    private fun canRestore(permissions: ModulePermissions, customer: ClientesSharing.Customer, currentCode: String): Boolean =
        customer.archived && customer.origin == currentCode && permissions.has("clientes.delete")

    /** Text of the activity row left when a note is deleted: only how long it was (the text of a note is never written in the history). */
    fun noteDeletedBody(length: Int): String = "Nota borrada ($length caracteres)"

    fun historyDeletedBody(title: String): String = "Entrada borrada del historial: ${title.trim()}"

    // Only the entries added by hand in Clientes (module 'clientes', kind 'manual') can be deleted; what other
    // modules wrote stays. Returns the title of the deleted entry, or null when there was nothing to delete.
    private fun deleteManualEntry(tenant: Connection, customerId: UUID, entryId: UUID): String? = tenant.prepareStatement(
        "DELETE FROM customer_history WHERE id = ? AND customer_id = ? AND module_id = ? AND kind = 'manual' RETURNING title"
    ).use { delete ->
        delete.setObject(1, entryId)
        delete.setObject(2, customerId)
        delete.setString(3, ClientesModule.id)
        delete.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
    }

    // Title and detail of a manual entry of the customer (what is about to be deleted), or null.
    private fun manualEntryOf(tenant: Connection, customerId: UUID, entryId: UUID): Pair<String, String>? = tenant.prepareStatement(
        "SELECT title, detail FROM customer_history WHERE id = ? AND customer_id = ? AND module_id = ? AND kind = 'manual'"
    ).use { query ->
        query.setObject(1, entryId)
        query.setObject(2, customerId)
        query.setString(3, ClientesModule.id)
        query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) to rows.getString(2).orEmpty() else null }
    }

    class ManualEntry(val id: UUID, val title: String, val at: OffsetDateTime)

    private fun manualEntries(tenant: Connection, customerId: UUID): List<ManualEntry> = tenant.prepareStatement(
        "SELECT id, title, created_at FROM customer_history WHERE customer_id = ? AND module_id = ? AND kind = 'manual' ORDER BY created_at DESC LIMIT 50"
    ).use { query ->
        query.setObject(1, customerId)
        query.setString(2, ClientesModule.id)
        query.executeQuery().use { rows ->
            buildList { while (rows.next()) add(ManualEntry(rows.getObject("id", UUID::class.java), rows.getString("title"), rows.getObject("created_at", OffsetDateTime::class.java))) }
        }
    }

    /**
     * The permissions to read the customer's data in [companyCode]: the user's own in the current company; in any other
     * company only the business owner (who owns them all) reads, as business owner of that company and with no user or
     * module permissions taken from the current one. Null for anyone else: they never see another company.
     */
    fun permissionsIn(companyCode: String, current: ModulePermissions): ModulePermissions? = when {
        companyCode == current.companyCode -> current
        current.businessOwner -> ModulePermissions(companyCode, "", businessOwner = true, granted = emptySet(), userId = null, serverOwner = false)
        else -> null
    }

    /** What a module reported about the customer in a company: how many events and the date of the last one. */
    class ModuleUse(val name: String, val count: Int, val last: String)

    /** The same module twice (customer_history and its own timeline) counts once: the larger count and the later date. */
    fun mergeUsage(uses: List<ModuleUse>): List<ModuleUse> =
        uses.groupBy { it.name }.map { (name, group) -> ModuleUse(name, group.maxOf { it.count }, group.maxOf { it.last }) }.sortedBy { it.name.lowercase() }

    fun usageLine(use: ModuleUse): String =
        if (use.count == 1) tr("{0}: {1} registro, ultimo {2}", use.name, use.count, use.last.take(10)) else tr("{0}: {1} registros, ultimo {2}", use.name, use.count, use.last.take(10))

    /** Names of the companies of the group by code, read once per request (one central query, not one per note). */
    fun companyNames(access: ModuleAccessService, currentCode: String): Map<String, String> =
        access.groupCompanies(currentCode).associate { it.code to it.name }

    /** Name of a company, or its code when it is no longer in the group. */
    fun nameOf(names: Map<String, String>, code: String): String = names[code] ?: code

    // Readable name of a module id written in customer_history.
    fun moduleLabel(moduleId: String): String = moduleId.replace('_', ' ').replaceFirstChar { it.uppercase() }

    // Modules with something in the customer's history of this company (what the user may see), with count and last date.
    // [entries] are the customer's history of that company already read for the user (the same list the tab shows).
    private fun moduleUsage(access: ModuleAccessService, companyTenant: Connection, permissions: ModulePermissions, customerId: UUID, entries: List<CustomerHistoryEntry>): List<ModuleUse> {
        val recorded = companyTenant.prepareStatement(
            "SELECT module_id, count(*) AS total, max(created_at) AS last_at FROM customer_history WHERE customer_id = ? GROUP BY module_id"
        ).use { query ->
            query.setObject(1, customerId)
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(Triple(rows.getString("module_id"), rows.getInt("total"), rows.getObject("last_at", OffsetDateTime::class.java).toString()))
                    }
                }
            }
        }
        // One answer for all the module ids, not one query per id.
        val allowed = access.visibleCustomerEventModules(companyTenant, permissions, recorded.map { it.first }.toSet())
        val visible = recorded.filter { it.first in allowed }
            .map { (moduleId, count, last) -> ModuleUse(moduleLabel(moduleId), count, last) }
        // The timelines of other modules (CRM, hotspot...) already apply the module's own rules.
        val others = entries
            .filter { it.moduleId != ClientesModule.id }
            .groupBy { it.moduleName }
            .map { (name, entries) -> ModuleUse(name, entries.size, entries.maxOf { it.at }) }
        return mergeUsage(visible + others)
    }

    private fun canDeleteNote(permissions: ModulePermissions, note: Note, currentCode: String): Boolean =
        permissions.businessOwner || (note.companyCode == currentCode && note.userId != null && note.userId == permissions.userId && !permissions.serverOwner)

    private suspend fun ApplicationCall.respondProfile(access: ModuleAccessService, permissions: ModulePermissions, params: Map<String, String>, notice: UiNotice?) {
        val screen = withContext(Dispatchers.IO) {
            access.tenantConnectionForCompany(permissions.companyCode)?.use { tenant -> screen(access, tenant, permissions, params, notice) }
        } ?: UiScreen(tr("Cliente"), notice = UiNotice(tr("No se pudo abrir la empresa."), UiTone.Danger))
        respondText(UiJson.encodeToString(UiScreen.serializer(), localizedPayload(screen)), ContentType.Application.Json)
    }

    private fun screen(access: ModuleAccessService, tenant: Connection, permissions: ModulePermissions, params: Map<String, String>, notice: UiNotice?): UiScreen {
        val currentCode = permissions.companyCode
        val id = params["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val customer = id?.let { ClientesSharing.customer(tenant, it, currentCode) }?.takeIf { it.visible }
            ?: return UiScreen(tr("Cliente"), notice = UiNotice(tr("Cliente no encontrado."), UiTone.Danger))
        if (!ClientesSharing.supportsSharing(tenant)) {
            return UiScreen(customer.name, notice = UiNotice(tr("La empresa todavia no aplica la actualizacion de Clientes."), UiTone.Warning))
        }
        val tabs = ClientesSharing.tabs(access, tenant, currentCode, customer, permissions.businessOwner)
        val linked = access.linkedCompanies(currentCode, ClientesLinking.LinkPurpose)
        val accountsReady = ClientesAccounts.supported(tenant)
        val userLink = if (accountsReady) ClientesAccounts.linkOf(tenant, customer.id) else null
        val tab = params["tab"].orEmpty().takeIf { requested -> requested == NotesTab || tabs.any { it.code == requested } } ?: NotesTab
        // Company names read once for the whole screen (the notes and the summary no longer ask the central database each time).
        val names = companyNames(access, currentCode)
        val originName = nameOf(names, customer.origin)
        // The customer's history of each company is read once and shared by the summary and the open tab.
        val histories = HashMap<String, List<CustomerHistoryEntry>?>()
        // containsKey: a company that does not open (null) is not opened again by the tab after the summary.
        fun historyOf(companyCode: String): List<CustomerHistoryEntry>? = if (histories.containsKey(companyCode)) histories[companyCode] else {
            ClientesSharing.onCompany(access, tenant, currentCode, companyCode) { companyTenant ->
                val inCompany = permissionsIn(companyCode, permissions)
                if (inCompany != null && ClientesSharing.supportsSharing(companyTenant) && ClientesSharing.visible(companyTenant, customer.id)) {
                    access.customerHistory(companyTenant, inCompany, customer.id)
                } else {
                    emptyList()
                }
            }.also { histories[companyCode] = it }
        }
        fun open(nextTab: String) = UiNavigate("customer", mapOf("id" to customer.id.toString(), "tab" to nextTab))
        fun post(op: String, extra: Map<String, String> = emptyMap(), formId: String? = null, confirm: String? = null) =
            UiRequest("$UiRoute/customer", params = mapOf("id" to customer.id.toString(), "tab" to tab, "op" to op) + extra, formId = formId, confirm = confirm)

        val details = UiCard(
            title = customer.name,
            children = listOfNotNull(
                UiText(tr("Codigo de cliente: {0}", customer.code)),
                customer.email.takeIf { it.isNotBlank() }?.let { email ->
                    when (customer.emailStatus) {
                        // A badge next to the email only for customers whose email was asked for in a form: the rest have no state.
                        "verified" -> UiList(listOf(UiListItem(title = tr("Correo: {0}", email), badges = listOf(UiBadge(tr("Correo verificado"), UiTone.Success)))))
                        "unverified" -> UiList(listOf(UiListItem(title = tr("Correo: {0}", email), badges = listOf(UiBadge(tr("Correo sin verificar"), UiTone.Warning)))))
                        else -> UiText(tr("Correo: {0}", email))
                    }
                },
                customer.phone.takeIf { it.isNotBlank() }?.let { UiText(tr("Telefono: {0}", it)) },
                UiText(tr("Creado en {0}", originName), UiTextStyle.Caption),
                UiText(linkText(linked.map { it.name }, originName), UiTextStyle.Caption),
                UiText(tr("Roles: {0}", ClientesAccounts.roles(userLink, ClientesAccounts.canSeeAccount(permissions)).joinToString(", ")), UiTextStyle.Caption),
                customer.archived.takeIf { it }?.let { UiText(tr("Cliente archivado."), tone = UiTone.Warning) },
            ),
            actions = listOfNotNull(
                if (canRestore(permissions, customer, currentCode)) {
                    UiButton(tr("Restaurar cliente"), post("restore", confirm = tr("El cliente vuelve a aparecer en la lista y en las empresas vinculadas. Continuar?")))
                } else {
                    null
                },
                if (permissions.businessOwner) UiButton(tr("Empresas vinculadas"), UiNavigate("links"), style = "secondary") else null,
                if (ClientesLinkScreens.canSeeActivity(permissions)) UiButton(tr("Registro de Clientes"), UiNavigate("activity"), style = "secondary") else null,
            ),
        )

        // The custom fields of free text (textarea) in the language of the reader (TRADUCCION_FASES_FINALES.md F-D).
        val longTexts = longTextsCard(access, tenant, currentCode, customer.id)

        // Optional link with the user account of this company; it grants no permission. Only who may link sees it.
        val accountCard = if (accountsReady && ClientesAccounts.canLink(permissions)) accountSection(tenant, customer, userLink, ::post) else null

        // What the customer did, by company of the visible tabs: the modules that have something and how much.
        val summary = UiCard(
            title = tr("Resumen"),
            children = tabs.map { company ->
                val uses = historyOf(company.code)?.let { entries ->
                    ClientesSharing.onCompany(access, tenant, currentCode, company.code) { companyTenant ->
                        if (ClientesSharing.supportsSharing(companyTenant) && ClientesSharing.visible(companyTenant, customer.id)) {
                            moduleUsage(access, companyTenant, permissionsIn(company.code, permissions) ?: return@onCompany emptyList(), customer.id, entries)
                        } else {
                            emptyList()
                        }
                    }
                }
                val lines = when {
                    uses == null -> listOf(UiText(tr("No se pudo abrir {0}.", company.name), tone = UiTone.Danger))
                    uses.isEmpty() -> listOf(UiText(tr("Sin actividad registrada."), UiTextStyle.Caption))
                    else -> uses.map { UiText(usageLine(it)) }
                }
                UiCard(title = company.name, children = lines)
            },
        )

        val tabRow = UiRow(
            children = listOf(UiButton(tr("Notas del cliente"), open(NotesTab), style = if (tab == NotesTab) "primary" else "secondary")) +
                tabs.map { company -> UiButton(company.name, open(company.code), style = if (tab == company.code) "primary" else "secondary") },
            spacing = 8,
        )

        val content: List<UiNode> = if (tab == NotesTab) {
            val view = ClientesSharing.onCompany(access, tenant, currentCode, customer.origin) { origin -> notesView(access.textTranslation.records, customer.origin, origin, customer.id) }
            val notes = view?.notes
            listOfNotNull(
                UiText(tr("Gustos, preferencias y datos generales del cliente, para no preguntarlos en cada visita o lead. Se ven en todas las empresas donde esta el cliente y en sus leads del CRM."), UiTextStyle.Caption),
                if (notes == null) {
                    UiText(tr("No se pudo abrir {0} para leer las notas.", originName), tone = UiTone.Danger)
                } else {
                    UiList(
                        items = notes.map { note ->
                            UiListItem(
                                title = view.thread.texts[note.id] ?: note.body,
                                subtitle = listOf(listOf(note.author, nameOf(names, note.companyCode)).filter { it.isNotBlank() }.joinToString(" - "), view.thread.caption(note.id))
                                    .filter { it.isNotBlank() }.joinToString(" "),
                                trailing = note.at.toLocalDate().toString(),
                                action = if (canDeleteNote(permissions, note, currentCode)) post("deletenote", mapOf("note" to note.id.toString()), confirm = tr("Borrar esta nota?")) else null,
                            )
                        },
                        emptyText = tr("Sin notas del cliente."),
                    )
                },
                if (permissions.has("clientes.edit")) {
                    UiForm(
                        id = "note",
                        fields = listOf(UiField("body", tr("Nueva nota"), "textarea", required = true, placeholder = tr("Ej.: prefiere habitacion en planta baja, alergico al mani"))),
                        submit = UiButton(tr("Agregar nota"), post("note", formId = "note")),
                    )
                } else {
                    null
                },
            )
        } else {
            val company = tabs.first { it.code == tab }
            val entries = historyOf(company.code)
            listOfNotNull(
                UiText(tr("Lo que el cliente compro o contrato en {0}. Las ventas del CRM se agregan solas; toca una para ver el detalle.", company.name), UiTextStyle.Caption),
                if (entries == null) {
                    UiText(tr("No se pudo abrir {0}.", company.name), tone = UiTone.Danger)
                } else {
                    UiList(items = entries.map(::historyItem), emptyText = tr("Sin historial en {0}.", company.name))
                },
                if (company.code == currentCode && permissions.has("clientes.edit")) {
                    manualEntries(tenant, customer.id).takeIf { it.isNotEmpty() }?.let { manual ->
                        UiCard(
                            title = tr("Entradas agregadas a mano"),
                            children = listOf(
                                UiList(
                                    items = manual.map { entry ->
                                        UiListItem(
                                            title = entry.title,
                                            trailing = entry.at.toLocalDate().toString(),
                                            badges = listOf(UiBadge(tr("Borrar"), UiTone.Danger)),
                                            action = post("deletehistory", mapOf("entry" to entry.id.toString()), confirm = tr("Borrar esta entrada del historial?")),
                                        )
                                    },
                                ),
                            ),
                        )
                    }
                } else {
                    null
                },
                if (company.code == currentCode && permissions.has("clientes.edit")) {
                    UiForm(
                        id = "history",
                        fields = listOf(
                            UiField("title", tr("Que compro o contrato"), required = true, placeholder = tr("Ej.: Paquete de 3 noches")),
                            UiField("detail", tr("Detalle"), "textarea"),
                        ),
                        submit = UiButton(tr("Agregar al historial"), post("history", formId = "history")),
                    )
                } else {
                    null
                },
            )
        }
        return UiScreen(title = customer.name, notice = notice, body = listOfNotNull(details, longTexts, accountCard, summary, tabRow) + content)
    }

    /**
     * The custom fields of type textarea that the customer has filled, each one as the reader sees it: the original of the client in the language of the
     * reader, else the saved Spanish translated to it from the cache of the customer (asked in the background the first time). Null when there is none.
     * Opening the customer counts as opening it: what was never evaluated is queued ahead of the rest.
     */
    private fun longTextsCard(access: ModuleAccessService, tenant: Connection, companyCode: String, customerId: UUID): UiCard? {
        val keys = ClientesTextSpecs.textareaKeys(tenant)
        if (keys.isEmpty()) return null
        val attributes = ClientesSharing.row(tenant, customerId)?.attributes?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() } ?: return null
        val state = ClientesTextSpecs.stateOf(tenant, customerId, attributes, keys)
        if (state.texts.isEmpty()) return null
        val records = access.textTranslation.records
        val pending = customerId in records.opened(tenant, ClientesTextSpecs.Customer, listOf(state))
        val shown = records.shown(companyCode, tenant, ClientesTextSpecs.Customer, state, pending)
        val labels = ClientesFields.localized(ClientesFieldTexts.env(access, tenant, companyCode), tenant).fields.filter { it.fieldType == "textarea" }
        val children = labels.flatMap { field ->
            val name = ClientesTextSpecs.storageField(field.fieldKey)
            val text = shown[name] ?: return@flatMap emptyList<UiNode>()
            listOfNotNull(
                UiText(field.label, UiTextStyle.Caption),
                UiText(text.text),
                RecordTextHelp.helpFor(state.entries[name], text).takeIf { it.isNotBlank() }?.let { UiText(it, UiTextStyle.Caption) },
            )
        }
        return if (children.isEmpty()) null else UiCard(title = tr("Datos del cliente"), children = children)
    }

    // "Cuenta de usuario": the linked account with Desenlazar, or the free accounts with this card's email to link.
    private fun accountSection(
        tenant: Connection,
        customer: ClientesSharing.Customer,
        link: ClientesAccounts.Link?,
        post: (String, Map<String, String>, String?, String?) -> UiRequest,
    ): UiCard = UiCard(
        title = tr("Cuenta de usuario"),
        children = buildList<UiNode> {
            add(UiText(tr("Opcional: enlaza la cuenta de usuario de esta empresa que tiene el mismo correo que la ficha. El enlace no da permisos a la cuenta. El correo de la cuenta no se verifica: confirma que la cuenta es de esta persona."), UiTextStyle.Caption))
            when {
                link != null -> {
                    add(UiText(link.account?.let { "${it.name} (${it.email})" } ?: tr("La cuenta enlazada ya no existe.")))
                    add(UiText(tr("Enlazada por {0} el {1}", link.linkedBy, link.linkedAt.toLocalDate()), UiTextStyle.Caption))
                    if (link.account != null && !ClientesAccounts.emailMatches(link.account.email, customer.email)) {
                        add(UiText(tr(ClientesAccounts.MismatchWarning), tone = UiTone.Warning))
                    }
                    add(UiButton(tr("Desenlazar cuenta"), post("unlinkuser", emptyMap(), null, tr("La ficha y la cuenta siguen igual; solo se quita el enlace. Continuar?")), style = "danger"))
                }
                customer.archived -> add(UiText(tr("Restaura el cliente para enlazar una cuenta."), UiTextStyle.Caption))
                customer.email.isBlank() -> add(UiText(tr("La ficha no tiene correo: agregalo para poder enlazar una cuenta."), tone = UiTone.Warning))
                else -> {
                    val candidates = ClientesAccounts.candidates(tenant, customer.email)
                    if (candidates.isEmpty()) add(UiText(tr("No hay una cuenta libre con el correo {0}.", customer.email), UiTextStyle.Caption))
                    candidates.forEach { account ->
                        add(UiButton(tr("Enlazar a {0}", account.name), post("linkuser", mapOf("account" to account.id.toString()), null, tr("Enlazar la cuenta de {0} ({1}) con esta ficha?", account.name, account.email)), style = "secondary"))
                    }
                }
            }
        },
    )

    /** Says whether the company is linked: which companies share their customers with this one. [linkedNames] has the current company first. */
    fun linkText(linkedNames: List<String>, originName: String): String =
        if (linkedNames.size > 1) tr("Empresa vinculada: los clientes se comparten con {0}.", linkedNames.drop(1).joinToString()) else tr("Empresa no vinculada: este cliente solo se ve en {0}.", originName)

    private fun historyItem(entry: CustomerHistoryEntry): UiListItem = UiListItem(
        title = entry.title,
        subtitle = listOf(entry.detail, entry.author).filter { it.isNotBlank() }.joinToString("\n"),
        trailing = entry.at.take(16).replace('T', ' '),
        badges = listOf(UiBadge(entry.moduleName)),
        action = entry.link,
    )

    // The user's permissions in Clientes when they hold [permissionId]; otherwise answers and returns null.
    private suspend fun ApplicationCall.profilePermissions(access: ModuleAccessService, permissionId: String): ModulePermissions? {
        val permissions = requireModuleAccess(access, ClientesModule.id) ?: return null
        if (!permissions.has(permissionId)) {
            respond(HttpStatusCode.Forbidden, ClientesErrorResponse("missing_permission", tr("No tienes permiso para usar esta funcion.")))
            return null
        }
        return permissions
    }
}
