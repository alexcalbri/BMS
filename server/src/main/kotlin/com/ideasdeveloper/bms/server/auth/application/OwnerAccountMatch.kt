package com.ideasdeveloper.bms.server.auth.application

import com.ideasdeveloper.bms.server.auth.domain.ApplicationUser
import java.security.MessageDigest
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

/**
 * Whether the business owners of two companies of one owner group are the same account, the rule of the
 * business owner's own switch (CompanySwitcher.switchCompany without the server switcher): the same user
 * and the same password. The email is not compared (each company may have its own).
 *
 * The user is compared exactly as the sign-in finds it (postgres_role, an exact match). Owners sign in with
 * their PostgreSQL role, and a role has ONE stored password (pg_authid), so the same user is already the same
 * role password. What else can make the password differ is an application password of the owner in one
 * company (application_user_credentials, copied as is when a company is duplicated): the stored fingerprint
 * (salt, hash, iterations) must be identical in both, or absent in both. Compared in constant time; never logged.
 */
internal object OwnerAccountMatch {
    /** The stored application password fingerprint of [userId] in [connection]'s company, or null when it has none. */
    fun fingerprint(connection: Connection, userId: UUID): ByteArray? =
        connection.prepareStatement("SELECT password_salt, password_hash, iterations FROM application_user_credentials WHERE user_id = ?").use { query ->
            query.setObject(1, userId)
            query.executeQuery().use { rows ->
                if (!rows.next()) null else "${rows.getString(1)}\n${rows.getString(2)}\n${rows.getInt(3)}".toByteArray(Charsets.UTF_8)
            }
        }

    fun fingerprint(source: DataSource, user: ApplicationUser): ByteArray? =
        source.connection.use { fingerprint(it, UUID.fromString(user.id.toString())) }

    /** Same stored fingerprint: both absent, or both present and equal (constant time). */
    fun sameFingerprint(one: ByteArray?, other: ByteArray?): Boolean = when {
        one == null && other == null -> true
        one == null || other == null -> false
        else -> MessageDigest.isEqual(one, other)
    }

    /** The business owner of a company as the switch compares it: its user, whether active and its stored fingerprint. */
    class OwnerAccount(val role: String, val active: Boolean, val fingerprint: ByteArray?)

    /** The business owner of [connection]'s company in one query (owner, user and stored password), or null when it has none. */
    fun ownerAccount(connection: Connection): OwnerAccount? = connection.prepareStatement(
        """
        SELECT users.postgres_role, users.is_active, credentials.password_salt, credentials.password_hash, credentials.iterations
        FROM business_owner owner
        JOIN application_users users ON users.id = owner.user_id
        LEFT JOIN application_user_credentials credentials ON credentials.user_id = users.id
        LIMIT 1
        """.trimIndent()
    ).use { query ->
        query.executeQuery().use { rows ->
            if (!rows.next()) null else OwnerAccount(
                rows.getString(1), rows.getBoolean(2),
                if (rows.getString(4) == null) null else "${rows.getString(3)}\n${rows.getString(4)}\n${rows.getInt(5)}".toByteArray(Charsets.UTF_8),
            )
        }
    }

    /** Same account for the list of companies offered: the same user, both active, the same stored password. */
    fun sameAccount(origin: OwnerAccount, target: OwnerAccount): Boolean =
        origin.active && target.active && origin.role == target.role && sameFingerprint(origin.fingerprint, target.fingerprint)

    /** Same account: the same user, read as the sign-in reads it, and the same stored password. */
    fun sameAccount(origin: DataSource, originOwner: ApplicationUser, target: DataSource, targetOwner: ApplicationUser): Boolean =
        originOwner.postgresRole == targetOwner.postgresRole &&
            sameFingerprint(fingerprint(origin, originOwner), fingerprint(target, targetOwner))
}
