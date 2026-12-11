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
import com.ideasdeveloper.bms.server.mail.LocalRelayFrom
import com.ideasdeveloper.bms.server.mail.LocalRelayLimiter
import com.ideasdeveloper.bms.server.mail.MailSender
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

/** Settings the server reads from its configuration. */
/** CORE_UPDATE_REQUIRE_APPROVED_COMMIT: on unless it says false (review item 7). */
internal fun coreUpdateRequiresApprovedCommit(value: String?): Boolean = value?.trim()?.equals("false", ignoreCase = true) != true

/**
 * El correo del servidor, en dos niveles: el SMTP externo (`SMTP_*`) si sirve; si no, el rele local del propio servidor
 * (`MAIL_LOCAL_ENABLED=true` con `MAIL_LOCAL_FROM` = no-reply@<dominio>); si no, null. Con `SMTP_HOST` el rele local nunca se usa.
 * Se lee una vez al arrancar: cambiarlo exige reiniciar.
 */
internal fun Application.serverMailSettings(): SmtpSettings? {
    fun value(key: String) = environment.config.propertyOrNull("mail.$key")?.getString()?.trim().orEmpty()
    val external = SmtpSettings(
        host = value("host"),
        port = value("port").toIntOrNull() ?: 587,
        username = value("username"),
        password = environment.config.propertyOrNull("mail.password")?.getString().orEmpty(),
        from = value("from"),
        security = value("security").ifBlank { "starttls" },
        // SMTP del servidor (lo configura el dueno del servidor): se permite un relay local o interno,
        // a diferencia del SMTP por empresa que valida el host contra redes privadas (anti-SSRF).
        trusted = true,
    )
    if (external.isUsable) return external
    // Sin MAIL_LOCAL_ENABLED (ausente) o con algo distinto de "true" el rele local esta apagado.
    val enabled = value("local.enabled").equals("true", ignoreCase = true)
    return LocalRelayFrom.settings(enabled && value("host").isEmpty(), value("local.from"))
}

/** Aplica `MAIL_LOCAL_LIMITS` (opcional) a los contadores del rele local; se llama una vez al arrancar. */
internal fun Application.configureLocalRelayLimits() {
    MailSender.localRelayLimiter = LocalRelayLimiter.parse(environment.config.propertyOrNull("mail.local.limits")?.getString())
}

internal fun Application.companyProvisioningConfig(): CompanyProvisioningConfig {
    val databaseUrl = environment.config.property("database.url").getString()
    val runtimeUser = environment.config.property("database.user").getString()
    val runtimePassword = environment.config.property("database.password").getString()
    return CompanyProvisioningConfig(
        administrationJdbcUrl = environment.config.propertyOrNull("provisioning.administrationJdbcUrl")?.getString()
            ?: databaseUrl,
        runtimeUser = runtimeUser,
        runtimePassword = runtimePassword,
        tenantJdbcUrlPrefix = environment.config.propertyOrNull("provisioning.tenantJdbcUrlPrefix")?.getString()
            ?: databaseUrl.substringBeforeLast('/') + "/",
        migrationsRoot = environment.config.propertyOrNull("provisioning.migrationsRoot")?.getString()
            ?: ".",
        // Separate login for provisioning (DB_PROVISIONING_USER/PASSWORD, written by install.sh and update.sh).
        provisioningUser = environment.config.propertyOrNull("provisioning.user")?.getString()?.trim()?.takeIf { it.isNotEmpty() },
        provisioningPassword = environment.config.propertyOrNull("provisioning.password")?.getString(),
    )
}
