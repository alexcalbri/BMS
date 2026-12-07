package com.ideasdeveloper.bms.server.company.application

import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.install.ServerModuleInstaller
import com.ideasdeveloper.bms.server.admins.AuditActor
import com.ideasdeveloper.bms.server.auth.application.EmailChangeRule
import com.ideasdeveloper.bms.server.modules.PackageInstallQueue
import com.ideasdeveloper.bms.server.platform.ServerWorkspace
import com.ideasdeveloper.bms.server.storage.CompanyFiles
import com.ideasdeveloper.bms.server.security.ScramSha256
import com.ideasdeveloper.bms.server.company.api.ServerNameResponse
import com.ideasdeveloper.bms.server.auth.infrastructure.database.ServerNameSetting
import com.ideasdeveloper.bms.server.company.api.DuplicateOwnerRequest
import com.ideasdeveloper.bms.server.company.api.BusinessOwnerResponse
import com.ideasdeveloper.bms.server.company.api.UpdateBusinessOwnerRequest
import com.ideasdeveloper.bms.server.modules.SettingsCopy
import com.ideasdeveloper.bms.server.auth.infrastructure.database.TenantDatabaseConfig
import com.ideasdeveloper.bms.server.auth.application.UserProfileRules
import com.ideasdeveloper.bms.server.company.api.CreateCompanyRequest
import com.ideasdeveloper.bms.server.company.api.CreateCompanyResponse
import com.ideasdeveloper.bms.server.auth.infrastructure.database.LoginDatabases
import com.ideasdeveloper.bms.server.company.api.CompanyModuleResponse
import com.ideasdeveloper.bms.server.company.api.CompanySummaryResponse
import com.ideasdeveloper.bms.server.company.api.ServerModuleCatalogResponse
import com.ideasdeveloper.bms.server.company.api.ServerModuleResponse
import com.ideasdeveloper.bms.server.company.api.UpdateCompanyRequest
import com.ideasdeveloper.bms.server.modules.ModuleDefinition
import com.ideasdeveloper.bms.server.modules.ModuleRequirementGate
import com.ideasdeveloper.bms.server.app.BMSVersion
import com.ideasdeveloper.bms.server.modules.ModuleRegistry
import com.ideasdeveloper.bms.server.modules.RemoteModuleCatalog
import com.ideasdeveloper.bms.server.modules.RemoteModulePackage
import com.ideasdeveloper.bms.ModuleVersion
import com.ideasdeveloper.bms.server.i18n.I18n
import com.ideasdeveloper.bms.server.i18n.trIn
import com.ideasdeveloper.bms.server.modules.GitHubLocation
import com.ideasdeveloper.bms.server.modules.ModuleBuildException
import com.ideasdeveloper.bms.server.modules.ModulePackageBuilder
import com.ideasdeveloper.bms.server.modules.ModulePackageInspection
import com.ideasdeveloper.bms.server.modules.ModuleUnsignedAuthorizationResponse
import com.ideasdeveloper.bms.server.modules.ServerModule
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import org.postgresql.ds.PGSimpleDataSource
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import java.util.UUID
import javax.sql.DataSource
import kotlin.io.path.name

internal class ServerWorkspaceProvisioner(
    private val central: DataSource,
    private val config: CompanyProvisioningConfig,
    private val loginDatabases: LoginDatabases,
    private val tenantSchema: TenantSchemaProvisioner,
    private val tenantRuntimeConnection: (TenantDatabaseConfig) -> Connection,
    // Always ServerWorkspace.DatabaseName; the tests give one of their own.
    private val databaseName: String = ServerWorkspace.DatabaseName,
) {
    private val log = LoggerFactory.getLogger(CompanyProvisioningService::class.java)

    /**
     * Code of the server workspace, creating it with its own tenant database on first use. Its row in `companies` has an
     * owner group of its own (`owner_group` = its id, NOT NULL since control V008), so it never falls in a business owner's
     * group. One attempt at a time on the whole server (an advisory lock held on a control connection; the row is read again
     * once it is held), so an attempt never drops a database another one adopted or registered.
     *
     * A database left without a row by an earlier attempt (before Core 0.28.3 the insert always failed on that NOT NULL) is
     * adopted only if it is the expected one ([adoptionProblem], [tenantProblem]): its pending migrations are applied and
     * nothing is deleted; any other is refused, kept and audited (`server_workspace.adoption_refused`). A database created by
     * this attempt is dropped (`server_workspace.dropped`) if the row cannot be registered, unless the row is there after all.
     */
    fun ensureServerWorkspace(provisioningRole: String, actor: AuditActor): String {
        serverWorkspaceRow()?.let { return it.code }
        return central.connection.use { lock ->
            lock.prepareStatement("SELECT pg_advisory_lock(hashtextextended(?, 0))").use { it.setString(1, LockKey); it.execute() }
            try {
                serverWorkspaceRow()?.code ?: ensureLocked(provisioningRole, actor)
            } finally {
                runCatching { lock.prepareStatement("SELECT pg_advisory_unlock(hashtextextended(?, 0))").use { it.setString(1, LockKey); it.execute() } }
            }
        }
    }

    private fun ensureLocked(provisioningRole: String, actor: AuditActor): String {
        val code = ServerWorkspace.Code
        central.connection.use { connection ->
            if (connection.exists("companies", "code", code)) {
                throw CompanyProvisioningException(tr("Ya existe una empresa con el código {0}; cambia su código para crear el espacio del servidor.", code))
            }
            if (connection.exists("companies", "database_name", databaseName)) {
                throw CompanyProvisioningException(tr("La base de datos {0} ya es de otra empresa; no se puede usar para el espacio del servidor.", databaseName))
            }
        }
        var created = false
        var registered = false
        val tenantConfig = tenantSchema.tenantConfig(databaseName)
        try {
            tenantSchema.adminConnection(provisioningRole).use { admin ->
                admin.autoCommit = true
                if (admin.existsDatabase(databaseName)) {
                    adoptionProblem(admin)?.let { problem -> refuse(actor, problem) }
                    log.warn("Server workspace database {} exists without a company row: adopting it", databaseName)
                } else {
                    admin.createStatement().use { statement -> statement.executeUpdate("CREATE DATABASE ${quoteIdentifier(databaseName)}") }
                    created = true
                }
                // Also on an adopted database: the same grants, idempotent; any other role that could connect loses it.
                admin.createStatement().use { statement ->
                    statement.executeUpdate("REVOKE CONNECT ON DATABASE ${quoteIdentifier(databaseName)} FROM PUBLIC")
                    statement.executeUpdate("GRANT CONNECT ON DATABASE ${quoteIdentifier(databaseName)} TO ${quoteIdentifier(config.runtimeUser)}")
                    tenantSchema.grantProvisioningConnect(statement, databaseName)
                    if (!created) unexpectedConnect(admin).forEach { role -> statement.executeUpdate("REVOKE CONNECT ON DATABASE ${quoteIdentifier(databaseName)} FROM ${if (role == "PUBLIC") role else quoteIdentifier(role)}") }
                }
                if (!created) unexpectedConnect(admin).takeIf { it.isNotEmpty() }?.let { roles ->
                    refuse(actor, tr("otros roles pueden conectarse a ella ({0}) y no se les pudo quitar.", roles.joinToString()))
                }
            }
            tenantSchema.tenantAdminConnection(tenantConfig.jdbcUrl, provisioningRole).use { tenant ->
                if (!created) tenantProblem(tenant)?.let { problem -> refuse(actor, problem) }
                tenantSchema.applyTenantCoreMigrations(tenant)
                tenantSchema.applyBaseModuleMigrations(tenant)
                tenantSchema.grantTenantPermissions(tenant, ownerUsername = null)
            }
            central.connection.use { connection ->
                connection.autoCommit = false
                try {
                    insertRow(connection, code, databaseName)
                    insertAudit(connection, actor, "server_workspace.created", code, null, auditDetails("databaseName" to databaseName, "adopted" to !created))
                    connection.commit()
                    registered = true
                } catch (failure: Exception) {
                    runCatching { connection.rollback() }
                    // Registered by someone else meanwhile: that row is the answer.
                    if (failure is java.sql.SQLException) serverWorkspaceRowStrict()?.let { registeredCode ->
                        registered = true
                        return registeredCode
                    }
                    throw failure
                } finally {
                    connection.autoCommit = true
                }
            }
        } catch (failure: Throwable) {
            if (created && !registered) dropCreated(provisioningRole, actor, code)
            else if (!registered) log.error("Server workspace database {} kept without a company row; a new attempt may adopt it", databaseName)
            if (failure is java.sql.SQLException) {
                log.error("Server workspace could not be created", failure)
                throw CompanyProvisioningException(tr("No se pudo crear la empresa del servidor: {0}", failure.sqlState ?: failure.javaClass.simpleName))
            }
            throw failure
        }
        loginDatabases.registerTenant(tenantConfig)
        log.info("Server workspace {} in database {}", if (created) "created" else "adopted", databaseName)
        return code
    }

    // Refuses to adopt the existing database: audited and logged; the database is kept as it is.
    private fun refuse(actor: AuditActor, problem: String): Nothing {
        log.error("Server workspace database {} exists without a company row and is not adopted: {}", databaseName, problem)
        runCatching {
            central.connection.use { insertAudit(it, actor, "server_workspace.adoption_refused", ServerWorkspace.Code, null, auditDetails("databaseName" to databaseName, "reason" to problem)) }
        }.onFailure { log.error("Could not audit the refused adoption of {}", databaseName, it) }
        throw CompanyProvisioningException(tr("La base de datos {0} ya existe y no se puede adoptar: {1}", databaseName, problem))
    }

    private fun insertRow(connection: Connection, code: String, databaseName: String) {
        val id = UUID.randomUUID()
        connection.prepareStatement(
            """
            INSERT INTO companies (
                id, code, name, logo_url, primary_color, secondary_color, accent_color, database_name, is_active, is_server_workspace, owner_group
            ) VALUES (?, ?, ?, NULL, '#667EEA', '#764BA2', '#FFFFFF', ?, TRUE, TRUE, ?)
            """.trimIndent()
        ).use { insert ->
            insert.setObject(1, id)
            insert.setString(2, code)
            insert.setString(3, ServerWorkspace.Name)
            insert.setString(4, databaseName)
            // Its own group: no business owner's company shares it.
            insert.setObject(5, id)
            insert.executeUpdate()
        }
    }

    // Why the existing database is not the one an earlier attempt left (null: it is): it must be owned by the role this
    // connection acts as (the provisioning role, which created it).
    private fun adoptionProblem(admin: Connection): String? =
        admin.prepareStatement("SELECT pg_get_userbyid(datdba), current_user FROM pg_database WHERE datname = ?").use { query ->
            query.setString(1, databaseName)
            query.executeQuery().use { rows ->
                if (!rows.next()) return@use tr("no se pudo leer.")
                val owner = rows.getString(1)
                val current = rows.getString(2)
                if (owner == current) null
                else tr("su dueño es el rol {0} y no {1}, el que crea las empresas. Si es la base que dejó un intento anterior, pásala a ese rol (ALTER DATABASE {2} OWNER TO {1}) y vuelve a intentarlo; si no, renómbrala o bórrala.", owner, current, databaseName)
            }
        }

    // Roles other than the expected ones (its owner, the runtime role and the provisioning login) that may connect to it.
    private fun unexpectedConnect(admin: Connection): List<String> =
        admin.prepareStatement(
            """
            SELECT DISTINCT CASE WHEN acl.grantee = 0 THEN 'PUBLIC' ELSE pg_get_userbyid(acl.grantee) END
            FROM pg_database d, aclexplode(d.datacl) acl
            WHERE d.datname = ? AND acl.privilege_type = 'CONNECT' AND acl.grantee <> d.datdba
            """.trimIndent()
        ).use { query ->
            query.setString(1, databaseName)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }.filter { it != config.runtimeUser && it != config.adminUser }

    /**
     * Inside the database: nothing, or only what BMS migrations leave and no data. Every relation must be in `public` and
     * belong to the role this connection acts as (pg_class, so objects of other roles and schemas count too); with any,
     * `schema_migrations` must be there and the business owner, users, sessions and customers empty.
     */
    private fun tenantProblem(tenant: Connection): String? {
        val relations = tenant.prepareStatement(
            """
            SELECT n.nspname, c.relname, pg_get_userbyid(c.relowner) = current_user
            FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname NOT IN ('pg_catalog', 'information_schema') AND n.nspname NOT LIKE 'pg\_toast%' AND n.nspname NOT LIKE 'pg\_temp\_%'
            """.trimIndent()
        ).use { query ->
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(Triple(rows.getString(1), rows.getString(2), rows.getBoolean(3))) } }
        }
        if (relations.isEmpty()) return null
        if (relations.any { it.first != "public" }) return tr("tiene objetos fuera del esquema public.")
        if (relations.any { !it.third }) return tr("tiene objetos de otro rol.")
        val tables = relations.map { it.second }.toSet()
        if ("schema_migrations" !in tables) return tr("tiene tablas que no son de BMS.")
        val filled = listOf("business_owner", "application_users", "application_sessions", "customers").filter { it in tables }.filter { table ->
            tenant.createStatement().use { it.executeQuery("SELECT EXISTS (SELECT 1 FROM ${quoteIdentifier(table)})").use { rows -> rows.next() && rows.getBoolean(1) } }
        }
        return if (filled.isEmpty()) null else tr("tiene datos ({0}); solo se adopta una base vacía o recién migrada.", filled.joinToString())
    }

    // Drops the database this attempt created, unless the row is there after all (an uncertain commit) or that cannot be read.
    private fun dropCreated(provisioningRole: String, actor: AuditActor, code: String) {
        val registered = runCatching { serverWorkspaceRowStrict() != null || central.connection.use { it.exists("companies", "database_name", databaseName) } }
            .getOrElse { check ->
                log.error("Could not check whether the server workspace {} was registered; its database {} is kept", code, databaseName, check)
                true
            }
        if (registered) {
            log.error("Server workspace {} is registered despite the failure; its database {} is kept", code, databaseName)
            return
        }
        runCatching {
            tenantSchema.adminConnection(provisioningRole).use { admin ->
                admin.autoCommit = true
                admin.createStatement().use { statement -> dropDatabaseForced(statement, databaseName, config.runtimeUser) }
            }
        }.onSuccess {
            log.warn("Server workspace database {} dropped: its row could not be registered", databaseName)
            runCatching { central.connection.use { insertAudit(it, actor, "server_workspace.dropped", code, null, auditDetails("databaseName" to databaseName)) } }
                .onFailure { log.error("Could not audit the drop of {}", databaseName, it) }
        }.onFailure { log.error("Could not drop the incomplete server workspace database {}; a new attempt may adopt it", databaseName, it) }
    }

    private fun serverWorkspaceRowStrict(): String? = central.connection.use { connection ->
        connection.prepareStatement("SELECT code FROM companies WHERE is_server_workspace").use { query ->
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
    }

    fun serverWorkspaceRow(): CompanyRow? = try {
        central.connection.use { connection ->
            connection.prepareStatement(
                "SELECT code, name, logo_url, primary_color, secondary_color, accent_color, database_name, is_active FROM companies WHERE is_server_workspace"
            ).use { query ->
                query.executeQuery().use { rows ->
                    if (!rows.next()) null else CompanyRow(
                        code = rows.getString("code"),
                        name = rows.getString("name"),
                        logoUrl = rows.getString("logo_url"),
                        primaryColor = rows.getString("primary_color"),
                        secondaryColor = rows.getString("secondary_color"),
                        accentColor = rows.getString("accent_color"),
                        databaseName = rows.getString("database_name"),
                        isActive = rows.getBoolean("is_active"),
                    )
                }
            }
        }
    } catch (_: java.sql.SQLException) {
        // Before control migration V006 there is no workspace column.
        null
    }

    // Modules enabled in the server workspace, or null when it does not exist yet.
    fun serverWorkspaceModules(): Set<String>? {
        val workspace = serverWorkspaceRow() ?: return null
        val tenant = loginDatabases.tenantConfig(workspace.databaseName) ?: return emptySet()
        return tenantRuntimeConnection(tenant).use { connection ->
            connection.prepareStatement("SELECT module_id FROM tenant_modules WHERE status = 'enabled'").use { query ->
                query.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
            }
        }
    }

    fun rejectServerWorkspace(companyCode: String) {
        if (companyCode == ServerWorkspace.Code && serverWorkspaceRow()?.code == companyCode) {
            throw CompanyProvisioningException(tr("El espacio del servidor no se administra como una empresa."))
        }
    }

    private fun insertAudit(
        connection: Connection,
        actor: AuditActor,
        action: String,
        companyCode: String?,
        moduleId: String?,
        details: String,
    ) = ProvisioningAudit.insert(connection, actor, action, companyCode, moduleId, details)

    private companion object {
        // One creation of the server workspace at a time on the whole server (pg_advisory_lock on the control database).
        const val LockKey = "server-workspace/create"
    }
}
