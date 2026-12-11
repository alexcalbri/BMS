package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.modules.crm.people.CrmGenericEmail
import com.ideasdeveloper.bms.modules.crm.providers.CrmEncuentra24Ads
import com.ideasdeveloper.bms.modules.crm.providers.CrmProviderGuard
import com.ideasdeveloper.bms.modules.crm.providers.CrmLegacyIds
import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.activity.ActivityChanges
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.CustomerSql
import com.ideasdeveloper.bms.server.outbound.OutboundOrigin
import com.ideasdeveloper.bms.server.mail.MailException
import com.ideasdeveloper.bms.server.mail.MailSender
import com.ideasdeveloper.bms.server.mail.SmtpSettings
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.automation.CrmAutomationEvents
import com.ideasdeveloper.bms.modules.crm.customers.CrmCustomerEvents
import com.ideasdeveloper.bms.modules.crm.customers.CrmLeadEvents
import com.ideasdeveloper.bms.modules.crm.mail.CrmSpam
import com.ideasdeveloper.bms.modules.crm.people.CrmContacts
import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmEmail
import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.api.CrmInbound
import com.ideasdeveloper.bms.modules.crm.api.CrmIntakeResult
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmLeadAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmStage
import com.ideasdeveloper.bms.modules.crm.api.StageKind
import com.ideasdeveloper.bms.modules.crm.api.CrmChannel
import com.ideasdeveloper.bms.modules.crm.api.CrmChannelContext
import com.ideasdeveloper.bms.modules.crm.api.CrmChannelException
import com.ideasdeveloper.bms.modules.crm.leads.CrmAuditRules
import com.ideasdeveloper.bms.server.i18n.TextOriginal
import com.ideasdeveloper.bms.server.i18n.TextOriginals

data class CrmMessage(
    val id: UUID,
    val direction: String,
    val channel: String,
    val subject: String,
    val body: String,
    val status: String,
    val error: String,
    val author: String,
    val createdAt: Instant,
    // `text_original` of a message that came in, by field ("body"); empty for the rest and for what was never evaluated.
    val entries: Map<String, TextOriginal> = emptyMap(),
)

/** Turns inbound contacts into leads and keeps the conversation of each lead. */
object CrmInbox {
    // Los canales de siempre de las extensiones (CrmLegacyIds.storedChannelLabels) van entre el correo y la importacion.
    val channelLabels: Map<String, String> = linkedMapOf("form" to msg("Formulario"), "email" to msg("Correo")).apply {
        putAll(CrmLegacyIds.storedChannelLabels)
        put("import", msg("Importacion"))
    }

    /** The name stored with the lead (activity, source): always Spanish. */
    fun label(channel: String) = channelLabels[channel] ?: channel

    /** Who the activity log shows for what a channel brings in: the integration ("Sitio web", "WhatsApp"...). */
    fun inboundActor(channel: String): ActivityActor = ActivityActor.integration(if (channel == "form") "Sitio web" else label(channel))

    /** The name of the channel in the language of who reads it. */
    fun shownLabel(channel: String) = channelLabels[channel]?.let { tr(it) } ?: channel

    /**
     * Finds the person by channel identity, email or phone (in that order) and adds the message to
     * their open lead, creating the customer and the lead when needed. A lead whose email and phone
     * belong to different customers is linked by email and flagged for review, never merged.
     */
    fun receive(tenant: Connection, inbound: CrmInbound, actor: ActivityActor? = null, onNewLead: (UUID) -> Unit = {}): CrmIntakeResult {
        val activity = actor ?: inboundActor(inbound.channel)
        val email = CrmContacts.fixEmail(inbound.email).takeIf { CrmContacts.isEmail(it) }.orEmpty()
        val phone = CrmContacts.normalizePhone(inbound.phone)
        val identity = inbound.identity?.trim()?.takeIf { it.isNotEmpty() }
        if (email.isEmpty() && phone.isEmpty() && identity == null) return CrmIntakeResult.Ignored("Sin correo, telefono ni identificador.")
        if (inbound.messageId != null && messageExists(tenant, inbound.channel, inbound.messageId)) return CrmIntakeResult.Duplicate

        val byIdentity = identity?.let { customerByIdentity(tenant, inbound.channel, it) }
        val byEmail = email.takeIf { it.isNotEmpty() }?.let { customerByEmail(tenant, it) }
        val byPhone = phone.takeIf { it.isNotEmpty() }?.let { customerByIdentity(tenant, "phone", it) ?: customerByPhone(tenant, it) }
        val customerId = byIdentity ?: byEmail ?: byPhone
        val review = if (byEmail != null && byPhone != null && byEmail != byPhone) {
            "El telefono $phone pertenece a otro cliente; revisa si es la misma persona."
        } else ""
        val openLead = customerId?.let { openLead(tenant, it) }

        val spam = CrmSpam.load(tenant)
        if (inbound.channel in spam.channels && !(spam.skipKnownLeads && openLead != null)) {
            CrmSpam.check(spam, listOf(inbound.name, inbound.subject, inbound.message).joinToString("\n"), email)?.let { reason ->
                CrmSpam.log(tenant, inbound.channel, email.ifEmpty { phone.ifEmpty { identity.orEmpty() } }, reason, inbound.message)
                return CrmIntakeResult.Blocked(reason)
            }
        }

        return transaction(tenant) {
            val customer = customerId ?: createCustomer(tenant, inbound.name, email, phone, identity, inbound.channel, activity)
            if (customerId != null) fillMissingContact(tenant, customer, email, phone, activity)
            identity?.let { addIdentity(tenant, customer, inbound.channel, it) }
            if (phone.isNotEmpty()) addIdentity(tenant, customer, "phone", phone)
            val (leadId, created) = if (openLead != null) {
                if (review.isNotEmpty()) setReview(tenant, openLead, review, activity)
                openLead to false
            } else {
                createLead(tenant, customer, inbound, review, activity) to true
            }
            if (inbound.message.isNotBlank()) {
                addMessage(tenant, leadId, "in", inbound.channel, inbound.subject, inbound.message, inbound.messageId, "received", "", null, inbound.name, activity, inbound.sentAt)
            }
            // A provider reads the message of the lead (the listing button of a listing portal adds its link: the listing joins the lead).
            // A provider that fails is left out (what it wrote is undone with its own SAVEPOINT, so an SQL error of the extension
            // does not abort the transaction); the lead and its message are saved anyway.
            CrmModuleExtensions.leadProviders().forEach { provider -> CrmProviderGuard.attemptIn(tenant, provider.extensionId, "onInbound") { provider.onInbound(tenant, leadId, inbound) } }
            if (created) CrmIntakeResult.Created(leadId) else CrmIntakeResult.Updated(leadId)
        }.also { result ->
            if (result is CrmIntakeResult.Created) {
                onNewLead(result.leadId)
                // The lead is saved: its "lead creado" automations run (best effort, before the ones of its first message).
                CrmAutomationEvents.leadCreated(tenant, result.leadId)
                // And the notice to the external services (best effort).
                CrmOutbound.created(tenant, result.leadId, OutboundOrigin.Channel)
            }
            // Single entry of every channel: the message notice and the automations hook run here, once per stored message.
            val leadId = (result as? CrmIntakeResult.Created)?.leadId ?: (result as? CrmIntakeResult.Updated)?.leadId
            if (leadId != null && inbound.message.isNotBlank()) {
                runCatching { CrmLeadEvents.messageReceived(tenant, leadId, inbound.message, inbound.channel) }
            }
        }
    }

    private fun createLead(tenant: Connection, customer: UUID, inbound: CrmInbound, review: String, activity: ActivityActor): UUID {
        val stage = CrmRepository.stages(tenant).firstOrNull { it.kind == StageKind.Open } ?: CrmRepository.stages(tenant).first()
        val interest = inbound.interestName?.takeIf { CrmRepository.interestsEnabled(tenant) }?.let { name ->
            CrmRepository.interests(tenant).firstOrNull { it.name.equals(name, ignoreCase = true) }?.id
        }
        val source = leadSource(inbound)
        val id = UUID.randomUUID()
        tenant.prepareStatement(
            """
            INSERT INTO crm_leads (id, customer_id, stage_id, interest_id, source, language, message, details, suggested_owner_user_id, review_reason)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { insert ->
            insert.setObject(1, id)
            insert.setObject(2, customer)
            insert.setObject(3, stage.id)
            insert.setObject(4, interest)
            insert.setString(5, source)
            insert.setString(6, inbound.language.take(40))
            insert.setString(7, inbound.message.take(5000))
            insert.setString(8, inbound.details.take(5000))
            insert.setObject(9, inbound.suggestedOwnerUserId)
            insert.setString(10, review)
            insert.executeUpdate()
        }
        val name = customerName(tenant, customer)
        CrmRepository.addActivity(
            tenant, id, "created", "Lead creado en ${stage.name}. Origen: $source.", CrmActor(null, label(inbound.channel), activity), toStage = stage.id,
            audit = CrmLeadAudit.Row(
                ActivityActions.Created, "Creo el lead $name desde ${label(inbound.channel)}.",
                CrmAuditRules.leadCreated(
                    mapOf(
                        "name" to name, "stage" to stage.name, "source" to source, "language" to inbound.language.take(40),
                        "message" to inbound.message, "details" to inbound.details, "interest" to interest?.let { id -> CrmRepository.interests(tenant).firstOrNull { it.id == id }?.name },
                    ),
                    CrmAudit.LeadLabels,
                ),
                label = name,
            ),
        )
        return id
    }

    /** Origin of a new lead; one that writes with the link of a listing portal ad comes from that portal. */
    fun leadSource(inbound: CrmInbound): String {
        val source = inbound.source.ifBlank { label(inbound.channel) }
        return CrmEncuentra24Ads.leadSource(inbound.channel, source, inbound.message).take(120)
    }

    private fun customerName(tenant: Connection, customer: UUID): String =
        tenant.prepareStatement("SELECT display_name FROM customers WHERE id = ?").use { query ->
            query.setObject(1, customer)
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1).orEmpty() else "" }
        }

    // Name of a customer that arrived without one, e.g. "Contacto de Messenger 123456".
    fun placeholderName(channel: String, identity: String) = "Contacto de ${label(channel)} ${identity.takeLast(6)}"

    /** Whether the person of that channel identity is new or still has the placeholder name. */
    fun needsName(tenant: Connection, channel: String, identity: String): Boolean =
        tenant.prepareStatement(
            "SELECT c.display_name FROM crm_identities i JOIN customers c ON c.id = i.customer_id WHERE i.channel = ? AND i.external_id = ? AND ${CustomerSql.visible("c")}"
        ).use { query ->
            query.setString(1, channel)
            query.setString(2, identity)
            query.executeQuery().use { rows -> !rows.next() || rows.getString(1) == placeholderName(channel, identity) }
        }

    /** Gives its name to the customer of that identity when it still has the placeholder; never replaces a name. */
    fun fillName(tenant: Connection, channel: String, identity: String, name: String, actor: ActivityActor = inboundActor(channel)): Boolean {
        val clean = name.trim().take(200).ifEmpty { return false }
        val placeholder = placeholderName(channel, identity)
        val changed = CrmAudit.atomically(tenant) { tenant.prepareStatement(
            """
            UPDATE customers SET display_name = ?, updated_at = CURRENT_TIMESTAMP
            WHERE display_name = ? AND id IN (SELECT customer_id FROM crm_identities WHERE channel = ? AND external_id = ?)
            RETURNING id
            """.trimIndent()
        ).use { update ->
            update.setString(1, clean)
            update.setString(2, placeholderName(channel, identity))
            update.setString(3, channel)
            update.setString(4, identity)
            update.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getObject(1, UUID::class.java)) } }
        }.also { ids ->
            ids.forEach { id ->
                CrmAuditRules.customer(
                    tenant, actor, id, clean, ActivityActions.Updated, "Dio nombre al cliente $clean desde ${label(channel)}.",
                    listOf(ActivityChange.of("name", "Nombre", placeholder, clean)),
                )
            }
        } }
        changed.forEach { CrmCustomerEvents.changed(tenant, it) }
        return changed.isNotEmpty()
    }

    /** Identities of a channel whose customer still has the placeholder name. */
    fun unnamedIdentities(tenant: Connection, channel: String, limit: Int): List<String> = tenant.prepareStatement(
        """
        SELECT i.external_id FROM crm_identities i JOIN customers c ON c.id = i.customer_id
        WHERE i.channel = ? AND c.status <> 'archived' AND ${CustomerSql.visible("c")} AND c.display_name = 'Contacto de ' || ? || ' ' || right(i.external_id, 6)
        ORDER BY i.created_at DESC LIMIT ?
        """.trimIndent()
    ).use { query ->
        query.setString(1, channel)
        query.setString(2, label(channel))
        query.setInt(3, limit)
        query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
    }

    private fun createCustomer(tenant: Connection, name: String, email: String, phone: String, identity: String?, channel: String, actor: ActivityActor): UUID {
        val id = UUID.randomUUID()
        val display = name.trim().ifEmpty { phone.ifEmpty { email.ifEmpty { placeholderName(channel, identity.orEmpty()) } } }.take(200)
        // A person from an integration who brought no email gets a generic one ("fp1@verifyemail.com"): never written to, marked "por verificar".
        val email = CrmGenericEmail.ensure(tenant, name.trim().ifEmpty { placeholderName(channel, identity.orEmpty()) }, email)
        tenant.prepareStatement(
            "INSERT INTO customers (id, display_name, primary_email, primary_phone, status, customer_type) VALUES (?, ?, ?, ?, 'prospect', 'crm')"
        ).use { insert ->
            insert.setObject(1, id)
            insert.setString(2, display)
            insert.setString(3, email)
            insert.setString(4, phone)
            insert.executeUpdate()
        }
        CrmGenericEmail.markUnverified(tenant, id)
        CrmAuditRules.customer(
            tenant, actor, id, display, ActivityActions.Created, "Creo el cliente $display desde ${label(channel)}.",
            ActivityChanges.created(CrmAuditRules.customerValues(display, email, phone), CrmAudit.CustomerLabels),
        )
        return id
    }

    // A generic address (CrmGenericEmail) counts as no email: a real one that arrives later replaces it.
    private fun missingEmail(column: String) = "($column = '' OR lower($column) LIKE '%@${CrmGenericEmail.Domain}')"

    // Adds the email or phone a known customer did not have yet; existing values are never replaced (a generic email is not a value).
    internal fun fillMissingContact(tenant: Connection, customer: UUID, email: String, phone: String, actor: ActivityActor) {
        val before = tenant.prepareStatement("SELECT display_name, primary_email, primary_phone FROM customers WHERE id = ?").use { query ->
            query.setObject(1, customer)
            query.executeQuery().use { rows -> if (rows.next()) Triple(rows.getString(1).orEmpty(), rows.getString(2).orEmpty(), rows.getString(3).orEmpty()) else null }
        }
        tenant.prepareStatement(
            """
            UPDATE customers SET primary_email = CASE WHEN ${missingEmail("primary_email")} THEN ? ELSE primary_email END,
                primary_phone = CASE WHEN primary_phone = '' THEN ? ELSE primary_phone END
            WHERE id = ? AND (${missingEmail("primary_email")} AND ? <> '' OR primary_phone = '' AND ? <> '')
            """.trimIndent()
        ).use { update ->
            update.setString(1, email)
            update.setString(2, phone)
            update.setObject(3, customer)
            update.setString(4, email)
            update.setString(5, phone)
            if (update.executeUpdate() > 0) {
                if (before != null) {
                    val after = CrmAuditRules.customerValues(before.first, before.second.ifEmpty { email }, before.third.ifEmpty { phone })
                    ActivityChanges.diff(CrmAuditRules.customerValues(before.first, before.second, before.third), after, CrmAudit.CustomerLabels).takeIf { it.isNotEmpty() }?.let { changes ->
                        CrmAuditRules.customer(tenant, actor, customer, before.first, ActivityActions.Updated, "Completo los datos de contacto del cliente ${before.first}.", changes)
                    }
                }
                CrmCustomerEvents.changed(tenant, customer)
            }
        }
    }

    private fun customerByIdentity(tenant: Connection, channel: String, externalId: String): UUID? =
        tenant.prepareStatement("SELECT customer_id FROM crm_identities WHERE channel = ? AND external_id = ?").use { query ->
            query.setString(1, channel)
            query.setString(2, externalId)
            query.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null }
        }

    private fun customerByEmail(tenant: Connection, email: String): UUID? =
        tenant.prepareStatement("SELECT id FROM customers WHERE lower(primary_email) = lower(?) AND ${CrmGenericEmail.notGenericSql("primary_email")} AND status <> 'archived' AND ${CustomerSql.Visible} ORDER BY created_at LIMIT 1").use { query ->
            query.setString(1, email)
            query.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null }
        }

    private fun customerByPhone(tenant: Connection, phone: String): UUID? =
        tenant.prepareStatement("SELECT id FROM customers WHERE primary_phone = ? AND status <> 'archived' AND ${CustomerSql.Visible} ORDER BY created_at LIMIT 1").use { query ->
            query.setString(1, phone)
            query.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null }
        }

    fun addIdentity(tenant: Connection, customer: UUID, channel: String, externalId: String) {
        tenant.prepareStatement(
            "INSERT INTO crm_identities (id, customer_id, channel, external_id) VALUES (?, ?, ?, ?) ON CONFLICT (channel, external_id) DO NOTHING"
        ).use { insert ->
            insert.setObject(1, UUID.randomUUID())
            insert.setObject(2, customer)
            insert.setString(3, channel)
            insert.setString(4, externalId.take(200))
            insert.executeUpdate()
        }
    }

    // Identity of a lead's customer on a channel (e.g. its Messenger PSID), for replying there.
    fun identity(tenant: Connection, customer: UUID, channel: String): String? =
        tenant.prepareStatement("SELECT external_id FROM crm_identities WHERE customer_id = ? AND channel = ? ORDER BY created_at DESC LIMIT 1").use { query ->
            query.setObject(1, customer)
            query.setString(2, channel)
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }

    private fun openLead(tenant: Connection, customer: UUID): UUID? =
        tenant.prepareStatement("SELECT id FROM crm_leads WHERE customer_id = ? AND closed_at IS NULL ORDER BY updated_at DESC LIMIT 1").use { query ->
            query.setObject(1, customer)
            query.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null }
        }

    private fun setReview(tenant: Connection, lead: UUID, reason: String, actor: ActivityActor) {
        val changed = tenant.prepareStatement("UPDATE crm_leads SET review_reason = ? WHERE id = ? AND review_reason = ''").use {
            it.setString(1, reason)
            it.setObject(2, lead)
            it.executeUpdate()
        }
        if (changed > 0) CrmAudit.lead(tenant, actor, lead, null, ActivityActions.Updated, { "Marco el lead $it para revision." }, listOf(ActivityChange("review", "Revision pendiente", null, reason)))
    }

    private fun messageExists(tenant: Connection, channel: String, externalId: String): Boolean =
        tenant.prepareStatement("SELECT 1 FROM crm_messages WHERE channel = ? AND external_id = ?").use { query ->
            query.setString(1, channel)
            query.setString(2, externalId)
            query.executeQuery().use { it.next() }
        }

    private val ReplyPrefix = Regex("^\\s*(re|rv|fwd?|fw|rf)(\\[\\d+])?\\s*:", RegexOption.IGNORE_CASE)

    /**
     * The subject as the activity log may keep it: only what staff chose (a template) or typed for a new conversation.
     * A reply's subject comes from the customer ("Re: ...", or the very subject of a message in the thread), so only its length is kept.
     */
    private fun loggedSubject(tenant: Connection, leadId: UUID, subject: String, fromTemplate: Boolean): String {
        if (fromTemplate) return subject
        val trimmed = subject.trim()
        val fromThread = ReplyPrefix.containsMatchIn(trimmed) || tenant.prepareStatement(
            "SELECT 1 FROM crm_messages WHERE lead_id = ? AND direction = 'in' AND LOWER(TRIM(subject)) = LOWER(?) LIMIT 1"
        ).use { query ->
            query.setObject(1, leadId)
            query.setString(2, trimmed)
            query.executeQuery().use { it.next() }
        }
        return if (fromThread) "Asunto (${trimmed.length} caracteres)" else subject
    }

    fun addMessage(
        tenant: Connection,
        leadId: UUID,
        direction: String,
        channel: String,
        subject: String,
        body: String,
        externalId: String?,
        status: String,
        error: String,
        userId: UUID?,
        author: String,
        actor: ActivityActor,
        at: Instant? = null,
        // The template of an email sent from a template and its recipient: only for the activity log.
        template: String? = null,
        to: String? = null,
    ) {
        val messageId = UUID.randomUUID()
        val stored = tenant.prepareStatement(
            """
            INSERT INTO crm_messages (id, lead_id, direction, channel, subject, body, external_id, status, error, user_id, author, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, COALESCE(?, CURRENT_TIMESTAMP))
            ON CONFLICT (channel, external_id) DO NOTHING
            """.trimIndent()
        ).use { insert ->
            insert.setObject(1, messageId)
            insert.setObject(2, leadId)
            insert.setString(3, direction)
            insert.setString(4, channel)
            insert.setString(5, subject.take(300))
            insert.setString(6, body.take(20000))
            insert.setString(7, externalId)
            insert.setString(8, status)
            insert.setString(9, error.take(1000))
            insert.setObject(10, userId)
            insert.setString(11, author.take(200))
            insert.setTimestamp(12, at?.let { Timestamp.from(it) })
            insert.executeUpdate()
        }
        tenant.prepareStatement("UPDATE crm_leads SET updated_at = CURRENT_TIMESTAMP WHERE id = ?").use { it.setObject(1, leadId); it.executeUpdate() }
        // The conversation itself stays in crm_messages: the log says who wrote or received what and through which channel, never the text.
        if (stored > 0) {
            val lead = CrmAudit.leadLabel(tenant, leadId)
            val via = label(channel)
            val changes = listOfNotNull(
                ActivityChange("channel", "Canal", null, via),
                template?.let { ActivityChange("template", "Plantilla", null, it) },
                to?.takeIf { it.isNotBlank() }?.let { ActivityChange("to", "Destinatario", null, it) },
                subject.takeIf { it.isNotBlank() && direction != "in" }?.let { ActivityChange("subject", "Asunto", null, loggedSubject(tenant, leadId, subject, template != null)) },
                ActivityChange("status", "Estado", null, status),
                error.takeIf { it.isNotBlank() }?.let { ActivityChange("error", "Error", null, it) },
            )
            val summary = when {
                direction == "in" -> "Recibio un mensaje por $via del lead $lead."
                template != null -> "Envio la plantilla $template a ${to ?: lead}."
                status == "failed" -> "No pudo enviar un mensaje por $via al lead $lead."
                else -> "Envio un mensaje por $via al lead $lead."
            }
            CrmAudit.record(tenant, actor, CrmAudit.Message, messageId.toString(), lead, ActivityActions.Created, summary, changes)
        }
    }

    fun messages(tenant: Connection, leadId: UUID, limit: Int): List<CrmMessage> = tenant.prepareStatement(
        "SELECT id, direction, channel, subject, body, status, error, author, created_at, CASE WHEN direction = 'in' THEN text_original::text END FROM crm_messages WHERE lead_id = ? ORDER BY created_at DESC LIMIT ?"
    ).use { query ->
        query.setObject(1, leadId)
        query.setInt(2, limit)
        query.executeQuery().use { rows ->
            buildList {
                while (rows.next()) add(
                    CrmMessage(
                        rows.getObject(1, UUID::class.java), rows.getString(2), rows.getString(3), rows.getString(4), rows.getString(5), rows.getString(6), rows.getString(7), rows.getString(8),
                        rows.getTimestamp(9).toInstant(), rows.getString(10)?.let { TextOriginals.decode(it) }.orEmpty(),
                    )
                )
            }
        }
    }

    /** Values of the template placeholders for a lead. */
    fun templateValues(tenant: Connection, lead: CrmLead, names: CrmNames, stages: List<CrmStage>, extra: Map<String, String> = emptyMap()): Map<String, String> {
        val code = tenant.prepareStatement("SELECT customer_code FROM customers WHERE id = ?").use { query ->
            query.setObject(1, lead.customerId)
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1).orEmpty() else "" }
        }
        return mapOf(
            "nombre" to lead.name,
            "correo" to lead.email,
            "telefono" to lead.phone,
            "codigo_cliente" to code,
            // Every assigned user, separated by comma ("" without any).
            "responsable" to CrmAssignees.names(names, lead.ownerUserIds),
            "etapa" to stages.firstOrNull { it.id == lead.stageId }?.name.orEmpty(),
            "interes" to if (lead.interestId == null) "" else names.interest(lead.interestId),
            "checkin" to lead.targetStart?.toString().orEmpty(),
            "checkout" to lead.targetEnd?.toString().orEmpty(),
            "valor" to lead.estimatedValue?.toPlainString().orEmpty(),
        ) + extra
    }

    private fun <T> transaction(tenant: Connection, block: () -> T): T {
        val previous = tenant.autoCommit
        tenant.autoCommit = false
        try {
            return block().also { tenant.commit() }
        } catch (failure: Exception) {
            tenant.rollback()
            throw failure
        } finally {
            tenant.autoCommit = previous
        }
    }
}

object CrmEmailChannel : CrmChannel {
    override val id = "email"
    override val label = "Correo"

    override fun unavailable(context: CrmChannelContext, lead: CrmLead): String? = when {
        lead.email.isBlank() -> tr("El lead no tiene correo.")
        CrmGenericEmail.isGeneric(lead.email) -> tr("Correo por verificar: escribe el correo real.")
        CrmMail.smtp(context.tenant, context.serverMail) == null -> tr("Configura el correo de la empresa (SMTP).")
        else -> null
    }

    override fun send(context: CrmChannelContext, lead: CrmLead, email: CrmEmail): String? = send(context, lead, email, null)

    /** Como [send]; [replyTo] (quien responde) solo se usa si sale por el rele del servidor, donde el remitente es `no-reply@`. */
    internal fun send(context: CrmChannelContext, lead: CrmLead, email: CrmEmail, replyTo: String?): String? {
        if (CrmGenericEmail.isGeneric(lead.email)) throw CrmChannelException(tr("Correo por verificar: escribe el correo real."))
        val smtp = CrmMail.smtp(context.tenant, context.serverMail) ?: throw CrmChannelException(tr("Configura el correo de la empresa (SMTP)."))
        if (email.subject.isBlank()) throw CrmChannelException(tr("Escribe el asunto del correo."))
        try {
            MailSender.sendHtml(smtp, lead.email, email.subject, email.html, email.text, replyTo = replyTo.takeIf { smtp.localRelay })
        } catch (failure: MailException) {
            // El mensaje de MailException ya es generico; el detalle tecnico queda en la causa.
            org.slf4j.LoggerFactory.getLogger(CrmEmailChannel::class.java).warn("CRM: no se pudo enviar el correo: {}", failure.cause?.message ?: failure.message)
            throw CrmChannelException(failure.message ?: tr("No se pudo enviar el correo."))
        }
        return null
    }
}

/** Envia por [channel]; el canal de correo recibe ademas el correo de quien responde para el Reply-To (los demas canales, igual que antes). */
internal fun CrmChannel.sendFrom(context: CrmChannelContext, lead: CrmLead, email: CrmEmail, actor: CrmActor?): String? =
    if (this is CrmEmailChannel) send(context, lead, email, CrmMail.replyTo(context.tenant, actor?.userId)) else send(context, lead, email)

object CrmChannels {
    // Channels in the order offered to users: the email one and then the ones the extensions bring (CrmChannelProvider).
    val all: List<CrmChannel>
        get() = listOf<CrmChannel>(CrmEmailChannel) + CrmModuleExtensions.channelProviders().flatMap { provider ->
            CrmProviderGuard.call(provider.extensionId, "channels", emptyList()) { provider.channels }
        }

    fun find(id: String) = all.firstOrNull { it.id == id }
}
