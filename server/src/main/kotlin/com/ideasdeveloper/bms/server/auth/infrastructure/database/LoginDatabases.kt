package com.ideasdeveloper.bms.server.auth.infrastructure.database

import com.ideasdeveloper.bms.ServerPermissionIds
import com.ideasdeveloper.bms.ServerRoles
import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.activity.CoreActivity
import com.ideasdeveloper.bms.server.activity.FailedSignIns
import com.ideasdeveloper.bms.server.admins.AuditActor
import com.ideasdeveloper.bms.server.admins.ServerAdminPasswords
import com.ideasdeveloper.bms.server.admins.ServerAdminRow
import com.ideasdeveloper.bms.server.admins.ServerAdminStore
import com.ideasdeveloper.bms.server.admins.ServerPermission
import com.ideasdeveloper.bms.server.auth.application.AccountLockout
import com.ideasdeveloper.bms.server.auth.application.reauthenticationLockout
import com.ideasdeveloper.bms.server.auth.application.CompanySwitcher
import com.ideasdeveloper.bms.server.auth.application.DatabaseLoginScope
import com.ideasdeveloper.bms.server.auth.application.SessionOpener
import com.ideasdeveloper.bms.server.company.application.ProvisioningAudit
import com.ideasdeveloper.bms.server.company.application.auditDetails
import com.ideasdeveloper.bms.server.auth.application.PasswordAttemptLimiter
import com.ideasdeveloper.bms.server.auth.application.SessionService
import com.ideasdeveloper.bms.server.auth.application.ScopedLoginService
import com.ideasdeveloper.bms.server.auth.application.UserProfileRules
import com.ideasdeveloper.bms.server.http.ClientAddresses
import com.ideasdeveloper.bms.server.auth.twofactor.CodeCheck
import com.ideasdeveloper.bms.server.auth.twofactor.EmailRecoveryCheck
import com.ideasdeveloper.bms.server.auth.twofactor.TwoFactorEmailRecovery
import com.ideasdeveloper.bms.server.auth.twofactor.TwoFactorChallenges
import com.ideasdeveloper.bms.server.auth.twofactor.TwoFactorException
import com.ideasdeveloper.bms.server.auth.twofactor.TwoFactorPolicy
import com.ideasdeveloper.bms.server.auth.twofactor.TwoFactorSignInException
import com.ideasdeveloper.bms.server.auth.twofactor.TwoFactorStore
import com.ideasdeveloper.bms.server.security.MasterKeySecretBox
import com.ideasdeveloper.bms.server.security.SecretBox
import com.ideasdeveloper.bms.server.auth.domain.ApplicationUser
import com.ideasdeveloper.bms.server.auth.domain.LoginCredentials
import com.ideasdeveloper.bms.server.auth.domain.LoginScope
import com.ideasdeveloper.bms.server.auth.domain.LoginSuccessResponse
import com.ideasdeveloper.bms.server.auth.domain.SwitchTarget
import com.ideasdeveloper.bms.server.auth.domain.SwitchTargetsResponse
import com.ideasdeveloper.bms.server.auth.infrastructure.security.PostgresCredentialVerifier
import com.ideasdeveloper.bms.server.auth.infrastructure.security.SessionTokenGenerator
import com.ideasdeveloper.bms.server.i18n.I18n
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.i18n.SessionLanguages
import com.ideasdeveloper.bms.server.i18n.companyLanguage
import com.ideasdeveloper.bms.server.i18n.userLanguage
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.jdbc.Database
import javax.sql.DataSource

class LoginDatabases(
    internal val central: DataSource,
    centralDatabase: Database,
    centralUrl: String,
    tenantConfiguration: String,
    private val runtimeUser: String,
    private val runtimePassword: String,
    private val tenantJdbcUrlPrefix: String,
    internal val lifetimeSeconds: Long,
    // Failed server sign-ins per login (owner and administrators), in memory; see authenticateOnServer.
    internal val serverLoginAttempts: PasswordAttemptLimiter = PasswordAttemptLimiter(maxFailures = ServerLoginMaxFailures, window = ServerLoginWindow),
    // Failures per login across all addresses: never refuses, only slows (see authenticateOnServer).
    internal val serverLoginGlobalAttempts: PasswordAttemptLimiter = PasswordAttemptLimiter(maxFailures = ServerLoginGlobalMaxFailures, window = ServerLoginWindow),
    // Company sign-ins (SECURITY_FIXES.md B1): the same two counters, per company and login.
    internal val companyLoginAttempts: PasswordAttemptLimiter = PasswordAttemptLimiter(maxFailures = ServerLoginMaxFailures, window = ServerLoginWindow),
    internal val companyLoginGlobalAttempts: PasswordAttemptLimiter = PasswordAttemptLimiter(maxFailures = ServerLoginGlobalMaxFailures, window = ServerLoginWindow),
    // Seals the TOTP secrets of two-step verification (BMS_MASTER_KEY, TWO_FACTOR.md).
    private val secrets: SecretBox = MasterKeySecretBox(null),
    // Failures of logins that do not exist (server and companies), for the same delay as the two global counters, so
    // the delay never tells whether a login exists (SECURITY_FIXES.md F4); apart, so made-up logins never push out real ones.
    // Full (a flood of made-up logins), the rest are counted in shared buckets instead of being dropped (S-B3).
    internal val unknownLoginAttempts: PasswordAttemptLimiter = PasswordAttemptLimiter(maxFailures = ServerLoginGlobalMaxFailures, window = ServerLoginWindow, overflowBuckets = UnknownLoginBuckets),
    // A company account locked after many failures from any address (SECURITY_FIXES.md F5).
    internal val companyAccountLock: AccountLockout = AccountLockout(),
    // Failed re-authentications of sensitive changes per account, fed only by its own sessions (verifyPassword).
    internal val reauthenticationLock: AccountLockout = reauthenticationLockout(),
) : AutoCloseable {
    /** The central database (server users, companies, settings). */
    val centralSource: DataSource get() = central

    /** Whether secrets can be sealed (BMS_MASTER_KEY set): needed to enrol in two-step verification. */
    val secretsAvailable: Boolean get() = secrets.available

    private val configurations = Json.decodeFromString<List<TenantDatabaseConfig>>(tenantConfiguration)
        .also { entries -> require(entries.map { it.databaseName }.distinct().size == entries.size) }
        .associateBy { it.databaseName }
        .toMutableMap()
    private val pools = mutableMapOf<String, HikariDataSource>()
    private val scopes = mutableMapOf<String, DatabaseLoginScope>()
    // The same, for the work of a read-only observation: pools whose connections the database itself refuses to write with.
    private val readOnlyPools = mutableMapOf<String, HikariDataSource>()
    private val readOnlyScopes = mutableMapOf<String, DatabaseLoginScope>()
    private val tenantDatabaseNamePattern = Regex("[a-z][a-z0-9_]{0,62}")

    internal val tokens = SessionTokenGenerator()
    // Throttle keys use the client's address group (an IPv6 /64 counts as one client, ClientAddresses).
    internal fun serverLoginKey(login: String, client: String) = "server-login/" + login.trim().lowercase() + "/" + ClientAddresses.group(client)
    internal fun serverLoginGlobalKey(login: String) = "server-login-global/" + login.trim().lowercase()
    internal fun companyLoginKey(company: String, login: String, client: String) = "company-login/$company/" + login.trim().lowercase() + "/" + ClientAddresses.group(client)
    internal fun companyLoginGlobalKey(company: String, login: String) = "company-login-global/$company/" + login.trim().lowercase()

    internal val companySwitcher = CompanySwitcher(this)
    // Read-only observations ("ver como otro usuario"); what a closed or revoked session opened ends with it.
    internal val viewAs: com.ideasdeveloper.bms.server.viewas.ViewAsService by lazy { com.ideasdeveloper.bms.server.viewas.ViewAsService(this) }

    /** Two-step verification rows of every database (control V017 / tenant V012). */
    val twoFactor = TwoFactorStore(secrets)
    internal val challenges = TwoFactorChallenges()
    internal val logger = org.slf4j.LoggerFactory.getLogger(LoginDatabases::class.java)

    /**
     * Fixed delay to apply (non-blocking, by the route) before verifying a server sign-in whose login
     * is under a distributed guessing attack; 0 otherwise. The attempt is still verified afterwards.
     */
    fun serverLoginDelayMillis(credentials: LoginCredentials): Long {
        val code = credentials.companyCode
        val key = if (code == null) serverLoginGlobalKey(credentials.username) else companyLoginGlobalKey(code, credentials.username)
        // A login that exists and one that does not are delayed alike (F4).
        val blocked = (if (code == null) serverLoginGlobalAttempts else companyLoginGlobalAttempts).isBlocked(key) || unknownLoginAttempts.isBlocked(key)
        return if (blocked) ServerLoginDelayMillis else 0L
    }

    // Server administrators (control V015): read live on every sign-in, switch and company-session check.
    val admins = ServerAdminStore(central)
    internal val serverScope = scope(central, centralDatabase, centralUrl, true)

    val service = ScopedLoginService(
        serverScope = serverScope,
        findActiveDatabase = { code ->
            central.connection.use { connection ->
                connection.prepareStatement("SELECT database_name FROM companies WHERE code = ? AND is_active = TRUE").use { query ->
                    query.setString(1, code)
                    query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
                }
            }
        },
        companyScope = { name -> tenantScope(name) },
        delayMillis = ::serverLoginDelayMillis,
        // An unknown or inactive company costs what a sign-in in a real one costs (B2).
        unknownCompany = { credentials -> spendSignInWork(credentials.password) },
    )

    // One PostgreSQL authentication of a login that does not exist (PostgreSQL answers it with the same
    // SCRAM work) and one PBKDF2 at the current cost: what an unknown login costs everywhere.
    private val mockPostgres = PostgresCredentialVerifier(centralUrl)

    internal fun spendPostgresCheck(password: String) {
        runCatching { mockPostgres.verify(LoginCredentials(MockLogin, password.ifEmpty { "x" })) }
    }

    internal fun spendSignInWork(password: String) {
        spendPostgresCheck(password)
        ApplicationUserRepository.spendDummyCheck(password)
    }

    /**
     * Step 2 of a sign-in (POST /auth/login/two-factor): the challenge of step 1 and a code of the
     * account (authenticator or recovery code). Opens the session like the login. Throws
     * [TwoFactorSignInException] (expired challenge, wrong code with attempts left) or
     * [TwoFactorException] (too many wrong codes for the account, secrets unavailable).
     */
    fun completeTwoFactor(challengeToken: String, code: String, clientAddress: String): LoginSuccessResponse {
        val (challenge, scope) = challengeScope(challengeToken, clientAddress)
        return scope.secondStep(challengeToken, challenge, code)
    }

    /** Delayed recovery by email (TWO_FACTOR.md §7); set at startup, null in tests that do not use it. */
    @Volatile var emailRecovery: TwoFactorEmailRecovery? = null

    /**
     * Starts the delayed recovery by email for the account of a valid step-1 challenge (TWO_FACTOR.md §7.1).
     * Says nothing about the outcome; throws [TwoFactorSignInException] for a bad challenge and
     * [TwoFactorException] MAIL_NOT_CONFIGURED when the server cannot send email.
     */
    fun startEmailRecovery(challengeToken: String, clientAddress: String, publicBase: String?) {
        val recovery = emailRecovery?.takeIf { it.offered() }
            ?: throw TwoFactorException("MAIL_NOT_CONFIGURED", tr("El servidor no tiene correo configurado."))
        val (challenge, _) = challengeScope(challengeToken, clientAddress)
        recovery.start(challenge.companyCode, challenge.userId, challenge.clientAddress, publicBase)
    }

    /** Step 2 with the code of the recovery email (TWO_FACTOR.md §7.4): signs in once and turns two-step verification off. */
    fun completeEmailRecovery(challengeToken: String, code: String, clientAddress: String): LoginSuccessResponse {
        val recovery = emailRecovery ?: throw TwoFactorSignInException.expired()
        val (challenge, scope) = challengeScope(challengeToken, clientAddress)
        return scope.emailRecoveryStep(challengeToken, challenge, code, recovery)
    }

    /** The database of an account (null: the central one) when its company is active; for the recovery job. */
    fun accountSource(companyCode: String?): DataSource? {
        if (companyCode == null) return central
        if (!tenantDatabaseNamePattern.matches(companyCode)) return null
        val database = central.connection.use { connection ->
            connection.prepareStatement("SELECT database_name FROM companies WHERE code = ? AND is_active = TRUE").use { query ->
                query.setString(1, companyCode)
                query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
            }
        } ?: return null
        return tenantScope(database)?.dataSource
    }

    /**
     * A quien se cuenta el correo por el rele local de una cuenta ([CompanyMail.quotaKey] de la base de su empresa): null para las cuentas del
     * servidor (se cuentan al sistema) y para una empresa que no se encuentra.
     */
    fun mailQuotaKey(companyCode: String?): String? {
        if (companyCode == null || !tenantDatabaseNamePattern.matches(companyCode)) return null
        return runCatching {
            central.connection.use { connection ->
                connection.prepareStatement("SELECT database_name FROM companies WHERE code = ?").use { query ->
                    query.setString(1, companyCode)
                    query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
                }
            }
        }.getOrNull()?.let(com.ideasdeveloper.bms.server.mail.CompanyMail::quotaKey)
    }

    /** Whether [host] (without port) is a domain this server publishes (public_domains, active). */
    fun knownPublicHost(host: String): Boolean = try {
        central.connection.use { connection ->
            connection.prepareStatement("SELECT 1 FROM public_domains WHERE domain = ? AND status = 'active'").use { query ->
                query.setString(1, host.substringBefore(':').trim().lowercase())
                query.executeQuery().use { it.next() }
            }
        }
    } catch (_: java.sql.SQLException) {
        false
    }

    /** Codes of the active companies (the server workspace included). */
    fun activeCompanyCodes(): List<String> = central.connection.use { connection ->
        connection.prepareStatement("SELECT code FROM companies WHERE is_active ORDER BY code").use { query ->
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    private fun challengeScope(challengeToken: String, clientAddress: String): Pair<TwoFactorChallenges.Challenge, DatabaseLoginScope> {
        val challenge = challenges.attempt(challengeToken, clientAddress) ?: throw TwoFactorSignInException.expired()
        val scope = if (challenge.companyCode == null) serverScope else {
            central.connection.use { connection ->
                connection.prepareStatement("SELECT database_name FROM companies WHERE code = ? AND is_active = TRUE").use { query ->
                    query.setString(1, challenge.companyCode)
                    query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
                }
            }?.let { tenantScope(it) }
        }
        if (scope == null) {
            challenges.finish(challengeToken)
            throw TwoFactorSignInException.expired()
        }
        return challenge to scope
    }

    /**
     * Who is really behind the company session [token] of [companyCode] (for agents connected from it): the server
     * person of a switcher session, the owner of another company of the group for a business-owner switch, or
     * null when it is the account's own session.
     */
    fun sessionOpener(companyCode: String, token: String): SessionOpener? {
        openerOf(tokens.hash(token), companyCode)?.let { return SessionOpener(SessionOpener.Server, it, null) }
        val scope = activeDatabase(companyCode)?.let { tenantScope(it) } ?: return null
        return scope.switchOrigin(token)?.let { (company, user) -> SessionOpener(SessionOpener.Company, user, company) }
    }

    /**
     * Whether [opener] could still enter [companyCode] the way it did (the rule the switcher enforces): a server
     * owner; an active administrator with server.companies.enter and the company (and its owner group) in scope; or
     * the still active business owner of a company that is active and in the same owner group, when the active
     * business owner of [companyCode] is still the same account (same user and password, like switchCompany).
     */
    fun openerMayEnter(companyCode: String, opener: SessionOpener): Boolean = when (opener.kind) {
        SessionOpener.Server -> when (val who = companySwitcher.serverSwitcher(opener.userId)) {
            is CompanySwitcher.Switcher.ServerOwner -> true
            is CompanySwitcher.Switcher.ServerAdmin -> who.mayEnter(companyCode)
            else -> false
        }
        SessionOpener.Company -> {
            val origin = opener.companyCode ?: return false
            val sameGroup = central.connection.use { connection ->
                connection.prepareStatement(
                    """
                    SELECT origin.database_name, target.database_name FROM companies origin JOIN companies target ON target.owner_group = origin.owner_group
                    WHERE origin.code = ? AND target.code = ? AND origin.is_active AND target.is_active
                      AND NOT origin.is_server_workspace AND NOT target.is_server_workspace
                      AND NOT origin.group_suspended AND NOT target.group_suspended
                    """.trimIndent()
                ).use { query ->
                    query.setString(1, origin); query.setString(2, companyCode)
                    query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) to rows.getString(2) else null }
                }
            } ?: return false
            val originScope = tenantScope(sameGroup.first) ?: return false
            val owner = originScope.businessOwner()?.takeIf { it.isActive }
            if (owner == null || java.util.UUID.fromString(owner.id.toString()) != opener.userId) return false
            // The rule of the switch itself: the owner of the company entered is still the same account (user and password).
            val targetScope = tenantScope(sameGroup.second) ?: return false
            val targetOwner = targetScope.businessOwner()?.takeIf { it.isActive } ?: return false
            com.ideasdeveloper.bms.server.auth.application.OwnerAccountMatch.sameAccount(originScope.dataSource, owner, targetScope.dataSource, targetOwner)
        }
        else -> false
    }

    /** How and when the session [token] of [companyCode] (null: a server session) passed its second step. */
    fun sessionSecondFactor(companyCode: String?, token: String): SessionSecondFactor? {
        val scope = if (companyCode == null) serverScope else {
            central.connection.use { connection ->
                connection.prepareStatement("SELECT database_name FROM companies WHERE code = ? AND is_active = TRUE").use { query ->
                    query.setString(1, companyCode)
                    query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
                }
            }?.let { tenantScope(it) } ?: return null
        }
        return scope.secondFactorOf(token)
    }

    /** The login of user [userId] in the active company [companyCode], or null. */
    fun loginOf(companyCode: String, userId: java.util.UUID): String? =
        accountSource(companyCode)?.connection?.use { connection ->
            connection.prepareStatement("SELECT postgres_role FROM application_users WHERE id = ? AND is_active").use { query ->
                query.setObject(1, userId)
                query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
            }
        }

    /** The business owner user id of the active company [companyCode], or null. */
    fun businessOwnerId(companyCode: String): java.util.UUID? =
        activeDatabase(companyCode)?.let { tenantScope(it) }?.businessOwner()?.let { java.util.UUID.fromString(it.id.toString()) }

    /** Whether the session [token] of [companyCode] (null: a server session) passed a second step. */
    fun sessionPassedSecondFactor(companyCode: String?, token: String): Boolean {
        val scope = if (companyCode == null) serverScope else {
            central.connection.use { connection ->
                connection.prepareStatement("SELECT database_name FROM companies WHERE code = ? AND is_active = TRUE").use { query ->
                    query.setString(1, companyCode)
                    query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
                }
            }?.let { tenantScope(it) } ?: return false
        }
        return scope.passedSecondFactor(token)
    }

    /** Drops a challenge that will not be used (a caller that cannot ask for the code now). */
    fun finishTwoFactor(challengeToken: String) = challenges.finish(challengeToken)

    /** Who a session is, for the account's own settings (two-step verification): null when not valid. */
    class SessionAccount(val userId: java.util.UUID, val username: String, val companyCode: String?, val serverKind: String?, val mustChangePassword: Boolean, val source: DataSource)

    /**
     * The account behind [token] of [companyCode] (null: a server session of an owner or active
     * administrator), with the database it lives in. A company session the switcher opened must
     * still be allowed (companySessionAllowed).
     */
    fun sessionAccount(companyCode: String?, token: String): SessionAccount? {
        if (companyCode == null) {
            val user = serverScope.sessionUser(token) ?: return null
            val userId = java.util.UUID.fromString(user.id.toString())
            if (serverScope.isOwner(user)) return SessionAccount(userId, user.postgresRole, null, ServerRoles.Owner, false, central)
            val admin = activeAdmin(user) ?: return null
            return SessionAccount(userId, user.postgresRole, null, ServerRoles.Admin, admin.mustChangePassword, central)
        }
        if (!tenantDatabaseNamePattern.matches(companyCode)) return null
        val database = central.connection.use { connection ->
            connection.prepareStatement("SELECT database_name FROM companies WHERE code = ? AND is_active = TRUE").use { query ->
                query.setString(1, companyCode)
                query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
            }
        } ?: return null
        val scope = tenantScope(database) ?: return null
        val user = scope.sessionUser(token) ?: return null
        if (!companySessionAllowed(companyCode, token)) return null
        return SessionAccount(java.util.UUID.fromString(user.id.toString()), user.postgresRole, companyCode, null, false, scope.dataSource)
    }

    /** An administrator the owner requires to use two-step verification and who has not turned it on (TWO_FACTOR.md §5). */
    fun adminTwoFactorPending(userId: java.util.UUID): Boolean = TwoFactorPolicy.adminSetupPending(central, userId)

    /**
     * Whether [password] is right for [username] in [companyCode] (null: the server), with the same
     * mechanism as the login but without opening a session. For re-authenticating sensitive changes.
     */
    fun verifyPassword(companyCode: String?, username: String, password: String): Boolean {
        val scope = if (companyCode == null) {
            serverScope
        } else {
            if (!tenantDatabaseNamePattern.matches(companyCode)) return false
            val database = central.connection.use { connection ->
                connection.prepareStatement("SELECT database_name FROM companies WHERE code = ? AND is_active = TRUE").use { query ->
                    query.setString(1, companyCode)
                    query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
                }
            } ?: return false
            tenantScope(database) ?: return false
        }
        return scope.verifyCredentials(LoginCredentials(username, password, companyCode))
    }

    @Synchronized
    fun tenantConfig(databaseName: String): TenantDatabaseConfig? = configurations[databaseName]
        ?: databaseName.takeIf { it.matches(tenantDatabaseNamePattern) }?.let { inferredTenantConfig(it) }

    @Synchronized
    fun registerTenant(config: TenantDatabaseConfig) {
        configurations[config.databaseName] = config
        scopes.remove(config.databaseName)
        pools.remove(config.databaseName)?.close()
        readOnlyScopes.remove(config.databaseName)
        readOnlyPools.remove(config.databaseName)?.close()
    }

    @Synchronized
    fun unregisterTenant(databaseName: String) {
        configurations.remove(databaseName)
        scopes.remove(databaseName)
        pools.remove(databaseName)?.close()
        readOnlyScopes.remove(databaseName)
        readOnlyPools.remove(databaseName)?.close()
    }

    /**
     * Signs the business owner of [fromCode] (session [token]) into [toCode] as the business owner
     * of [toCode], without a password, when both companies are active, share the owner group
     * (control V008) and both owners are the same account (same user and password); see
     * [CompanySwitcher.switchCompany]. Null when any of that does not hold.
     */
    fun switchCompany(fromCode: String, token: String, toCode: String): LoginSuccessResponse? = companySwitcher.switchCompany(fromCode, token, toCode)

    /** A business owner's password or account changed: the companies offered to switch into are read again. */
    fun ownerAccountsChanged() = companySwitcher.ownerTargets.forget()

    // An active administrator behind [user], read now.
    internal fun activeAdmin(user: ApplicationUser): ServerAdminRow? = companySwitcher.activeAdmin(user)

    /** Codes of the companies in the owner group of [companyCode] (itself included), active or not. */
    fun ownerGroupOf(companyCode: String): Set<String> = central.connection.use { connection ->
        connection.prepareStatement(
            "SELECT member.code FROM companies origin JOIN companies member ON member.owner_group = origin.owner_group WHERE origin.code = ?"
        ).use { query ->
            query.setString(1, companyCode)
            query.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    /**
     * Who opened the company session [tokenHash] of [companyCode] from the switcher, or null for any
     * other session. Not filtered by expiry: the session's own expiry decides whether it works, and a
     * row is never deleted while its session can be used (see [trackCompanySession]).
     */
    internal fun openerOf(tokenHash: String, companyCode: String): java.util.UUID? = central.connection.use { connection ->
        connection.prepareStatement(
            "SELECT server_owner_user_id FROM server_owner_company_sessions WHERE token_hash = ? AND company_code = ?"
        ).use { query ->
            query.setString(1, tokenHash)
            query.setString(2, companyCode)
            query.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, java.util.UUID::class.java) else null }
        }
    }

    /**
     * Whether the company session [token] of [companyCode] may still be used. A session the company
     * switcher opened keeps working only while who opened it is an active server owner, or an active
     * administrator who still has server.companies.enter with that company in scope; otherwise it is
     * revoked now. Any other session is not affected (true). Call it on every use of a business
     * owner session of a company.
     */
    fun companySessionAllowed(companyCode: String, token: String): Boolean {
        val hash = tokens.hash(token)
        val opener = openerOf(hash, companyCode) ?: return true
        val allowed = when (val who = companySwitcher.serverSwitcher(opener)) {
            is CompanySwitcher.Switcher.ServerOwner -> true
            is CompanySwitcher.Switcher.ServerAdmin -> who.mayEnter(companyCode)
            else -> false
        }
        if (!allowed) {
            // The row stays until it expires, so this session keeps failing here even if the revoke fails.
            runCatching { activeDatabase(companyCode)?.let { tenantScope(it) }?.revokeHash(hash) }
        }
        return allowed
    }

    /**
     * The server person who opened the company session [token] of [companyCode] from the switcher (the
     * real person behind it, for the activity log), or null for any other session. Read from the
     * tracking row; not a permission check (companySessionAllowed is).
     */
    /** The real person behind the company session [token] when it is a read-only observation (never the observed user), as an actor of the log; else null. */
    fun observationActor(tenant: java.sql.Connection, companyCode: String, token: String): ActivityActor? =
        viewAs.actorOfObservation(tenant, companyCode, tokens.hash(token))

    /** [observationActor] when [token] is an observation; otherwise what [own] says. */
    fun actorOrObserver(tenant: java.sql.Connection, companyCode: String, token: String, own: () -> ActivityActor): ActivityActor =
        (if (token.isEmpty()) null else observationActor(tenant, companyCode, token)) ?: own()

    fun companySessionOpener(companyCode: String, token: String): ServerPerson? {
        val opener = openerOf(tokens.hash(token), companyCode) ?: return null
        return serverPerson(opener)
    }

    /** A central user as the activity log names them: owner or administrator, display name (or login). Null when unknown. */
    fun serverPerson(userId: java.util.UUID): ServerPerson? {
        val row = central.connection.use { connection ->
            connection.prepareStatement(
                """
                SELECT users.display_name, users.postgres_role, EXISTS (SELECT 1 FROM server_owners owners WHERE owners.user_id = users.id)
                FROM application_users users WHERE users.id = ?
                """.trimIndent()
            ).use { query ->
                query.setObject(1, userId)
                query.executeQuery().use { rows ->
                    if (rows.next()) Triple(rows.getString(1), rows.getString(2), rows.getBoolean(3)) else null
                }
            }
        } ?: return null
        val name = row.first?.takeIf { it.isNotBlank() } ?: row.second
        return ServerPerson(userId, row.second, name, if (row.third) ServerRoles.Owner else ServerRoles.Admin)
    }

    /** True when the company session [token] was opened from the switcher by a server administrator (not the owner). */
    fun openedByServerAdmin(companyCode: String, token: String): Boolean {
        val opener = openerOf(tokens.hash(token), companyCode) ?: return false
        return companySwitcher.serverSwitcher(opener) !is CompanySwitcher.Switcher.ServerOwner
    }

    /** Revokes every company session that [userId] opened from the switcher (an administrator removed or deactivated). */
    fun revokeCompanySessionsOpenedBy(userId: java.util.UUID): Int {
        val rows = central.connection.use { connection ->
            connection.prepareStatement(
                "SELECT token_hash, company_code FROM server_owner_company_sessions WHERE server_owner_user_id = ?"
            ).use { query ->
                query.setObject(1, userId)
                query.executeQuery().use { result -> buildList { while (result.next()) add(result.getString(1) to result.getString(2)) } }
            }
        }
        rows.forEach { (hash, code) ->
            // An inactive company cannot be used anyway; its sessions are revoked when it can be opened.
            central.connection.use { connection ->
                connection.prepareStatement("SELECT database_name FROM companies WHERE code = ?").use { query ->
                    query.setString(1, code)
                    query.executeQuery().use { result -> if (result.next()) result.getString(1) else null }
                }
            }?.let { database -> tenantScope(database)?.revokeHash(hash) }
            viewAs.endChildrenOf(hash)
        }
        // What the person had open from the server itself (their own server sessions' observations).
        viewAs.endOpenOf(userId)
        return rows.size
    }

    /**
     * Where the session can move from [fromCode] (null: the server). A server owner may go to the
     * server ([SwitchTargetsResponse.serverName] set) and to any active company; a business owner
     * to the companies of its owner group. Null when the session cannot switch.
     */
    fun switchTargets(fromCode: String?, token: String): SwitchTargetsResponse? = companySwitcher.switchTargets(fromCode, token)

    /** True when the session [token] of [fromCode] (null: the server) has not passed the second step that opening [toCode] asks for (the rule of [switchTo]). */
    fun switchNeedsSecondFactor(fromCode: String?, token: String, toCode: String): Boolean = companySwitcher.secondFactorMissing(fromCode, token, toCode)

    /**
     * Moves the session to [toCode] (null: back to the server, server owners only) and returns the
     * new session. A server owner enters a company as its business owner user: the session is
     * recorded in server_owner_company_sessions and audited, and the session it leaves is closed.
     */
    fun switchTo(fromCode: String?, token: String, toCode: String?): LoginSuccessResponse? = companySwitcher.switchTo(fromCode, token, toCode)

    /**
     * Cierra una sesion: la revoca en su base ([fromCode] null: el servidor) para que el token deje
     * de servir de inmediato. Es idempotente. La fila del selector (si la hay) se conserva hasta su poda.
     * Devuelve false solo si [fromCode] no corresponde a una empresa activa.
     */
    fun logout(fromCode: String?, token: String): Boolean = companySwitcher.logout(fromCode, token)

    internal fun activeDatabase(code: String): String? = companySwitcher.activeDatabase(code)

    // Name the server owner gave the server (Empresas > Nombre del servidor), or the default.
    fun serverName(): String = try {
        central.connection.use { connection ->
            connection.prepareStatement("SELECT setting_value FROM server_settings WHERE setting_key = ?").use { query ->
                query.setString(1, ServerNameSetting)
                query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
            }
        }
    } catch (_: java.sql.SQLException) {
        null
    }?.takeIf { it.isNotBlank() } ?: tr("Servidor")

    /**
     * The login scope of the company database [name]. While the code runs inside a read-only observation ([readOnly], by default) it is the
     * read-only one: its pool opens connections that the database refuses to write with. "Ver como" itself asks for the writable one
     * (readOnly = false) for what it must write (closing an observation).
     */
    @Synchronized
    internal fun tenantScope(name: String, readOnly: Boolean = com.ideasdeveloper.bms.server.viewas.ViewAsContext.active): DatabaseLoginScope? {
        if (readOnly) return readOnlyTenantScope(name)
        scopes[name]?.let { return it }
        val config = configurations[name]
            ?: name.takeIf { it.matches(tenantDatabaseNamePattern) }?.let { inferredTenantConfig(it) }
            ?: return null
        configurations[name] = config
        val pool = HikariDataSource(HikariConfig().apply {
            jdbcUrl = config.jdbcUrl
            username = config.user
            password = config.password
            maximumPoolSize = 3
            minimumIdle = 0
            connectionTimeout = 5000
            connectionInitSql = "SET search_path TO public"
        })
        try {
            val result = scope(pool, Database.connect(pool), config.jdbcUrl, false)
            pools[name] = pool
            scopes[name] = result
            return result
        } catch (failure: Exception) {
            pool.close()
            throw failure
        }
    }

    private fun readOnlyTenantScope(name: String): DatabaseLoginScope? {
        readOnlyScopes[name]?.let { return it }
        val config = configurations[name]
            ?: name.takeIf { it.matches(tenantDatabaseNamePattern) }?.let { inferredTenantConfig(it) }
            ?: return null
        val pool = HikariDataSource(HikariConfig().apply {
            jdbcUrl = com.ideasdeveloper.bms.server.viewas.ViewAsReadOnly.url(config.jdbcUrl)
            username = config.user
            password = config.password
            isReadOnly = true
            maximumPoolSize = 3
            minimumIdle = 0
            connectionTimeout = 5000
            connectionInitSql = "SET search_path TO public"
        })
        try {
            val locked = com.ideasdeveloper.bms.server.viewas.ViewAsReadOnly.dataSource(pool)
            val result = scope(locked, Database.connect(locked), config.jdbcUrl, false)
            readOnlyPools[name] = pool
            readOnlyScopes[name] = result
            return result
        } catch (failure: Exception) {
            pool.close()
            throw failure
        }
    }

    private fun inferredTenantConfig(databaseName: String): TenantDatabaseConfig = TenantDatabaseConfig(
        databaseName = databaseName,
        jdbcUrl = tenantJdbcUrlPrefix + databaseName,
        user = runtimeUser,
        password = runtimePassword,
    )

    private fun scope(source: DataSource, database: Database, url: String, server: Boolean) = DatabaseLoginScope(this, source, database, url, server)

    @Synchronized
    override fun close() {
        pools.values.forEach { it.close() }
        pools.clear()
        scopes.clear()
        readOnlyPools.values.forEach { it.close() }
        readOnlyPools.clear()
        readOnlyScopes.clear()
    }
}

const val ServerNameSetting = "server.name"

const val SecondFactorTotp = "totp"
const val SecondFactorRecoveryCode = "recovery_code"
const val SecondFactorInherited = "inherited"

/** A login that is never a PostgreSQL role: authenticating it costs what a real attempt costs. */
const val MockLogin = "bms_timing_only_no_such_login"

/** Failed server sign-ins of one login allowed per [ServerLoginWindow] before it is throttled. */
const val ServerLoginMaxFailures = 10
val ServerLoginWindow: java.time.Duration = java.time.Duration.ofMinutes(5)

/** Failures of one login from any address per window after which each attempt is delayed (never refused). */
const val ServerLoginGlobalMaxFailures = 50
const val ServerLoginDelayMillis = 2000L
/** Shared counters of made-up logins once their map is full: a login without its own counter is delayed only when both its buckets are full. */
const val UnknownLoginBuckets = 16_384

/** How long a switcher row outlives the company session it tracks (clock differences, rounding). */
const val SwitcherRowMarginSeconds = 3600L
const val DefaultServerName = "Servidor"
