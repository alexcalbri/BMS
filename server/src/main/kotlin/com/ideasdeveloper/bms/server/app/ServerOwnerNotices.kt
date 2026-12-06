package com.ideasdeveloper.bms.server.app

import com.ideasdeveloper.bms.server.admins.ServerAudit
import com.ideasdeveloper.bms.server.activity.companyActivityRoutes
import com.ideasdeveloper.bms.server.assistant.assistantRoutes
import com.ideasdeveloper.bms.server.assistant.assistantServerRoutes
import com.ideasdeveloper.bms.server.admins.serverAdminRoutes
import com.ideasdeveloper.bms.sayHello
import com.ideasdeveloper.bms.server.auth.api.authRoutes
import com.ideasdeveloper.bms.server.auth.application.SessionService
import com.ideasdeveloper.bms.server.auth.infrastructure.database.ApplicationSessionRepository
import com.ideasdeveloper.bms.server.auth.infrastructure.database.ApplicationUserRepository
import com.ideasdeveloper.bms.server.auth.infrastructure.database.LoginDatabases
import com.ideasdeveloper.bms.server.auth.infrastructure.security.SessionTokenGenerator
import com.ideasdeveloper.bms.server.auth.api.accountProfileRoutes
import com.ideasdeveloper.bms.server.auth.api.passwordResetRoutes
import com.ideasdeveloper.bms.server.auth.api.twoFactorPolicyRoutes
import com.ideasdeveloper.bms.server.auth.api.twoFactorRoutes
import com.ideasdeveloper.bms.server.auth.api.twoFactorResetRoutes
import com.ideasdeveloper.bms.server.auth.api.twoFactorRecoveryLinkRoutes
import com.ideasdeveloper.bms.server.auth.application.AccountException
import com.ideasdeveloper.bms.server.auth.application.AccountPasswords
import com.ideasdeveloper.bms.server.auth.application.AccountService
import com.ideasdeveloper.bms.server.company.api.companyRoutes
import com.ideasdeveloper.bms.server.storage.StorageAdmin
import com.ideasdeveloper.bms.server.storage.storageRoutes
import com.ideasdeveloper.bms.server.company.application.CompanyProvisioningException
import com.ideasdeveloper.bms.server.company.application.CompanyProvisioningConfig
import com.ideasdeveloper.bms.server.company.application.CompanyProvisioningService
import com.ideasdeveloper.bms.server.company.application.CompanySelfService
import com.ideasdeveloper.bms.server.platform.coreupdate.CoreUpdateService
import com.ideasdeveloper.bms.server.platform.coreupdate.JdbcCoreUpdateStore
import com.ideasdeveloper.bms.server.platform.mcp.ServerMcpTools
import com.ideasdeveloper.bms.server.admins.ServerOwnerAuthorizer
import com.ideasdeveloper.bms.server.infrastructure.database.DatabaseFactory
import com.ideasdeveloper.bms.server.http.ClientAddresses
import com.ideasdeveloper.bms.server.http.PublicOrigin
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.PackageInstallQueue
import com.ideasdeveloper.bms.server.storage.CompanyFiles
import com.ideasdeveloper.bms.server.modules.ModuleDefinition
import com.ideasdeveloper.bms.server.modules.CustomerReferenceSource
import com.ideasdeveloper.bms.server.modules.ModuleJobScheduler
import com.ideasdeveloper.bms.server.modules.JdbcModuleUnsignedAuthorizationStore
import com.ideasdeveloper.bms.server.modules.ModulePackageBuilder
import com.ideasdeveloper.bms.server.modules.ModulePackageLoader
import com.ideasdeveloper.bms.server.modules.ModuleRequirements
import com.ideasdeveloper.bms.server.modules.ModuleRegistry
import com.ideasdeveloper.bms.server.modules.RemoteModuleCatalog
import com.ideasdeveloper.bms.server.modules.ServerMcpModuleId
import com.ideasdeveloper.bms.server.modules.ServerModule
import com.ideasdeveloper.bms.server.modules.ServerModuleProvider
import com.ideasdeveloper.bms.server.mail.SmtpSettings
import com.ideasdeveloper.bms.server.modules.moduleRoutes
import com.ideasdeveloper.bms.server.extensions.ExtensionActors
import com.ideasdeveloper.bms.server.extensions.ExtensionActorLookup
import com.ideasdeveloper.bms.server.extensions.ExtensionMcpTools
import com.ideasdeveloper.bms.server.extensions.packages.ExtensionManifestValidator
import com.ideasdeveloper.bms.server.extensions.packages.ExtensionPackageBuilder
import com.ideasdeveloper.bms.server.extensions.packages.ExtensionPackageService
import com.ideasdeveloper.bms.server.extensions.packages.ExtensionSignatureVerifier
import com.ideasdeveloper.bms.server.extensions.packages.JdbcExtensionPackageStore
import com.ideasdeveloper.bms.server.extensions.packages.JdbcUnsignedAuthorizationStore
import com.ideasdeveloper.bms.server.extensions.packages.RemoteExtensionCatalog
import com.ideasdeveloper.bms.server.extensions.packages.extensionPackageRoutes
import com.ideasdeveloper.bms.server.extensions.ExtensionConnections
import com.ideasdeveloper.bms.server.extensions.ExtensionNotifier
import com.ideasdeveloper.bms.server.extensions.ExtensionRegistry
import com.ideasdeveloper.bms.server.extensions.ExtensionService
import com.ideasdeveloper.bms.server.extensions.ExtensionStorage
import com.ideasdeveloper.bms.server.extensions.extensionRoutes
import com.ideasdeveloper.bms.server.security.MasterKeySecretBox
import com.ideasdeveloper.bms.server.security.SecretBox
import com.ideasdeveloper.bms.server.notifications.notificationRoutes
import com.ideasdeveloper.bms.server.i18n.installI18n
import com.ideasdeveloper.bms.server.i18n.tr
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.ratelimit.RateLimit
import kotlinx.coroutines.sync.withLock
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import java.util.ServiceLoader
import javax.sql.DataSource
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds

/** Notifications to the server owners. */
/**
 * A notification to every active server owner, in the server workspace (where their bell reads them); nothing when the
 * workspace does not exist yet. Used for integrity failures of the activity logs.
 */
internal fun notifyServerOwners(central: DataSource, access: ModuleAccessService, title: String, text: String) {
    val owners = central.connection.use { connection ->
        connection.prepareStatement(
            "SELECT owners.user_id FROM server_owners owners JOIN application_users users ON users.id = owners.user_id WHERE users.is_active"
        ).use { query -> query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getObject(1, java.util.UUID::class.java)) } } }
    }
    notifyServerPeople(central, access, owners, title, text)
}

/** A notification to each of [people], in the server workspace (where their bell reads them); nothing when the workspace does not exist yet. */
internal fun notifyServerPeople(central: DataSource, access: ModuleAccessService, people: List<java.util.UUID>, title: String, text: String) =
    notifyServerPeople(central, access::tenantConnectionForDatabase, access.notifications, people, title, text)

internal fun notifyServerPeople(
    central: DataSource, open: (String) -> java.sql.Connection?, notifications: com.ideasdeveloper.bms.server.notifications.NotificationService,
    people: List<java.util.UUID>, title: String, text: String,
) {
    if (people.isEmpty()) return
    val workspace = central.connection.use { connection ->
        connection.prepareStatement("SELECT database_name FROM companies WHERE is_server_workspace").use { query ->
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
    } ?: return
    open(workspace)?.use { tenant ->
        people.forEach { person ->
            notifications.notify(tenant, com.ideasdeveloper.bms.server.notifications.NewNotification(person, com.ideasdeveloper.bms.server.activity.CoreModuleId, title, text))
        }
    }
}

/**
 * The notice of the translator's monthly quota (TRADUCCION_FASES_FINALES.md F-A, N3): to the active server owners and the active administrators
 * with `server.translation.manage` whose scope covers [code]. Only the name of the company and the figures are in it: no text of clients.
 */
internal fun notifyTranslationQuota(
    central: DataSource, access: ModuleAccessService, code: String, threshold: com.ideasdeveloper.bms.server.translation.QuotaThreshold, used: Long, quota: Long,
) = notifyTranslationQuota(central, access::tenantConnectionForDatabase, access.notifications, code, threshold, used, quota)

internal fun notifyTranslationQuota(
    central: DataSource, open: (String) -> java.sql.Connection?, notifications: com.ideasdeveloper.bms.server.notifications.NotificationService,
    code: String, threshold: com.ideasdeveloper.bms.server.translation.QuotaThreshold, used: Long, quota: Long,
) {
    val (name, people) = central.connection.use { connection ->
        val companyName = connection.prepareStatement("SELECT name FROM companies WHERE code = ?").use { query ->
            query.setString(1, code)
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else code }
        }
        val ids = connection.prepareStatement(
            """
            SELECT o.user_id FROM server_owners o JOIN application_users u ON u.id = o.user_id WHERE u.is_active
            UNION
            SELECT a.user_id FROM server_admins a JOIN application_users u ON u.id = a.user_id
            JOIN server_admin_permissions p ON p.user_id = a.user_id AND p.permission = 'server.translation.manage'
            WHERE a.is_active AND u.is_active AND (a.all_companies OR EXISTS (SELECT 1 FROM server_admin_companies c WHERE c.user_id = a.user_id AND c.company_code = ?))
            """.trimIndent(),
        ).use { query ->
            query.setString(1, code)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getObject(1, java.util.UUID::class.java)) } }
        }
        companyName to ids
    }
    val title = when (threshold) {
        com.ideasdeveloper.bms.server.translation.QuotaThreshold.Warn80 -> tr("Traductor: {0} usó el 80 % de su cuota del mes", name)
        com.ideasdeveloper.bms.server.translation.QuotaThreshold.Exhausted -> tr("Traductor: {0} agotó su cuota del mes", name)
    }
    val text = tr("{0} de {1} caracteres. Sus textos esperan al mes que viene sin perderse; puedes darle más cuota en Traductor del servidor.", used, quota)
    notifyServerPeople(central, open, notifications, people, title, text)
}
