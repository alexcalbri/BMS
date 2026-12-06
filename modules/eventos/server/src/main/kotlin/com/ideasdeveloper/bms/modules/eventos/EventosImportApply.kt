package com.ideasdeveloper.bms.modules.eventos

import com.ideasdeveloper.bms.server.texts.RecordTextForm
import com.ideasdeveloper.bms.server.texts.RecordTexts
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import org.slf4j.LoggerFactory
import com.ideasdeveloper.bms.modules.eventos.api.EventStatus
import com.ideasdeveloper.bms.modules.eventos.api.EventosUser
import com.ideasdeveloper.bms.modules.eventos.api.ImportOutcome
import com.ideasdeveloper.bms.modules.eventos.api.ImportSummary
import com.ideasdeveloper.bms.modules.eventos.api.ImportedEvent

/**
 * Writes imported rows into Eventos. Every row is its own transaction, idempotent (the event is found by its import_key),
 * and never sends notices. Everything imported is a private event with its client.
 */
object EventosImportApply {
    private val log = LoggerFactory.getLogger(EventosImportApply::class.java)
    private const val MaxKey = 200
    private const val MaxCustomerName = 200
    private const val MaxPhone = 40
    private const val ImportAuthor = "Importación"
    private const val NoSpace = "Sin espacio"
    private const val CancelledInSource = "Cancelado en el sistema de origen."

    // ---- pure rules ----

    /** Cuts [text] to [max] characters ending with "…" instead of failing. */
    fun clip(text: String, max: Int): String = EventosRules.clip(text, max)

    /** The user whose email is [email], ignoring case and spaces. */
    fun matchUser(email: String?, users: List<EventosUser>): EventosUser? {
        val wanted = email?.trim()?.lowercase().orEmpty()
        if (wanted.isEmpty()) return null
        return users.firstOrNull { it.email.trim().lowercase() == wanted }
    }

    /** A usable e-mail in lower case, or "" when it is empty or not valid. */
    fun cleanEmail(email: String): String {
        val clean = email.trim()
        return if (clean.isEmpty() || !clean.contains('@') || clean.length > 254 || clean.any { it.isWhitespace() }) "" else clean.lowercase()
    }

    /** The notes followed by [extra]; the notes give up room for it, so the result never exceeds the notes limit. */
    fun notesWithExtra(notes: String, extra: String?): String {
        val base = notes.trim()
        val add = extra?.trim().orEmpty()
        if (add.isEmpty()) return clip(base, EventosRules.MaxText)
        if (base.isEmpty()) return clip(add, EventosRules.MaxText)
        val room = (EventosRules.MaxText - add.length - 2).coerceAtLeast(0)
        return if (room == 0) clip(add, EventosRules.MaxText) else clip(base, room) + "\n\n" + add
    }

    /** What an import would do, for the preview. Pure. [existingEmails] are the e-mails (any case) of customers that already exist. */
    fun summary(rows: List<ImportedEvent>, users: List<EventosUser>, existingEmails: Set<String> = emptySet()): ImportSummary {
        val problems = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        val valid = mutableListOf<ImportedEvent>()
        rows.forEach { row ->
            val key = row.key.trim()
            when {
                key.isEmpty() -> problems += tr("Un ítem no tiene identificador y se omitirá.")
                row.startsAt == null -> problems += tr("El ítem {0} no tiene fecha y se omitirá.", key)
                row.title.isBlank() && row.clientName.isBlank() -> problems += tr("El ítem {0} no tiene título ni cliente y se omitirá.", key)
                !seen.add(key) -> problems += tr("El ítem {0} aparece más de una vez.", key)
                else -> valid += row
            }
        }
        val known = existingEmails.map { it.trim().lowercase() }.toSet()
        val newEmails = linkedSetOf<String>()
        var withoutEmail = 0
        valid.forEach { row ->
            val email = cleanEmail(row.clientEmail)
            if (email.isEmpty()) withoutEmail++ else if (email !in known) newEmails += email
        }
        val matched = linkedMapOf<String, String>()
        val unmatched = linkedMapOf<String, String>()
        valid.forEach { row ->
            val user = matchUser(row.responsibleEmail, users)
            val email = row.responsibleEmail?.trim().orEmpty()
            when {
                user != null -> matched.putIfAbsent(user.id.toString(), user.name)
                email.isNotEmpty() -> unmatched.putIfAbsent(email.lowercase(), email)
                !row.responsibleName.isNullOrBlank() -> unmatched.putIfAbsent(row.responsibleName.trim().lowercase(), row.responsibleName.trim())
                else -> Unit
            }
        }
        return ImportSummary(
            events = valid.size,
            newCustomers = newEmails.size + withoutEmail,
            matchedPeople = matched.values.toList(),
            unmatchedPeople = unmatched.values.toList(),
            bySpace = valid.groupingBy { it.space.trim().ifEmpty { NoSpace } }.eachCount(),
            problems = problems,
        )
    }

    // ---- database ----

    private fun PreparedStatement.bind(params: List<Any?>) {
        params.forEachIndexed { index, value ->
            setObject(index + 1, if (value is java.time.Instant) value.atOffset(java.time.ZoneOffset.UTC) else value)
        }
    }

    private fun <T> Connection.rows(sql: String, params: List<Any?>, map: (ResultSet) -> T): List<T> =
        prepareStatement(sql).use { statement ->
            statement.bind(params)
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(map(rows)) } }
        }

    private fun Connection.exec(sql: String, params: List<Any?>): Int =
        prepareStatement(sql).use { statement ->
            statement.bind(params)
            statement.executeUpdate()
        }

    // ---- activity log ----

    /**
     * The actor of an import: [startedBy] (the company user who started it) with the current name read from application_users
     * on the same connection; "Usuario desconocido" when the row is gone; an anonymous import without a user.
     */
    fun importActor(tenant: Connection, startedBy: UUID?, stored: String? = null): ActivityActor {
        // The actor kept with the job when it started (an AI agent, a server owner...): rebuilt exactly; old jobs fall back to the user id.
        ActivityActor.restoreImportOrNull(stored)?.let { return it }
        if (startedBy == null) return ActivityActor.import(null)
        val name = tenant.rows("SELECT COALESCE(NULLIF(trim(display_name), ''), postgres_role) FROM application_users WHERE id = ?", listOf(startedBy)) { it.getString(1) }.firstOrNull()
        return ActivityActor.import(ActivityActor.user(startedBy, name?.takeIf { it.isNotBlank() } ?: "Usuario desconocido"))
    }

    /**
     * The single row of a finished import (who started it, the source and the totals); the caller writes it in the same
     * transaction that closes the job. [outcome] says so when it did not end normally.
     */
    fun recordImportTotal(
        tenant: Connection,
        activity: ActivityActor,
        jobId: UUID?,
        source: String,
        board: String,
        created: Int,
        updated: Int,
        skipped: Int,
        failed: Int,
        outcome: String = "",
    ) = EventosActivity.importTotal(tenant, activity, jobId, source, board, created, updated, skipped, failed, outcome)

    private class Applied(val outcome: ImportOutcome, val eventId: UUID, val customerId: UUID, val createdCustomer: Boolean)

    /**
     * Creates or updates the private event of [row] (one transaction, same result when repeated) with its client, and adds the
     * payments not there yet. Sends no notices and writes nothing in the customer history (the timeline reads the event with its own date). A row without key, date, or title and client is skipped.
     */
    fun apply(
        access: ModuleAccessService,
        tenant: Connection,
        row: ImportedEvent,
        users: List<EventosUser>,
        author: String,
        @Suppress("UNUSED_PARAMETER") today: LocalDate,
        // Quien importa (ActivityActor.import de quien la empezo): actor de cada fila del registro.
        activity: ActivityActor = ActivityActor.import(null),
    ): ImportOutcome = apply(tenant, row, users, author, activity) { customerId ->
        runCatching { access.customerChanged(tenant, customerId) }
            .onFailure { log.warn("No se pudo avisar a Clientes de un cliente importado ({}).", it.javaClass.simpleName) }
    }

    /** The same as the one with [ModuleAccessService]; [customerCreated] is told the id of the customer the row created (after the transaction). */
    fun apply(tenant: Connection, row: ImportedEvent, users: List<EventosUser>, author: String, activity: ActivityActor, customerCreated: (UUID) -> Unit): ImportOutcome {
        val key = row.key.trim()
        if (key.isEmpty()) return ImportOutcome.Skipped("sin identificador")
        if (key.length > MaxKey) return ImportOutcome.Skipped("identificador demasiado largo: $key")
        if (row.startsAt == null) return ImportOutcome.Skipped("sin fecha")
        if (row.title.isBlank() && row.clientName.isBlank()) return ImportOutcome.Skipped("sin título ni cliente")
        val applied = EventosRepository.transaction(tenant) {
            // What an import writes is not queued: those texts are translated when somebody opens the event.
            RecordTexts.importing(tenant)
            applyRow(tenant, key, row, users, author, activity)
        }
        if (applied.createdCustomer) customerCreated(applied.customerId)
        return applied.outcome
    }

    private fun resolveCustomer(tenant: Connection, row: ImportedEvent, title: String, activity: ActivityActor): Pair<UUID, Boolean> {
        val email = cleanEmail(row.clientEmail)
        if (email.isNotEmpty()) {
            val existing = tenant.rows(
                "SELECT c.id FROM customers c WHERE lower(c.primary_email) = lower(?) AND ${EventosRepository.VisibleCustomer} ORDER BY c.created_at LIMIT 1",
                listOf(email),
            ) { it.getObject("id", UUID::class.java) }.firstOrNull()
            if (existing != null) return existing to false
        }
        val id = UUID.randomUUID()
        val name = clip(row.clientName.trim().ifEmpty { title }, MaxCustomerName)
        val phone = clip(row.clientPhone.trim(), MaxPhone)
        tenant.exec(
            "INSERT INTO customers (id, display_name, primary_email, primary_phone, status, customer_type) VALUES (?, ?, ?, ?, 'active', 'eventos')",
            listOf(id, name, email, phone),
        )
        EventosActivity.customerCreated(tenant, activity, id, name, email, phone)
        return id to true
    }

    private fun applyRow(tenant: Connection, key: String, row: ImportedEvent, users: List<EventosUser>, author: String, activity: ActivityActor): Applied {
        val zone = ZoneId.systemDefault()
        // What the stored texts call the source of the row ("Monday").
        val source = EventosImportSources.titleFor(key)
        val startsAt = (row.startsAt ?: throw EventosValidationException("El evento no tiene fecha.")).atZone(zone).toInstant()
        val endsAt = row.endsAt?.atZone(zone)?.toInstant()?.takeIf { !it.isBefore(startsAt) }
        val title = clip(row.title.trim().ifEmpty { row.clientName.trim() }, EventosRules.MaxTitle)
        val settings = EventosRepository.settings(tenant)

        val existing = tenant.rows("SELECT id, client_customer_id FROM eventos_events WHERE import_key = ?", listOf(key)) {
            it.getObject("id", UUID::class.java) to it.getObject("client_customer_id", UUID::class.java)
        }.firstOrNull()
        var createdCustomer = false
        val customerId = existing?.second ?: resolveCustomer(tenant, row, title, activity).let { (id, created) ->
            createdCustomer = created
            id
        }

        val responsible = matchUser(row.responsibleEmail, users)
        val unmatched = if (responsible != null) null else row.responsibleEmail?.trim()?.takeIf { it.isNotEmpty() } ?: row.responsibleName?.trim()?.takeIf { it.isNotEmpty() }
        val status = if (row.status == EventStatus.Full) EventStatus.Published else row.status
        val input = EventInput(
            kind = EventKind.Private,
            title = title,
            description = clip(row.description.trim(), EventosRules.MaxText),
            category = clip(row.category.trim(), EventosRules.MaxCategory),
            space = clip(row.space.trim(), EventosRules.MaxSpace),
            startsAt = startsAt,
            endsAt = endsAt,
            responsibleUserId = responsible?.id,
            clientCustomerId = customerId,
            agreedAmount = row.agreedAmount?.let { EventosRules.money(it) }?.takeIf { EventosRules.validMoney(it) },
            guests = row.guests?.takeIf { it in 1..EventosRules.MaxGuests },
            notes = notesWithExtra(row.notes, unmatched?.let { "Responsable en $source: $it" }),
        )
        val cancelReason = if (status == EventStatus.Cancelled) CancelledInSource else ""

        val eventId: UUID
        val created: Boolean
        val responsibleName = responsible?.name
        val clientName = row.clientName.trim().ifEmpty { null }
        if (existing == null) {
            eventId = UUID.randomUUID()
            EventosRepository.insertEvent(tenant, eventId, input, status, settings.currency, author.ifBlank { ImportAuthor }.take(160), importKey = key)
            EventosActivity.eventCreated(tenant, activity, eventId, input, responsibleName, clientName, "Importa el evento ${input.title} desde $source.")
            if (status == EventStatus.Cancelled) EventosRepository.setStatus(tenant, eventId, status, cancelReason)
            if (status == EventStatus.Cancelled) EventosActivity.eventStatusChanged(tenant, activity, eventId, input.title, EventStatus.Draft, status, cancelReason)
            created = true
        } else {
            eventId = existing.first
            // Antes de cambiarlo: el evento tal como esta, para escribir solo lo que la importacion cambia.
            val before = EventosRepository.getEvent(tenant, eventId)?.event
            val beforeResponsible = before?.responsibleUserId?.let { id -> users.firstOrNull { it.id == id }?.name }
            // Reimporting the same original keeps the Spanish a translation left in the description.
            val description = RecordTextForm.imported(tenant, EventosTextSpecs.Event, eventId, "description", before?.description.orEmpty(), input.description)
            // Only the fields Monday owns: series, host and notes stay as the team left them; the responsible changes only when matched.
            tenant.exec(
                """
                UPDATE eventos_events
                SET title = ?, description = ?, category = ?, space = ?, starts_at = ?, ends_at = ?, client_customer_id = ?,
                    agreed_amount = ?, guests = ?, responsible_user_id = COALESCE(?::uuid, responsible_user_id), updated_at = now()
                WHERE id = ?
                """.trimIndent(),
                listOf(
                    input.title, description, input.category, input.space, startsAt, endsAt, customerId,
                    input.agreedAmount, input.guests, responsible?.id, eventId,
                ),
            )
            // The state changes only from draft (tentative) or towards cancelled.
            val currentStatus = tenant.rows("SELECT status FROM eventos_events WHERE id = ?", listOf(eventId)) { it.getString("status") }.firstOrNull()
            if (currentStatus == EventStatus.Draft.code || status == EventStatus.Cancelled) {
                EventosRepository.setStatus(tenant, eventId, status, cancelReason)
                val from = EventStatus.fromCode(currentStatus) ?: EventStatus.Draft
                if (from != status) EventosActivity.eventStatusChanged(tenant, activity, eventId, input.title, from, status, cancelReason)
            }
            if (before != null) {
                // Lo que la importacion escribe: campos de Monday; el estado ya tiene su fila.
                val after = before.copy(
                    title = input.title, description = description, category = input.category, space = input.space,
                    startsAt = startsAt, endsAt = endsAt, clientCustomerId = customerId, agreedAmount = input.agreedAmount,
                    guests = input.guests, responsibleUserId = responsible?.id ?: before.responsibleUserId,
                    clientName = if (customerId == before.clientCustomerId) before.clientName else clientName ?: before.clientName,
                )
                EventosActivity.eventChanged(tenant, activity, before, beforeResponsible, after, responsible?.name ?: beforeResponsible, "Actualiza el evento ${input.title} desde $source.")
            }
            created = false
        }

        row.payments.forEach { payment ->
            val paymentKey = payment.key.trim()
            val amount = EventosRules.money(payment.amount)
            if (paymentKey.isEmpty() || paymentKey.length > MaxKey || amount.signum() <= 0 || !EventosRules.validMoney(amount)) return@forEach
            val paymentId = UUID.randomUUID()
            val paymentNote = clip(payment.note.trim(), EventosRules.MaxAbonoNote)
            val inserted = tenant.exec(
                """
                INSERT INTO eventos_payments (id, event_id, paid_on, amount, method, note, import_key, recorded_by)
                VALUES (?, ?, ?, ?, '', ?, ?, ?)
                ON CONFLICT (import_key) WHERE import_key IS NOT NULL DO NOTHING
                """.trimIndent(),
                listOf(paymentId, eventId, payment.paidOn, amount, paymentNote, paymentKey, clip(author.ifBlank { ImportAuthor }, 160)),
            )
            // Un abono ya importado (la clave existe) no se vuelve a escribir: solo el nuevo queda en el registro.
            if (inserted == 1) EventosActivity.paymentCreated(tenant, activity, paymentId, input.title, payment.paidOn, amount, "", paymentNote)
        }

        return Applied(if (created) ImportOutcome.Created(eventId) else ImportOutcome.Updated(eventId), eventId, customerId, createdCustomer)
    }
}
