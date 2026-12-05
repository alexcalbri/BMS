package com.ideasdeveloper.bms.modules.crm.people

import com.ideasdeveloper.bms.modules.crm.CrmInbox
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.server.i18n.tr
import java.sql.Connection
import java.text.Normalizer
import java.util.UUID

/**
 * The generic address of a lead that has no email ("fp1@verifyemail.com"): a placeholder so every lead has one, never a mailbox. Nothing is ever
 * sent to it ([CrmContacts.sendable]), it does not count to find duplicate customers, and the customer is marked "correo por verificar" (Clientes
 * V012) until a real address replaces it. The only generator is [ensure].
 */
object CrmGenericEmail {
    const val Domain = "verifyemail.com"
    private const val Fallback = "lead"
    private const val MaxInitials = 6
    private const val MaxTries = 50

    /** SQL condition (over [column], an email column) that leaves generic addresses out: for every search of a customer by email. */
    fun notGenericSql(column: String): String = "lower($column) NOT LIKE '%@$Domain'"

    fun isGeneric(email: String): Boolean = email.trim().lowercase().endsWith("@$Domain")

    /** What an email of an entry counts as for duplicates and searches: a generic address is the same as none. */
    fun real(email: String): String = email.trim().takeUnless { isGeneric(it) }.orEmpty()

    /**
     * The initial of each part of [name] ("Francisco Perez" -> "fp"), without accents, in lowercase, at most six; the parts that start with a digit are
     * skipped. [Fallback] when there is no letter, no name or it is the placeholder a channel gives a person without a name.
     */
    fun prefix(name: String): String {
        if (isChannelPlaceholder(name)) return Fallback
        val plain = Normalizer.normalize(name, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase()
        val initials = plain.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() && it[0] in 'a'..'z' }.map { it[0] }.take(MaxInitials)
        return if (initials.isEmpty()) Fallback else initials.joinToString("")
    }

    // "Contacto de Messenger 123456": the name CrmInbox gives a person that arrived without one.
    private fun isChannelPlaceholder(name: String): Boolean {
        val text = name.trim()
        if (!text.startsWith("Contacto de ")) return false
        val rest = text.removePrefix("Contacto de ")
        return CrmInbox.channelLabels.values.any { label -> rest.startsWith("$label ") && rest.removePrefix("$label ").let { it.isNotEmpty() && ' ' !in it } }
    }

    /**
     * Reserves and returns the next address of the prefix of [name] in this company ("fp1@verifyemail.com", then "fp2@..."). The counter row stays
     * locked until the caller's transaction ends, so simultaneous reservations of the same prefix wait for each other and never repeat a number; a number
     * already used by a customer (an import) is skipped.
     */
    fun next(tenant: Connection, name: String): String {
        val prefix = prefix(name)
        repeat(MaxTries) {
            val number = tenant.prepareStatement(
                "INSERT INTO crm_generic_email_counters (prefix, last_value) VALUES (?, 1) " +
                    "ON CONFLICT (prefix) DO UPDATE SET last_value = crm_generic_email_counters.last_value + 1 RETURNING last_value",
            ).use { upsert ->
                upsert.setString(1, prefix)
                upsert.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
            }
            val email = "$prefix$number@$Domain"
            if (!taken(tenant, email)) return email
        }
        throw CrmValidationException("email", tr("No se pudo crear un correo generico: usa un correo real."))
    }

    /** [email] trimmed, or a new generic address for [name] when it is empty. */
    fun ensure(tenant: Connection, name: String, email: String): String = email.trim().ifEmpty { next(tenant, name) }

    private fun taken(tenant: Connection, email: String): Boolean =
        tenant.prepareStatement("SELECT 1 FROM customers WHERE lower(primary_email) = lower(?) LIMIT 1").use { query ->
            query.setString(1, email)
            query.executeQuery().use { it.next() }
        }

    /**
     * Marks the customer's email "por verificar" (Clientes V012, email_status) when it is generic. Without the column (Clientes older than V012) nothing is
     * marked; the address is still recognised by its domain.
     */
    fun markUnverified(tenant: Connection, customerId: UUID) {
        if (!supportsEmailStatus(tenant)) return
        tenant.prepareStatement(
            "UPDATE customers SET email_status = 'unverified' WHERE id = ? AND email_status IS NULL AND lower(primary_email) LIKE '%@$Domain'",
        ).use { update ->
            update.setObject(1, customerId)
            update.executeUpdate()
        }
    }

    /** Whether Clientes has the email state columns (V012); the same check as the Hotspot's. */
    fun supportsEmailStatus(tenant: Connection): Boolean = tenant.prepareStatement(
        "SELECT 1 FROM information_schema.columns WHERE table_schema = current_schema() AND table_name = 'customers' AND column_name = 'email_status'",
    ).use { query -> query.executeQuery().use { it.next() } }
}
