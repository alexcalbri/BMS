package com.ideasdeveloper.bms.server.modules

import com.ideasdeveloper.bms.server.platform.ServerWorkspace
import com.ideasdeveloper.bms.server.auth.application.OwnerAccountMatch
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

/**
 * The bodies of the [ModuleAccessService] methods that reach beyond the caller's own company (the assistant's Server mode,
 * a business owner in another company of the group), kept apart so the service stays within its size (ARCHITECTURE.md 16).
 * Only [ModuleAccessService] calls them (the public signatures live there), but [groupOwnerReach], the assistant's catalog.
 */
internal object ServerLevelAccess {
    /**
     * The server owner at server level, in no company (the Server mode of the in-app assistant, Core 0.27.0): only the
     * server's own tools are usable ([UserModuleAccess.permissions] gives them to a server owner; no module is enabled).
     * Null when the user is no longer an active server owner ([activeOwner], read now by the caller).
     */
    fun of(service: ModuleAccessService, userId: UUID, activeOwner: Boolean, installed: (String) -> Boolean): UserModuleAccess? {
        if (!activeOwner) return null
        return UserModuleAccess(
            ServerWorkspace.Code, userId, businessOwner = true, serverOwner = true, granted = emptySet(), emptySet(),
            actorResolver = { service.serverPersonActor(userId, ServerWorkspace.Code) }, installed = installed,
        )
    }

    /**
     * A connection of its own to the control database [central], NOT from the pool: the caller closes it and it is gone
     * (physically), so nothing it did to its session can reach the next borrower. For the confirmation previews of the
     * assistant's Server mode.
     */
    fun dedicated(central: DataSource): Connection {
        com.ideasdeveloper.bms.server.viewas.ViewAsContext.requireNotObserving("abrir una conexion propia")
        // The server's pool: a new physical connection with its settings. Any other data source (tests) hands out unpooled ones.
        val connection = when (central) {
            is com.zaxxer.hikari.HikariDataSource -> java.sql.DriverManager.getConnection(central.jdbcUrl, central.username, central.password)
            else -> central.connection
        }
        try {
            connection.createStatement().use { it.execute("SET search_path TO public") }
        } catch (failure: Exception) {
            runCatching { connection.close() }
            throw failure
        }
        return connection
    }

    /** The body of [ModuleAccessService.groupOwnerAccess] once both codes are well formed and different. */
    fun groupOwner(
        service: ModuleAccessService, fromTenant: Connection, fromCode: String, fromUserId: UUID, toCode: String, closeOrigin: Boolean,
    ): Pair<Connection, UserModuleAccess>? {
        val fromOwner = OwnerGroupScope.activeBusinessOwner(fromTenant)?.takeIf { it.id == fromUserId } ?: return null
        val fromAccount = OwnerAccountMatch.ownerAccount(fromTenant) ?: return null
        if (service.ownerGroupCompanies(fromCode).none { it.code == toCode }) return null
        if (closeOrigin) fromTenant.close()
        val tenant = service.tenantConnectionForCompany(toCode) ?: return null
        val granted = try {
            // The group alone is not enough: the same owner email and the same account now (a company linked by mistake or whose owner changed is out).
            OwnerGroupScope.activeBusinessOwner(tenant)
                ?.takeIf { OwnerGroupScope.sameOwner(fromOwner, it) && OwnerAccountMatch.ownerAccount(tenant)?.let { to -> OwnerAccountMatch.sameAccount(fromAccount, to) } == true }
                ?.let { owner -> service.userAccess(tenant, toCode, owner.id, serverOwner = false) }
                ?.takeIf { it.businessOwner }
        } catch (failure: Exception) {
            tenant.close()
            throw failure
        }
        if (granted == null) return null.also { tenant.close() }
        return tenant to granted
    }

    /**
     * The companies of the owner group the business owner [fromUserId] of [fromCode] reaches now ([groupOwner]'s rule), at most
     * [limit], with the modules enabled in each: what the assistant offers (Core 0.28.2). The origin and the group are read once
     * and the origin's connection is closed before any other company's is asked for; one target connection at a time.
     */
    fun groupOwnerReach(service: ModuleAccessService, fromCode: String, fromUserId: UUID, limit: Int): List<Pair<GroupCompany, Set<String>>> {
        val (fromOwner, fromAccount) = service.tenantConnectionForCompany(fromCode)?.use { origin ->
            val owner = OwnerGroupScope.activeBusinessOwner(origin)?.takeIf { it.id == fromUserId } ?: return emptyList()
            owner to (OwnerAccountMatch.ownerAccount(origin) ?: return emptyList())
        } ?: return emptyList()
        return service.ownerGroupCompanies(fromCode).filter { it.code != fromCode }.take(limit).mapNotNull { company ->
            service.tenantConnectionForCompany(company.code)?.use { tenant ->
                OwnerGroupScope.activeBusinessOwner(tenant)
                    ?.takeIf { OwnerGroupScope.sameOwner(fromOwner, it) && OwnerAccountMatch.ownerAccount(tenant)?.let { to -> OwnerAccountMatch.sameAccount(fromAccount, to) } == true }
                    ?.let { owner -> service.userAccess(tenant, company.code, owner.id, serverOwner = false) }
                    ?.takeIf { it.businessOwner }
                    ?.let { company to it.enabledModuleIds() }
            }
        }
    }
}
