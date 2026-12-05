package com.ideasdeveloper.bms.server.viewas

import com.ideasdeveloper.bms.ViewAsIds
import com.ideasdeveloper.bms.ViewAsInfo
import com.ideasdeveloper.bms.ViewAsTarget
import com.ideasdeveloper.bms.ViewAsTargetsResponse
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.activity.CoreActivity
import com.ideasdeveloper.bms.server.admins.AuditActor
import com.ideasdeveloper.bms.server.admins.ServerActor
import com.ideasdeveloper.bms.server.auth.application.CompanySwitcher
import com.ideasdeveloper.bms.server.auth.application.DatabaseLoginScope
import com.ideasdeveloper.bms.server.auth.domain.LoginSuccessResponse
import com.ideasdeveloper.bms.server.auth.infrastructure.database.LoginDatabases
import com.ideasdeveloper.bms.server.company.application.ProvisioningAudit
import com.ideasdeveloper.bms.server.company.application.auditDetails
import com.ideasdeveloper.bms.server.i18n.tr
import io.ktor.http.HttpStatusCode
import java.sql.Connection
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/** Why a request about "ver como" is refused: the status and the {code, message} the app receives. */
class ViewAsRefusal(val status: HttpStatusCode, val code: String, val message: String)

sealed interface ViewAsOutcome<out T> {
    class Ok<T>(val value: T) : ViewAsOutcome<T>
    class Refused(val refusal: ViewAsRefusal) : ViewAsOutcome<Nothing>
}

/** What the guard learns about the token of a request. */
internal sealed interface ViewAsVerdict {
    /** Not an observation: the request is treated as any other. */
    data object Plain : ViewAsVerdict

    /** A live observation of [record]. */
    class Live(val record: ViewAsRecord) : ViewAsVerdict

    /** An observation that is over (exited, expired, or a condition changed). */
    class Over(val record: ViewAsRecord) : ViewAsVerdict

    /** The control database cannot be read: nothing is answered as an observation (503, closed). */
    data object Unavailable : ViewAsVerdict

    /** The client asked about too many tokens in a short time: the control database was not read (429). */
    data object Throttled : ViewAsVerdict
}

/**
 * "Ver como otro usuario" (VER_COMO_DISENO.md): opens, checks and ends the read-only observations. The authority is the central record;
 * [verify] re-reads EVERY condition (the session it came from, the observer's permission, the observed user) on each request, so a
 * change ends the observation at once, with no cache that could keep it alive.
 */
class ViewAsService internal constructor(private val databases: LoginDatabases) {
    internal val store = ViewAsStore(databases.centralSource)
    internal val activity = ViewAsActivity(databases)
    // Tokens known not to be observations (they never become one: an observation token is new when it is returned): a bounded LRU, short-lived.
    internal var plain = PlainTokenCache()
    // Reads of the control database for tokens not known yet, per client address (the guard runs before the routes' own limits).
    internal var lookups = ViewAsLookupLimiter()
    // Refused writes already logged: one row per kind of attempt of an observation, and a cap per observation.
    private val refusedLogged = ConcurrentHashMap<String, MutableSet<String>>()

    // Who asks, with everything the rules need. [serverActor]: a server person behind it.
    private class Observer(
        val code: String,
        val scope: DatabaseLoginScope,
        val directory: ViewAsDirectory,
        val viewer: ViewAsRules.Viewer,
        val viewerUserId: UUID,
        val viewerName: String,
        val parentHash: String,
        val parentScope: String,
        val realKind: String,
        val realUserId: UUID,
        val parentExpiresAt: OffsetDateTime,
        val secondFactorPassed: Boolean,
        // The server person's own account, whose second step also counts.
        val serverPersonUser: com.ideasdeveloper.bms.server.auth.domain.ApplicationUser?,
    )

    internal fun hashOf(token: String): String = databases.tokens.hash(token)

    private fun refuse(status: HttpStatusCode, code: String, message: String) = ViewAsOutcome.Refused(ViewAsRefusal(status, code, message))
    private fun notAllowed() = refuse(HttpStatusCode.Forbidden, ViewAsIds.NotAllowed, tr("No puedes ver la app como este usuario."))
    private fun unauthorized() = refuse(HttpStatusCode.Unauthorized, "invalid_session", tr("La sesion no es valida."))
    private fun permissionRequired() = refuse(HttpStatusCode.Forbidden, ViewAsIds.PermissionRequired, tr("No tienes permiso para ver la app como otro usuario."))
    private fun nested() = refuse(HttpStatusCode.Forbidden, ViewAsIds.Nested, tr("Ya estas viendo la app como otro usuario."))

    private fun uuid(id: kotlin.uuid.Uuid) = UUID.fromString(id.toString())

    /** The observer of a company session [token] of [code] (the user, the business owner, or the server person behind a selector session). */
    private fun fromCompanySession(code: String, token: String): ViewAsOutcome<Observer> {
        val database = databases.activeDatabase(code) ?: return notAllowed()
        val scope = databases.tenantScope(database, readOnly = false) ?: return notAllowed()
        val hash = databases.tokens.hash(token)
        val directory = ViewAsDirectory(scope.dataSource)
        val user = scope.sessionUser(token) ?: return unauthorized()
        if (store.find(hash) != null || directory.session(hash)?.viewAsBy != null) return nested()
        if (!databases.companySessionAllowed(code, token)) return unauthorized()
        val facts = directory.plainSession(hash) ?: return unauthorized()
        val userId = uuid(user.id)
        val me = directory.person(userId)?.takeIf { it.active } ?: return unauthorized()
        val opener = databases.openerOf(hash, code)
        val passed = scope.passedSecondFactor(token)
        if (opener == null) {
            if (!me.businessOwner && ViewAsIds.Permission !in me.granted) return permissionRequired()
            return ViewAsOutcome.Ok(
                Observer(
                    code, scope, directory, ViewAsRules.Viewer(userId, me.businessOwner, me.granted, false), userId, me.name, hash, ViewAsRecord.ParentCompany,
                    if (me.businessOwner) "business_owner" else "user", userId, facts.expiresAt, passed, null,
                )
            )
        }
        val who = databases.companySwitcher.serverSwitcher(opener)
        val serverUser = when (who) {
            is CompanySwitcher.Switcher.ServerOwner -> who.user
            is CompanySwitcher.Switcher.ServerAdmin -> if (who.mayViewAs(code)) who.user else return permissionRequired()
            else -> return permissionRequired()
        }
        val person = databases.serverPerson(opener)
        return ViewAsOutcome.Ok(
            Observer(
                code, scope, directory, ViewAsRules.Viewer(userId, true, emptySet(), true), userId, person?.name ?: me.name, hash, ViewAsRecord.ParentCompany,
                if (who is CompanySwitcher.Switcher.ServerOwner) "server_owner" else "server_admin", opener, facts.expiresAt, passed, serverUser,
            )
        )
    }

    /** The observer of a server session [token] of the person [actor], who asks to see [code]. */
    private fun fromServerSession(code: String, token: String, actor: ServerActor): ViewAsOutcome<Observer> {
        val database = databases.activeDatabase(code) ?: return notAllowed()
        val scope = databases.tenantScope(database, readOnly = false) ?: return notAllowed()
        // The route already checked the permission and the scope; both are read again here from the live record of the person.
        val who = databases.companySwitcher.serverSwitcher(actor.userId)
        val serverUser = when (who) {
            is CompanySwitcher.Switcher.ServerOwner -> who.user
            is CompanySwitcher.Switcher.ServerAdmin -> if (who.mayViewAs(code)) who.user else return permissionRequired()
            else -> return permissionRequired()
        }
        val hash = databases.tokens.hash(token)
        val facts = ViewAsDirectory(databases.centralSource).plainSession(hash) ?: return unauthorized()
        if (store.find(hash) != null) return nested()
        val person = databases.serverPerson(actor.userId)
        return ViewAsOutcome.Ok(
            Observer(
                code, scope, ViewAsDirectory(scope.dataSource), ViewAsRules.Viewer(null, false, emptySet(), true), actor.userId, person?.name ?: actor.login, hash,
                ViewAsRecord.ParentServer, if (who is CompanySwitcher.Switcher.ServerOwner) "server_owner" else "server_admin", actor.userId, facts.expiresAt,
                databases.serverScope.passedSecondFactor(token), serverUser,
            )
        )
    }

    fun targets(code: String, token: String): ViewAsOutcome<ViewAsTargetsResponse> = observerTargets(fromCompanySession(code, token))

    fun targetsFromServer(code: String, token: String, actor: ServerActor): ViewAsOutcome<ViewAsTargetsResponse> =
        observerTargets(fromServerSession(code, token, actor))

    private fun observerTargets(found: ViewAsOutcome<Observer>): ViewAsOutcome<ViewAsTargetsResponse> = when (found) {
        is ViewAsOutcome.Refused -> found
        is ViewAsOutcome.Ok -> ViewAsOutcome.Ok(
            ViewAsTargetsResponse(
                found.value.directory.candidates().filter { ViewAsRules.mayObserve(found.value.viewer, it) }
                    .map { ViewAsTarget(it.id.toString(), it.name, it.username) },
            ),
        )
    }

    fun start(code: String, token: String, targetUserId: UUID): ViewAsOutcome<LoginSuccessResponse> = when (val found = fromCompanySession(code, token)) {
        is ViewAsOutcome.Refused -> found
        is ViewAsOutcome.Ok -> open(found.value, targetUserId)
    }

    fun startFromServer(code: String, token: String, actor: ServerActor, targetUserId: UUID): ViewAsOutcome<LoginSuccessResponse> =
        when (val found = fromServerSession(code, token, actor)) {
            is ViewAsOutcome.Refused -> found
            is ViewAsOutcome.Ok -> open(found.value, targetUserId)
        }

    private fun open(observer: Observer, targetUserId: UUID): ViewAsOutcome<LoginSuccessResponse> {
        val target = observer.directory.person(targetUserId)?.takeIf { ViewAsRules.mayObserve(observer.viewer, it) } ?: return notAllowed()
        val targetUser = observer.scope.users.findById(Uuid.parse(targetUserId.toString()))?.takeIf { it.isActive } ?: return notAllowed()
        // Never a way around the observer's own second step (TWO_FACTOR.md): when the observer, or the server person behind a selector session,
        // uses it, the session that asks must have passed one. It depends on the OBSERVER only: whether the observed person uses two-step
        // verification is not something the answer may reveal (the same request, with the same observer, gets the same answer for everyone).
        val needsSecondFactor = observer.serverPersonUser?.let { databases.serverScope.twoFactorEnabled(it) } == true ||
            (observer.serverPersonUser == null && observer.scope.users.findById(Uuid.parse(observer.viewerUserId.toString()))?.let { observer.scope.twoFactorEnabled(it) } == true)
        if (needsSecondFactor && !observer.secondFactorPassed) {
            return refuse(HttpStatusCode.Forbidden, ViewAsIds.TwoFactorReauthRequired, tr("Para ver la app como otro usuario tienes que haber iniciado sesion con tu codigo de verificacion en dos pasos. Cierra sesion y vuelve a entrar con tu codigo."))
        }
        val now = OffsetDateTime.now()
        val remaining = minOf(ViewAsIds.MaxMinutes * 60L, Duration.between(now, observer.parentExpiresAt).seconds)
        if (remaining <= 0) return unauthorized()
        val response = observer.scope.respond(targetUser, observer.code) ?: return notAllowed()
        val hash = databases.tokens.hash(response.accessToken)
        val expiresAt = now.plusSeconds(remaining)
        val record = ViewAsRecord(
            hash, observer.code, observer.viewerUserId, targetUserId, observer.parentHash, observer.parentScope, observer.realKind, observer.realUserId,
            now, expiresAt,
        )
        try {
            check(observer.directory.mark(hash, observer.viewerUserId, observer.parentHash, expiresAt)) { "The observation session could not be marked." }
            recordCentral(record)
            observer.scope.dataSource.connection.use { tenant -> activity.started(tenant, record, target.name) }
        } catch (failure: Throwable) {
            // Nobody has the token yet: whatever was written is closed and the session revoked, so nothing half-open remains.
            runCatching { observer.scope.revoke(response.accessToken) }
            runCatching { store.end(hash, ViewAsRecord.Refused) }
            throw failure
        }
        return ViewAsOutcome.Ok(response.copy(expiresInSeconds = remaining, viewAs = info(record, observer.viewerName, target.name)))
    }

    // The record and, for a server person, its audit row, in one transaction.
    private fun recordCentral(record: ViewAsRecord) {
        databases.centralSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                store.insert(connection, record)
                if (record.byServerPerson) {
                    val person = databases.serverPerson(record.realUserId)
                    ProvisioningAudit.insert(
                        connection, AuditActor(person?.login ?: record.realKind, record.realUserId, record.realKind),
                        "${record.realKind}.viewed_as", record.companyCode, null,
                        auditDetails("targetUserId" to record.targetUserId.toString(), "expiresAt" to record.expiresAt.toString()),
                    )
                }
                store.prune(connection)
                connection.commit()
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally {
                runCatching { connection.autoCommit = true }
            }
        }
    }

    private fun info(record: ViewAsRecord, viewerName: String, targetName: String) = ViewAsInfo(
        viewerName, record.targetUserId.toString(), targetName, record.createdAt.toString(),
        Duration.between(OffsetDateTime.now(), record.expiresAt).seconds.coerceAtLeast(0),
    )

    /**
     * The REAL person behind the session [tokenHash] when it is an observation, as the activity log names them (origin view_as), or null when
     * it is not one: whatever is recorded while observing is attributed to who observes, never to the observed user. The central record says
     * who it is; the mark of the session (tenant V025) is the second source, when the record cannot be read or is gone.
     */
    internal fun actorOfObservation(tenant: Connection, companyCode: String, tokenHash: String): ActivityActor? {
        val (by, parent) = ViewAsDirectory.markOf(tenant, tokenHash) ?: return null
        val record = try {
            store.find(tokenHash)
        } catch (_: java.sql.SQLException) {
            null
        } ?: fromMark(tenant, companyCode, tokenHash, by, parent)
        return activity.actor(tenant, record).copy(origin = ActivityActor.Origins.ViewAs)
    }

    // What the mark alone tells: a switcher session opened by a server person, a company user, or a server person from the server.
    private fun fromMark(tenant: Connection, companyCode: String, tokenHash: String, by: UUID, parent: String): ViewAsRecord {
        val now = OffsetDateTime.now()
        fun record(scope: String, kind: String, real: UUID) = ViewAsRecord(tokenHash, companyCode, by, by, parent, scope, kind, real, now, now)
        fun kindOf(person: UUID) = if (databases.serverPerson(person)?.kind == com.ideasdeveloper.bms.ServerRoles.Owner) "server_owner" else "server_admin"
        val opener = runCatching { databases.openerOf(parent, companyCode) }.getOrNull()
        if (opener != null) return record(ViewAsRecord.ParentCompany, kindOf(opener), opener)
        if (CoreActivity.tenantPerson(tenant, by) != null) return record(ViewAsRecord.ParentCompany, "user", by)
        return record(ViewAsRecord.ParentServer, kindOf(by), by)
    }

    /** What the banner shows for a live observation. */
    internal fun infoOf(record: ViewAsRecord): ViewAsInfo {
        val directory = databases.activeDatabase(record.companyCode)?.let { databases.tenantScope(it, readOnly = false) }?.let { ViewAsDirectory(it.dataSource) }
        val viewer = if (record.byServerPerson) databases.serverPerson(record.realUserId)?.name else directory?.person(record.viewerUserId)?.name
        return info(record, viewer ?: "", directory?.person(record.targetUserId)?.name ?: "")
    }

    /**
     * The verdict about the token whose hash is [tokenHash]: see [ViewAsVerdict]. [admit] is asked before the control database is read for a
     * token that is not known as plain (the guard passes the per-address limit); when it says no, the verdict is [ViewAsVerdict.Throttled].
     */
    internal fun verify(tokenHash: String, admit: () -> Boolean = { true }): ViewAsVerdict {
        if (plain.isPlain(tokenHash)) return ViewAsVerdict.Plain
        if (!admit()) return ViewAsVerdict.Throttled
        val record = try {
            store.find(tokenHash)
        } catch (_: java.sql.SQLException) {
            return ViewAsVerdict.Unavailable
        }
        if (record == null) {
            plain.markPlain(tokenHash)
            return ViewAsVerdict.Plain
        }
        if (record.endedAt != null) return ViewAsVerdict.Over(record)
        if (!record.expiresAt.isAfter(OffsetDateTime.now())) {
            end(record, ViewAsRecord.Expired)
            return ViewAsVerdict.Over(record)
        }
        val problem = try {
            liveProblem(record)
        } catch (_: java.sql.SQLException) {
            return ViewAsVerdict.Unavailable
        }
        if (problem != null) {
            end(record, problem)
            return ViewAsVerdict.Over(record)
        }
        return ViewAsVerdict.Live(record)
    }

    // The first condition of the observation that no longer holds (the reason it ends with), or null when all of them do.
    private fun liveProblem(record: ViewAsRecord): String? {
        val scope = databases.activeDatabase(record.companyCode)?.let { databases.tenantScope(it, readOnly = false) } ?: return ViewAsRecord.Revoked
        val directory = ViewAsDirectory(scope.dataSource)
        val own = directory.session(record.tokenHash) ?: return ViewAsRecord.Revoked
        val now = OffsetDateTime.now()
        if (own.revoked || !own.userActive || !own.expiresAt.isAfter(now) || own.userId != record.targetUserId ||
            own.viewAsBy != record.viewerUserId || own.viewAsParent != record.parentTokenHash
        ) return ViewAsRecord.Revoked
        // The session it came from: of the company, or of the server.
        val parentSource = if (record.parentScope == ViewAsRecord.ParentServer) databases.centralSource else scope.dataSource
        val parent = ViewAsDirectory(parentSource).plainSession(record.parentTokenHash) ?: return ViewAsRecord.Revoked
        if (parent.revoked || !parent.userActive || !parent.expiresAt.isAfter(now) || parent.userId != (if (record.parentScope == ViewAsRecord.ParentServer) record.realUserId else record.viewerUserId)) {
            return ViewAsRecord.Revoked
        }
        val target = directory.person(record.targetUserId) ?: return ViewAsRecord.Revoked
        val viewer: ViewAsRules.Viewer
        if (record.byServerPerson) {
            val allowed = when (val who = databases.companySwitcher.serverSwitcher(record.realUserId)) {
                is CompanySwitcher.Switcher.ServerOwner -> true
                is CompanySwitcher.Switcher.ServerAdmin -> who.mayViewAs(record.companyCode) &&
                    (record.parentScope == ViewAsRecord.ParentServer || who.mayEnter(record.companyCode))
                else -> false
            }
            // A selector session must still be the one the person opened from the server (the tracking row of the switcher).
            if (!allowed || (record.parentScope == ViewAsRecord.ParentCompany && databases.openerOf(record.parentTokenHash, record.companyCode) != record.realUserId)) return ViewAsRecord.Revoked
            viewer = ViewAsRules.Viewer(if (record.parentScope == ViewAsRecord.ParentServer) null else record.viewerUserId, false, emptySet(), true)
        } else {
            val me = directory.person(record.viewerUserId)?.takeIf { it.active } ?: return ViewAsRecord.Revoked
            if (databases.openerOf(record.parentTokenHash, record.companyCode) != null) return ViewAsRecord.Revoked
            if (!me.businessOwner && ViewAsIds.Permission !in me.granted) return ViewAsRecord.Revoked
            viewer = ViewAsRules.Viewer(me.id, me.businessOwner, me.granted, false)
        }
        return if (ViewAsRules.mayObserve(viewer, target)) null else ViewAsRecord.Revoked
    }

    /** Ends the observation [record] for [reason]: closes its record, revokes its session and, once, leaves the row of the log. */
    internal fun end(record: ViewAsRecord, reason: String) = ViewAsContext.outside { endNow(record, reason) }

    private fun endNow(record: ViewAsRecord, reason: String) {
        val first = try {
            store.end(record.tokenHash, reason)
        } catch (_: java.sql.SQLException) {
            false
        }
        val scope = databases.activeDatabase(record.companyCode)?.let { databases.tenantScope(it, readOnly = false) } ?: return
        runCatching { scope.revokeHash(record.tokenHash) }
        if (!first) return
        refusedLogged.remove(record.tokenHash)
        runCatching {
            val name = ViewAsDirectory(scope.dataSource).person(record.targetUserId)?.name ?: "usuario"
            scope.dataSource.connection.use { tenant -> activity.ended(tenant, record, name, reason) }
        }
    }

    /** Leaves one row (per kind of attempt, with a cap) for a write refused to the observation [record]. */
    internal fun writeRefused(record: ViewAsRecord, method: String, path: String) = ViewAsContext.outside { writeRefusedNow(record, method, path) }

    private fun writeRefusedNow(record: ViewAsRecord, method: String, path: String) {
        val key = ViewAsPolicy.attemptKey(method, path)
        val seen = refusedLogged.computeIfAbsent(record.tokenHash) { ConcurrentHashMap.newKeySet() }
        if (seen.size >= MaxRefusedRows || !seen.add(key)) return
        runCatching {
            val scope = databases.activeDatabase(record.companyCode)?.let { databases.tenantScope(it, readOnly = false) } ?: return
            val name = ViewAsDirectory(scope.dataSource).person(record.targetUserId)?.name ?: "usuario"
            scope.dataSource.connection.use { tenant -> activity.writeRefused(tenant, record, name, key) }
        }
    }

    /**
     * Closes the observations that expired without anyone noticing (the app was closed, the person left): each one ends once (the record
     * says who closed it first), its session is revoked and the log gets view_as_ended with the reason "expired". Idempotent, so it may run
     * on every instance of the server. Returns how many it closed.
     */
    fun closeExpired(): Int {
        var closed = 0
        while (true) {
            val batch = runCatching { store.expiredOpen(CloseBatch) }.getOrNull().orEmpty()
            if (batch.isEmpty()) return closed
            batch.forEach { end(it, ViewAsRecord.Expired) }
            closed += batch.size
            // A batch that could not be closed (the same rows again) is left for the next run.
            if (batch.size < CloseBatch) return closed
            if (closed >= CloseBatch * 20) return closed
        }
    }

    /** Ends what the session [parentTokenHash] opened (it was closed or revoked). */
    fun endChildrenOf(parentTokenHash: String) {
        runCatching { store.openChildrenOf(parentTokenHash).forEach { end(it, ViewAsRecord.Revoked) } }
    }

    /** Ends what the server person [userId] has open (deactivated, or lost the permission). */
    fun endOpenOf(userId: UUID) {
        runCatching { store.openOf(userId).forEach { end(it, ViewAsRecord.Revoked) } }
    }

    private companion object {
        const val MaxRefusedRows = 20
        const val CloseBatch = 100
    }
}
