// Extensions per company: the service (list, install, configure, enable, disable, uninstall), its group operations
// (linked companies: apply, uninstall, retry) and the schema sync of every extension per company.

package com.ideasdeveloper.bms.server.extensions

import com.ideasdeveloper.bms.server.admins.AuditActor
import com.ideasdeveloper.bms.server.i18n.I18n
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.i18n.trIn
import com.ideasdeveloper.bms.server.notifications.NotificationText
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.ModuleRegistry
import com.ideasdeveloper.bms.server.security.SecretBox
import com.ideasdeveloper.bms.server.security.SecretsUnavailableException
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

/** Writes provisioning_audit_log (CompanyProvisioningService.insertAudit); details is a JSON object. */
typealias ExtensionAuditor = (actor: AuditActor, action: String, companyCode: String?, moduleId: String?, details: String) -> Unit

/**
 * Extensions per company (PLAN_CAMBIOS_2.md 11.3): list, install, configure, enable, disable,
 * uninstall, mark incompatible and apply to the companies of a linked group. Methods use blocking
 * JDBC; call them from Dispatchers.IO. Secrets are sealed on write and never returned.
 */
class ExtensionService(
    private val connections: ExtensionConnections,
    private val storage: ExtensionStorage,
    private val registry: ExtensionRegistry,
    private val modules: ModuleRegistry,
    private val notifier: ExtensionNotifier,
    private val auditor: ExtensionAuditor,
    private val clock: () -> Instant = Instant::now,
    private val migrationRunner: ExtensionMigrationRunner = ExtensionMigrationRunner { _, _ -> },
    private val operations: ExtensionOperationStore = JdbcExtensionOperationStore(connections),
) {
    private val log = LoggerFactory.getLogger(ExtensionService::class.java)
    private val secretBox: SecretBox get() = storage.secrets
    private val groupOperations = ExtensionGroupOperations(this, connections, storage, modules, operations)
    private val schemaSync = ExtensionSchemaSync(this, connections, storage, registry, clock, migrationRunner)

    // ── Company extensions ──

    fun list(companyCode: String, actor: ExtensionActor): ExtensionListResponse {
        authorize(actor, companyCode)
        return withTenant(companyCode) { tenant ->
            val rows = storage.rows(tenant)
            val problems = storage.schemaRows(tenant).associate { it.row.extensionId to it.schemaError }
            val enabledModules = enabledModules(tenant)
            val extensions = registry.all.filter { modules.isInstalled(it.manifest.module) }.map { extension ->
                val manifest = extension.manifest
                val row = rows[manifest.id]?.takeIf { it.status != ExtensionStatus.Removed }
                val views = if (row != null) settingViews(tenant, manifest) else emptyList()
                ExtensionSummary(
                    id = manifest.id,
                    module = manifest.module,
                    displayName = trIn(I18n.extensionNamespace(manifest.id), manifest.displayName),
                    description = trIn(I18n.extensionNamespace(manifest.id), manifest.description),
                    version = manifest.version,
                    minModuleVersion = manifest.minModuleVersion,
                    sourceType = manifest.source.type,
                    permissions = manifest.permissions,
                    uninstallOptions = manifest.uninstall.options.map { it.copy(label = trIn(I18n.extensionNamespace(manifest.id), it.label)) },
                    status = row?.status,
                    moduleInstalled = true,
                    moduleEnabled = manifest.module in enabledModules,
                    compatible = compatible(manifest),
                    settings = views,
                    missingRequired = if (row != null) missingRequired(manifest, views) else emptyList(),
                    problem = if (row != null) problems[manifest.id] else null,
                )
            }
            ExtensionListResponse(companyCode, extensions)
        }
    }

    fun install(companyCode: String, extensionId: String, actor: ExtensionActor): ExtensionSummary {
        authorize(actor, companyCode)
        val extension = requireExtension(extensionId)
        installOne(companyCode, extension, actor)
        audit(actor.audit, "extension.install", companyCode, extension.manifest.module, details("extension" to extensionId))
        return summary(companyCode, extension)
    }

    fun configure(companyCode: String, extensionId: String, values: Map<String, String>, actor: ExtensionActor): ExtensionSummary {
        authorize(actor, companyCode)
        val extension = requireExtension(extensionId)
        val manifest = extension.manifest
        val definitions = manifest.settings.associateBy { it.key }
        values.keys.firstOrNull { it !in definitions }?.let {
            throw ExtensionException("unknown_setting", tr("El ajuste '{0}' no existe en esta extensión.", it), ExtensionException.Kind.BadRequest)
        }
        // A secret sent back as the mask means "unchanged".
        val changes = values.filterNot { (key, value) -> definitions.getValue(key).secret && value == SecretBox.Mask }
        if (changes.any { (key, value) -> definitions.getValue(key).secret && value.isNotEmpty() } && !secretBox.available) {
            throw ExtensionException("SECRETS_UNAVAILABLE", tr("El servidor no tiene BMS_MASTER_KEY configurada: no se pueden guardar secretos."), ExtensionException.Kind.Unavailable)
        }
        withTenant(companyCode) { tenant ->
            try {
                tenant.inTransaction {
                    // The row stays locked until the commit, so a concurrent uninstall or enable waits.
                    val row = requireLocked(tenant, extensionId)
                    val current = storage.settings(tenant, extensionId).all(includeSecrets = true)
                    val merged = current.toMutableMap().also { map ->
                        changes.forEach { (key, value) -> if (value.isEmpty()) map.remove(key) else map[key] = value }
                    }
                    extension.validateSettings(merged)?.let { throw ExtensionException("invalid_settings", it, ExtensionException.Kind.BadRequest) }
                    if (row.status == ExtensionStatus.Enabled) {
                        manifest.settings.firstOrNull { it.required && merged[it.key].isNullOrBlank() }?.let {
                            throw ExtensionException("missing_required_settings", tr("El ajuste '{0}' es obligatorio mientras la extensión está activa.", it.key), ExtensionException.Kind.BadRequest)
                        }
                    }
                    changes.forEach { (key, value) ->
                        if (value.isEmpty()) storage.deleteSetting(tenant, extensionId, key)
                        else storage.putSetting(tenant, extensionId, key, value, definitions.getValue(key).secret)
                    }
                    recordActivity(
                        tenant, actor, extension, com.ideasdeveloper.bms.server.activity.ActivityActions.SettingsChanged,
                        "Cambio los ajustes de la extension ${manifest.displayName}.",
                        changes.keys.sorted().map { key ->
                            val definition = definitions.getValue(key)
                            // Only settings the manifest marks as plain show their values (and even then not when they look secret).
                            if (!definition.valueLoggable) com.ideasdeveloper.bms.server.activity.ActivityChange.secret(key, definition.label)
                            else com.ideasdeveloper.bms.server.activity.ActivityChange.of(key, definition.label, current[key], merged[key])
                        },
                    )
                }
            } catch (_: SecretsUnavailableException) {
                throw ExtensionException("SECRETS_UNAVAILABLE", tr("El servidor no tiene BMS_MASTER_KEY configurada: no se pueden guardar secretos."), ExtensionException.Kind.Unavailable)
            }
        }
        // Only the names of the changed settings are recorded, never their values.
        audit(actor.audit, "extension.configure", companyCode, manifest.module, details("extension" to extensionId, keys = changes.keys.sorted()))
        return summary(companyCode, extension)
    }

    fun enable(companyCode: String, extensionId: String, actor: ExtensionActor): ExtensionSummary {
        authorize(actor, companyCode)
        val extension = requireExtension(extensionId)
        enableOne(companyCode, extension, actor)
        audit(actor.audit, "extension.enable", companyCode, extension.manifest.module, details("extension" to extensionId))
        return summary(companyCode, extension)
    }

    fun disable(companyCode: String, extensionId: String, actor: ExtensionActor): ExtensionSummary {
        authorize(actor, companyCode)
        val extension = requireExtension(extensionId)
        withTenant(companyCode) { tenant ->
            tenant.inTransaction {
                val row = requireLocked(tenant, extensionId)
                if (row.status != ExtensionStatus.Disabled) {
                    ExtensionLifecycle.require(row.status, ExtensionStatus.Disabled)
                    setStatus(tenant, extensionId, ExtensionStatus.Disabled)
                    recordActivity(tenant, actor, extension, com.ideasdeveloper.bms.server.activity.ActivityActions.Disabled, "Desactivo la extension ${extension.manifest.displayName}.")
                }
            }
        }
        audit(actor.audit, "extension.disable", companyCode, extension.manifest.module, details("extension" to extensionId))
        return summary(companyCode, extension)
    }

    /** What an uninstall would do in the company; reads only. */
    fun uninstallPreview(companyCode: String, extensionId: String, actor: ExtensionActor): UninstallPreviewResponse {
        authorize(actor, companyCode)
        val extension = requireExtension(extensionId)
        return withTenant(companyCode) { tenant ->
            requireInstalled(tenant, extensionId)
            tenant.isReadOnly = true
            UninstallPreviewResponse(extensionId, companyCode, previewItems(tenant, companyCode, extension), UninstallChoices.views(extension.manifest.uninstall.options, I18n.extensionNamespace(extension.manifest.id)))
        }
    }

    fun uninstall(companyCode: String, extensionId: String, answers: Map<String, String>, actor: ExtensionActor) {
        authorize(actor, companyCode)
        val extension = requireExtension(extensionId)
        val choices = UninstallChoices.resolve(extension.manifest.uninstall.options, answers)
        uninstallOne(companyCode, extension, choices, actor)
        audit(actor.audit, "extension.uninstall", companyCode, extension.manifest.module, details("extension" to extensionId, choices = choices))
    }

    /**
     * After a module update: every extension of [moduleId] whose minimum is above [newVersion]
     * becomes incompatible in each company and the business owner is told. Returns how many
     * company/extension pairs changed. A company that fails is logged and skipped.
     */
    fun markIncompatible(moduleId: String, newVersion: String): Int {
        val baseline = modules.extensionApiSince(moduleId)
        val affected = registry.forModule(moduleId).filterNot { ExtensionLifecycle.isCompatible(it.manifest.minModuleVersion, newVersion, baseline) }
        if (affected.isEmpty()) return 0
        var changed = 0
        for (company in activeCompanyCodes()) {
            try {
                val tenant = connections.tenant(company) ?: continue
                tenant.use {
                    val rows = storage.rows(it)
                    for (extension in affected) {
                        val row = rows[extension.manifest.id] ?: continue
                        if (row.status !in setOf(ExtensionStatus.Installed, ExtensionStatus.Enabled, ExtensionStatus.Disabled)) continue
                        suspendAsIncompatible(it, row)
                        changed++
                        notifyBusinessOwner(it, moduleId) {
                            NotificationText(
                                tr("Extensión incompatible: {0}", trIn(I18n.extensionNamespace(extension.manifest.id), extension.manifest.displayName)),
                                if (ExtensionLifecycle.isCompatible(extension.manifest.minModuleVersion, newVersion)) {
                                    // The module is new enough, but its extension API changed after the version the extension was written for.
                                    tr("La API de extensiones del módulo cambió en la versión {0} y la extensión se escribió para la {1}. Está desactivada hasta que se instale una versión compatible.", baseline, extension.manifest.minModuleVersion)
                                } else {
                                    tr("El módulo ahora es la versión {0} y la extensión necesita {1}. Está desactivada hasta que se instale una versión compatible.", newVersion, extension.manifest.minModuleVersion)
                                },
                            )
                        }
                        audit(AuditActor.system(), "extension.incompatible", company, moduleId, details("extension" to row.extensionId, "moduleVersion" to newVersion))
                    }
                }
            } catch (failure: Exception) {
                log.warn("Extensions of company {} not checked after updating module {}: {}", company, moduleId, failure.message)
            }
        }
        return changed
    }

    // ── Schema of each extension per company (EXTENSIONS.md, Updating a package) ──

    /** What one [syncSchemas] did: rows brought to the loaded version, rows suspended, companies it could not read. */
    data class SchemaSyncReport(val updated: Int, val suspended: Int, val unreachable: List<String>)

    /**
     * Brings the schema of every loaded extension to its loaded version in each active company where it is installed (any
     * status but removed, whether or not its module is enabled there). Updating a package (or a module with bundled
     * extensions, or the Core) only replaces the code; this applies the new version's migrations through the provisioning
     * login and then records the version in tenant_extensions. Until then the gate and ExtensionAccess treat the row as
     * incompatible. A company where the migrations fail gets the extension suspended (status incompatible, the error and
     * the previous status kept in tenant V017, its business owner told, one log line); the others go on. Runs at startup
     * after the module migrations, before the module jobs, and then every hour: a suspended row is retried each time
     * and gets its previous status back once its migrations apply. Never throws.
     */
    fun syncSchemas(): SchemaSyncReport = schemaSync.syncSchemas()

    // ── Linked groups ──

    fun group(companyCode: String, actor: ExtensionActor): GroupResponse = groupOperations.group(companyCode, actor)

    /** Server owner: puts [companyCode] in the group of [targetCode]; both need the same business owner email. */
    fun linkGroup(companyCode: String, targetCode: String, actor: ExtensionActor): GroupResponse = groupOperations.linkGroup(companyCode, targetCode, actor)

    fun unlinkGroup(companyCode: String, actor: ExtensionActor): GroupResponse = groupOperations.unlinkGroup(companyCode, actor)

    /** Server owner: accepts the current business owner email of a suspended company and lifts the suspension. */
    fun reviewSuspension(companyCode: String, actor: ExtensionActor): GroupResponse = groupOperations.reviewSuspension(companyCode, actor)

    /**
     * Records the business owner email of a company as its group baseline (call it when a company is
     * created in a group or linked). A company with no baseline yet gets one on its first check.
     */
    fun recordGroupOwner(companyCode: String) = groupOperations.recordGroupOwner(companyCode)

    /**
     * Compares the business owner email of the company now with the one recorded for its group and
     * suspends it in its group when they differ. True when the company may take part in group
     * operations. Call it before every apply.
     */
    fun checkGroupOwner(companyCode: String): Boolean = groupOperations.checkGroupOwner(companyCode)

    fun previewGroupOperation(sourceCompany: String, extensionId: String, request: GroupOperationRequest, actor: ExtensionActor): GroupOperationPreview = groupOperations.previewGroupOperation(sourceCompany, extensionId, request, actor)

    /** Runs the operation on each target in its own transaction; a failed target does not stop the others. */
    fun applyToGroup(sourceCompany: String, extensionId: String, request: GroupOperationRequest, actor: ExtensionActor): GroupOperationResult = groupOperations.applyToGroup(sourceCompany, extensionId, request, actor)

    /** Retries only the failed targets of an operation, inside that same operation. */
    fun retryFailed(sourceCompany: String, extensionId: String, operationId: Long, request: GroupOperationRequest, actor: ExtensionActor): GroupOperationResult = groupOperations.retryFailed(sourceCompany, extensionId, operationId, request, actor)

    /**
     * Call it at startup: operations a restart left running end as failed, and their pending targets
     * as failed ("interrumpida"), so the actor can retry them. Returns how many operations it closed.
     */
    fun recoverInterrupted(): Int = groupOperations.recoverInterrupted()

    fun result(operationId: Long): GroupOperationResult = groupOperations.result(operationId)

    // ── Steps shared by single-company and group operations ──

    internal fun installOne(companyCode: String, extension: ServerExtension, actor: ExtensionActor?) {
        val manifest = extension.manifest
        if (!modules.isInstalled(manifest.module)) {
            throw ExtensionException("module_not_installed", tr("El módulo {0} no está instalado en el servidor.", manifest.module))
        }
        if (!compatible(manifest)) {
            throw ExtensionException("extension_incompatible", tr("La extensión necesita el módulo {0} {1} o superior.", manifest.module, requiredModuleVersion(manifest)))
        }
        withTenant(companyCode) { tenant ->
            if (manifest.module !in enabledModules(tenant)) {
                throw ExtensionException("module_disabled", tr("El módulo {0} no está activo en la empresa.", manifest.module))
            }
            // Installing again is harmless: pending migrations still run, the state is kept (and the row records that the
            // company's schema is now at this version).
            migrationRunner.run(companyCode, extension)
            tenant.inTransaction {
                val row = storage.rowForUpdate(tenant, manifest.id)
                if (row != null && row.status != ExtensionStatus.Removed) {
                    schemaSync.markSchemaCurrent(tenant, extension)
                    return@inTransaction
                }
                ExtensionLifecycle.require(row?.status, ExtensionStatus.Installed)
                // Only a removed row is overwritten: an enabled extension is never taken back to "installed".
                tenant.prepareStatement(
                    """
                    INSERT INTO tenant_extensions (extension_id, module_id, version, status, installed_by, installed_at, updated_at)
                    VALUES (?, ?, ?, 'installed', ?, ?, ?)
                    ON CONFLICT (extension_id) DO UPDATE
                    SET module_id = EXCLUDED.module_id, version = EXCLUDED.version, status = 'installed', installed_by = EXCLUDED.installed_by,
                        installed_at = EXCLUDED.installed_at, updated_at = EXCLUDED.updated_at, enabled_at = NULL
                    WHERE tenant_extensions.status = 'removed'
                    """.trimIndent()
                ).use { statement ->
                    val now = Timestamp.from(clock())
                    statement.setString(1, manifest.id)
                    statement.setString(2, manifest.module)
                    statement.setString(3, manifest.version)
                    statement.setString(4, actor?.role)
                    statement.setTimestamp(5, now)
                    statement.setTimestamp(6, now)
                    statement.executeUpdate()
                }
                recordActivity(tenant, actor, extension, com.ideasdeveloper.bms.server.activity.ActivityActions.Installed, "Instalo la extension ${manifest.displayName} ${manifest.version}.")
            }
        }
    }

    internal fun enableOne(companyCode: String, extension: ServerExtension, actor: ExtensionActor?) {
        val manifest = extension.manifest
        withTenant(companyCode) { tenant ->
            // The code of this version only runs on a schema at this version: pending migrations first (a suspended
            // extension is retried here), and a failure leaves it as it was.
            val current = storage.schemaRows(tenant).firstOrNull { it.row.extensionId == manifest.id }
            if (current != null && current.row.status != ExtensionStatus.Removed && schemaSync.schemaBehind(current, extension, storage.appliedMigrations(tenant))) {
                try {
                    migrationRunner.run(companyCode, extension)
                } catch (failure: Exception) {
                    log.warn("Extension {} not enabled in company {}: its migrations failed: {}", manifest.id, companyCode, failure.message)
                    throw ExtensionException(
                        "extension_migration_failed",
                        tr("No se pudieron aplicar las migraciones de la extensión {0} {1}: {2}", manifest.displayName, manifest.version, failure.message.orEmpty().take(300)),
                    )
                }
                tenant.inTransaction { schemaSync.markSchemaCurrent(tenant, extension) }
            }
            tenant.inTransaction {
                val row = requireLocked(tenant, manifest.id)
                if (row.status == ExtensionStatus.Enabled) return@inTransaction
                ExtensionLifecycle.require(row.status, ExtensionStatus.Enabled)
                if (!compatible(manifest)) {
                    throw ExtensionException("extension_incompatible", tr("La extensión necesita el módulo {0} {1} o superior.", manifest.module, requiredModuleVersion(manifest)))
                }
                if (manifest.module !in enabledModules(tenant)) {
                    throw ExtensionException("module_disabled", tr("El módulo {0} no está activo en la empresa.", manifest.module))
                }
                val missing = missingRequired(manifest, settingViews(tenant, manifest))
                if (missing.isNotEmpty()) {
                    throw ExtensionException("missing_required_settings", tr("Faltan ajustes obligatorios: {0}.", missing.joinToString(", ")))
                }
                extension.onEnable(ExtensionContext(companyCode, tenant, manifest.id, storage.settings(tenant, manifest.id), activityOf(actor)))
                setStatus(tenant, manifest.id, ExtensionStatus.Enabled)
                recordActivity(tenant, actor, extension, com.ideasdeveloper.bms.server.activity.ActivityActions.Enabled, "Activo la extension ${manifest.displayName}.")
            }
        }
    }

    internal fun uninstallOne(companyCode: String, extension: ServerExtension, choices: Map<String, String>, actor: ExtensionActor?) {
        val manifest = extension.manifest
        withTenant(companyCode) { tenant ->
            // One transaction: an extension that throws leaves settings, objects and status as they were.
            tenant.inTransaction {
                requireLocked(tenant, manifest.id)
                val context = ExtensionContext(companyCode, tenant, manifest.id, storage.settings(tenant, manifest.id), activityOf(actor))
                // What the choices are about to remove, counted by the extension before it does (stored text is Spanish).
                // A savepoint keeps a failing count from spoiling the uninstall itself.
                val savepoint = tenant.setSavepoint()
                val preview = try {
                    com.ideasdeveloper.bms.server.i18n.I18n.withLanguage(com.ideasdeveloper.bms.server.i18n.I18n.Source) { extension.uninstallPreview(context) }
                        .also { runCatching { tenant.releaseSavepoint(savepoint) } }
                } catch (failure: Exception) {
                    log.warn("Uninstall preview of extension {} failed before uninstalling: {}", manifest.id, failure.javaClass.simpleName)
                    runCatching { tenant.rollback(savepoint) }
                    emptyList()
                }
                extension.uninstall(context, choices)
                tenant.prepareStatement("DELETE FROM tenant_extension_settings WHERE extension_id = ?").use {
                    it.setString(1, manifest.id)
                    it.executeUpdate()
                }
                // Objects of an option that was kept stay registered; the rest are gone with the extension.
                val kept = choices.filterValues { it == UninstallDefault.Keep }.keys.toList()
                val keepClause = if (kept.isEmpty()) "" else " AND (option_id IS NULL OR option_id NOT IN (${kept.joinToString(",") { "?" }}))"
                tenant.prepareStatement("DELETE FROM tenant_extension_objects WHERE extension_id = ?$keepClause").use {
                    it.setString(1, manifest.id)
                    kept.forEachIndexed { index, option -> it.setString(index + 2, option) }
                    it.executeUpdate()
                }
                setStatus(tenant, manifest.id, ExtensionStatus.Removed)
                val (summary, changes) = UninstallSummary.of(manifest.displayName, preview, choices)
                recordActivity(tenant, actor, extension, com.ideasdeveloper.bms.server.activity.ActivityActions.Uninstalled, summary, changes)
            }
        }
        // After the commit; what lives outside the company's database is released here, best effort.
        try {
            extension.afterUninstall(companyCode)
        } catch (failure: Exception) {
            log.error("Cleanup after uninstalling extension {} from company {} failed: {}", manifest.id, companyCode, failure.javaClass.simpleName)
        }
    }

    private fun previewItems(tenant: Connection, companyCode: String, extension: ServerExtension): List<UninstallItem> {
        val manifest = extension.manifest
        val settings = storage.storedSettings(tenant, manifest.id).size
        val own = extension.uninstallPreview(ExtensionContext(companyCode, tenant, manifest.id, storage.settings(tenant, manifest.id)))
        return listOf(UninstallItem(null, tr("Ajustes de la extensión"), settings, UninstallDefault.Delete)) + own
    }

    // Each owner reads it in their own language.
    internal fun notifyBusinessOwner(tenant: Connection, moduleId: String, build: () -> NotificationText) {
        val owners = tenant.prepareStatement("SELECT user_id FROM business_owner").use { query ->
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getObject(1, UUID::class.java)) } }
        }
        owners.forEach { notifier.notify(tenant, moduleId, it, build) }
    }

    // ── Helpers ──

    internal fun authorize(actor: ExtensionActor, companyCode: String) {
        if (actor.serverOwner) return
        actor.serverAdmin?.let { scope ->
            if (!scope.includes(companyCode)) {
                throw ExtensionException("forbidden", tr("No puedes administrar las extensiones de esta empresa."), ExtensionException.Kind.Forbidden)
            }
            return
        }
        if (actor.companyCode == null || actor.companyCode != companyCode) {
            throw ExtensionException("forbidden", tr("No puedes administrar las extensiones de esta empresa."), ExtensionException.Kind.Forbidden)
        }
    }

    internal fun requireServerOwner(actor: ExtensionActor) {
        if (!actor.serverOwner) throw ExtensionException("server_owner_required", tr("Solo el dueño del servidor puede hacerlo."), ExtensionException.Kind.Forbidden)
    }

    internal fun requireExtension(extensionId: String): ServerExtension =
        registry.get(extensionId) ?: throw ExtensionException("extension_not_found", tr("La extensión no existe en este servidor."), ExtensionException.Kind.NotFound)

    internal fun requireOperation(operation: String): String {
        if (operation != GroupOperationType.Apply && operation != GroupOperationType.Uninstall) {
            throw ExtensionException("invalid_operation", tr("La operación debe ser apply o uninstall."), ExtensionException.Kind.BadRequest)
        }
        return operation
    }

    // Inside a transaction: the row of the extension, locked until commit.
    internal fun requireLocked(tenant: Connection, extensionId: String): TenantExtensionRow =
        storage.rowForUpdate(tenant, extensionId)?.takeIf { it.status != ExtensionStatus.Removed }
            ?: throw ExtensionException("extension_not_installed", tr("La extensión no está instalada en esta empresa."), ExtensionException.Kind.NotFound)

    // A failed audit of an owner's, business owner's or the system's change is logged, not thrown.
    // An administrator's action is never left unaudited silently: the failure reaches the caller.
    internal fun audit(actor: AuditActor, action: String, companyCode: String?, moduleId: String?, details: String) {
        try {
            auditor(actor, action, companyCode, moduleId, details)
        } catch (failure: Exception) {
            log.error("Audit entry {} could not be written: {}", action, failure.javaClass.simpleName)
            if (actor.kind == AuditActor.ServerAdminKind) throw failure
        }
    }

    internal fun requireInstalled(tenant: Connection, extensionId: String): TenantExtensionRow =
        storage.row(tenant, extensionId)?.takeIf { it.status != ExtensionStatus.Removed }
            ?: throw ExtensionException("extension_not_installed", tr("La extensión no está instalada en esta empresa."), ExtensionException.Kind.NotFound)

    // The module version the extension needs: its own minimum, or the module's extension API baseline when that is higher.
    private fun requiredModuleVersion(manifest: ExtensionManifest): String? {
        val minimum = manifest.minModuleVersion
        val baseline = modules.extensionApiSince(manifest.module) ?: return minimum
        return if (minimum == null || com.ideasdeveloper.bms.ModuleVersion.compare(minimum, baseline) < 0) baseline else minimum
    }

    internal fun compatible(manifest: ExtensionManifest) =
        ExtensionLifecycle.isCompatible(manifest.minModuleVersion, modules.loadedVersion(manifest.module), modules.extensionApiSince(manifest.module))

    private fun missingRequired(manifest: ExtensionManifest, views: List<ExtensionSettingView>): List<String> {
        val set = views.filter { it.isSet }.map { it.key }.toSet()
        return manifest.settings.filter { it.required && it.key !in set }.map { it.key }
    }

    private fun settingViews(tenant: Connection, manifest: ExtensionManifest): List<ExtensionSettingView> {
        val stored = storage.storedSettings(tenant, manifest.id).associateBy { it.key }
        return manifest.settings.map { definition ->
            val value = stored[definition.key]
            val shown = when {
                value == null -> ""
                definition.secret || value.secret -> SecretBox.mask(value.value)
                else -> value.value
            }
            ExtensionSettingView(definition.key, trIn(I18n.extensionNamespace(manifest.id), definition.label), definition.secret, definition.required, trIn(I18n.extensionNamespace(manifest.id), definition.help), definition.scope, shown, value != null && value.value.isNotEmpty())
        }
    }

    private fun summary(companyCode: String, extension: ServerExtension): ExtensionSummary =
        withTenant(companyCode) { tenant ->
            val manifest = extension.manifest
            val row = storage.row(tenant, manifest.id)?.takeIf { it.status != ExtensionStatus.Removed }
            val views = if (row != null) settingViews(tenant, manifest) else emptyList()
            ExtensionSummary(
                manifest.id, manifest.module, trIn(I18n.extensionNamespace(manifest.id), manifest.displayName), trIn(I18n.extensionNamespace(manifest.id), manifest.description), manifest.version, manifest.minModuleVersion,
                manifest.source.type, manifest.permissions, manifest.uninstall.options.map { it.copy(label = trIn(I18n.extensionNamespace(manifest.id), it.label)) }, row?.status, modules.isInstalled(manifest.module),
                manifest.module in enabledModules(tenant), compatible(manifest), views, if (row != null) missingRequired(manifest, views) else emptyList(),
            )
        }

    internal fun enabledModules(tenant: Connection): Set<String> =
        tenant.prepareStatement("SELECT module_id FROM tenant_modules WHERE status = 'enabled'").use { query ->
            query.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
        }

    // One row of the company's activity log, in the transaction of the change (ACTIVITY_LOG.md §3).
    internal fun recordActivity(tenant: Connection, actor: ExtensionActor?, extension: ServerExtension, action: String, summary: String, changes: List<com.ideasdeveloper.bms.server.activity.ActivityChange> = emptyList()) {
        com.ideasdeveloper.bms.server.activity.CoreActivity.record(
            tenant, actor?.activityActor ?: com.ideasdeveloper.bms.server.activity.ActivityActor.system(), "extension", extension.manifest.id,
            extension.manifest.displayName, action, summary, changes,
        )
    }

    private fun activityOf(actor: ExtensionActor?): com.ideasdeveloper.bms.server.activity.ActivityActor =
        actor?.activityActor ?: com.ideasdeveloper.bms.server.activity.ActivityActor.system()

    /**
     * The module no longer fits the extension: status incompatible, keeping the previous one (tenant V017) so the next
     * sync gives it back once a compatible package is loaded (ExtensionSchemaSync.syncSchemas).
     */
    private fun suspendAsIncompatible(tenant: Connection, row: TenantExtensionRow) {
        if (!storage.hasSchemaState(tenant)) {
            setStatus(tenant, row.extensionId, ExtensionStatus.Incompatible)
            return
        }
        tenant.prepareStatement(
            "UPDATE tenant_extensions SET status = 'incompatible', updated_at = ?, status_before_error = COALESCE(status_before_error, ?) WHERE extension_id = ?",
        ).use { statement ->
            statement.setTimestamp(1, Timestamp.from(clock()))
            statement.setString(2, row.status)
            statement.setString(3, row.extensionId)
            statement.executeUpdate()
        }
    }

    internal fun setStatus(tenant: Connection, extensionId: String, status: String) {
        tenant.prepareStatement(
            "UPDATE tenant_extensions SET status = ?, updated_at = ?, enabled_at = CASE WHEN ? = 'enabled' THEN ? ELSE enabled_at END WHERE extension_id = ?"
        ).use { statement ->
            val now = Timestamp.from(clock())
            statement.setString(1, status)
            statement.setTimestamp(2, now)
            statement.setString(3, status)
            statement.setTimestamp(4, now)
            statement.setString(5, extensionId)
            statement.executeUpdate()
        }
    }

    internal fun activeCompanyCodes(): List<String> = connections.central().use { central ->
        central.prepareStatement("SELECT code FROM companies WHERE is_active = TRUE AND NOT is_server_workspace ORDER BY code").use { query ->
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    internal fun <T> withTenant(companyCode: String, block: (Connection) -> T): T {
        val tenant = connections.tenant(companyCode)
            ?: throw ExtensionException("company_not_found", tr("La empresa no está activa."), ExtensionException.Kind.NotFound)
        return tenant.use(block)
    }

    internal fun details(vararg pairs: Pair<String, String>, keys: List<String>? = null, choices: Map<String, String>? = null): String =
        buildJsonObject {
            pairs.forEach { (key, value) -> put(key, value) }
            keys?.let { put("keys", JsonArray(it.map { name -> JsonPrimitive(name) })) }
            choices?.let { map -> put("choices", buildJsonObject { map.forEach { (key, value) -> put(key, value) } }) }
        }.toString()

    companion object {
        const val MaxGroupTargets = 50
    }
}

// ── Group operations (collaborator of ExtensionService) ──

/** Linked groups of companies and the group operations of [ExtensionService] (apply, uninstall, retry); owns the operation runner. */
internal class ExtensionGroupOperations(
    private val service: ExtensionService,
    private val connections: ExtensionConnections,
    private val storage: ExtensionStorage,
    private val modules: ModuleRegistry,
    private val operations: ExtensionOperationStore,
) {
    private val runner = OperationRunner(operations)

    fun group(companyCode: String, actor: ExtensionActor): GroupResponse {
        service.authorize(actor, companyCode)
        // A scoped administrator does not see the companies of the group outside their scope.
        val members = groupMembers(companyCode).filter { actor.serverAdmin?.includes(it.code) ?: true }
        return GroupResponse(companyCode, members.map { member ->
            GroupMemberView(member.code, member.name, member.suspended, ownerEmailMatches = !evaluateGroupOwner(member.code, persist = false).suspendedNow)
        })
    }

    /** Server owner: puts [companyCode] in the group of [targetCode]; both need the same business owner email. */
    fun linkGroup(companyCode: String, targetCode: String, actor: ExtensionActor): GroupResponse {
        service.requireServerOwner(actor)
        if (companyCode == targetCode) throw ExtensionException("invalid_group", tr("Elige otra empresa para vincular."), ExtensionException.Kind.BadRequest)
        val (company, target) = connections.central().use { central -> companyRow(central, companyCode) to companyRow(central, targetCode) }
        company?.takeUnless { it.serverWorkspace } ?: throw ExtensionException("company_not_found", tr("Empresa no encontrada."), ExtensionException.Kind.NotFound)
        target?.takeUnless { it.serverWorkspace } ?: throw ExtensionException("company_not_found", tr("La empresa a vincular no existe."), ExtensionException.Kind.NotFound)
        val email = ownerEmailOf(companyCode)
        if (email.isNullOrBlank() || !email.equals(ownerEmailOf(targetCode), ignoreCase = true)) {
            throw ExtensionException("different_business_owner", tr("Las empresas deben tener el mismo correo de business owner para vincularse."))
        }
        connections.central().use { central ->
            central.inTransaction {
                central.prepareStatement(
                    "UPDATE companies SET owner_group = (SELECT owner_group FROM companies WHERE code = ?), group_owner_email = ?, group_suspended = FALSE WHERE code = ?"
                ).use { update ->
                    update.setString(1, targetCode)
                    update.setString(2, email.lowercase())
                    update.setString(3, companyCode)
                    update.executeUpdate()
                }
                // The company it joined may predate group_owner_email: record the baseline there too.
                central.prepareStatement("UPDATE companies SET group_owner_email = ? WHERE code = ? AND group_owner_email IS NULL").use { update ->
                    update.setString(1, email.lowercase())
                    update.setString(2, targetCode)
                    update.executeUpdate()
                }
            }
        }
        service.audit(actor.audit, "extension.group.linked", companyCode, null, service.details("linkedTo" to targetCode))
        return group(companyCode, actor)
    }

    fun unlinkGroup(companyCode: String, actor: ExtensionActor): GroupResponse {
        service.requireServerOwner(actor)
        connections.central().use { central ->
            companyRow(central, companyCode)?.takeUnless { it.serverWorkspace } ?: throw ExtensionException("company_not_found", tr("Empresa no encontrada."), ExtensionException.Kind.NotFound)
            central.inTransaction {
                central.prepareStatement("UPDATE companies SET owner_group = id, group_owner_email = NULL, group_suspended = FALSE WHERE code = ?").use { update ->
                    update.setString(1, companyCode)
                    update.executeUpdate()
                }
            }
        }
        service.audit(actor.audit, "extension.group.unlinked", companyCode, null, service.details())
        return group(companyCode, actor)
    }

    /** Server owner: accepts the current business owner email of a suspended company and lifts the suspension. */
    fun reviewSuspension(companyCode: String, actor: ExtensionActor): GroupResponse {
        service.requireServerOwner(actor)
        val email = ownerEmailOf(companyCode)?.takeIf { it.isNotBlank() }
            ?: throw ExtensionException("owner_email_missing", tr("El business owner de la empresa no tiene correo."))
        connections.central().use { central ->
            companyRow(central, companyCode)?.takeUnless { it.serverWorkspace } ?: throw ExtensionException("company_not_found", tr("Empresa no encontrada."), ExtensionException.Kind.NotFound)
            central.prepareStatement("UPDATE companies SET group_owner_email = ?, group_suspended = FALSE WHERE code = ?").use { update ->
                update.setString(1, email.lowercase())
                update.setString(2, companyCode)
                update.executeUpdate()
            }
        }
        service.audit(actor.audit, "extension.group.reviewed", companyCode, null, service.details())
        return group(companyCode, actor)
    }

    /**
     * Records the business owner email of a company as its group baseline (call it when a company is
     * created in a group or linked). A company with no baseline yet gets one on its first check.
     */
    fun recordGroupOwner(companyCode: String) {
        val email = ownerEmailOf(companyCode)?.takeIf { it.isNotBlank() } ?: return
        connections.central().use { central ->
            central.prepareStatement("UPDATE companies SET group_owner_email = ? WHERE code = ? AND group_owner_email IS NULL").use { update ->
                update.setString(1, email.lowercase())
                update.setString(2, companyCode)
                update.executeUpdate()
            }
        }
    }

    /**
     * Compares the business owner email of the company now with the one recorded for its group and
     * suspends it in its group when they differ. True when the company may take part in group
     * operations. Call it before every apply.
     */
    fun checkGroupOwner(companyCode: String): Boolean = !evaluateGroupOwner(companyCode, persist = true).blocked

    fun previewGroupOperation(sourceCompany: String, extensionId: String, request: GroupOperationRequest, actor: ExtensionActor): GroupOperationPreview {
        service.authorize(actor, sourceCompany)
        val extension = service.requireExtension(extensionId)
        val operation = service.requireOperation(request.operation)
        val plan = planGroupOperation(sourceCompany, extension, operation, request, persist = false, scope = actor.serverAdmin)
        val sourceSettings = if (operation == GroupOperationType.Apply) copyableSourceSettings(sourceCompany, extension) else emptyMap()
        val targets = plan.targets.map { code ->
            val problem = plan.problems[code]
            val name = plan.names[code].orEmpty()
            GroupTargetPreview(code, name, if (problem != null) emptyList() else steps(code, extension, operation, sourceSettings.size), problem)
        }
        return GroupOperationPreview(extensionId, operation, sourceCompany, targets)
    }

    /** Runs the operation on each target in its own transaction; a failed target does not stop the others. */
    fun applyToGroup(sourceCompany: String, extensionId: String, request: GroupOperationRequest, actor: ExtensionActor): GroupOperationResult {
        service.authorize(actor, sourceCompany)
        val extension = service.requireExtension(extensionId)
        val operation = service.requireOperation(request.operation)
        val plan = planGroupOperation(sourceCompany, extension, operation, request, persist = true, scope = actor.serverAdmin)
        val execute = executorFor(sourceCompany, extension, operation, request, actor)
        val operationId = runner.start(
            actor.role, operation, extensionId, sourceCompany, plan.targets,
            validate = { code -> validateTarget(sourceCompany, extension, code) },
            execute = execute,
        )
        val result = result(operationId)
        service.audit(actor.audit, "extension.$operation.group", sourceCompany, extension.manifest.module, service.details("extension" to extensionId, "operationId" to operationId.toString(), "status" to result.status))
        return result
    }

    /** Retries only the failed targets of an operation, inside that same operation. */
    fun retryFailed(sourceCompany: String, extensionId: String, operationId: Long, request: GroupOperationRequest, actor: ExtensionActor): GroupOperationResult {
        service.authorize(actor, sourceCompany)
        val extension = service.requireExtension(extensionId)
        val header = operations.header(operationId)
        if (header == null || header.extensionId != extensionId || header.sourceCompany != sourceCompany) {
            throw ExtensionException("operation_not_found", tr("La operación no existe."), ExtensionException.Kind.NotFound)
        }
        if (header.operation !in setOf(GroupOperationType.Apply, GroupOperationType.Uninstall)) {
            throw ExtensionException("operation_not_retryable", tr("Solo se reintentan operaciones sobre un grupo."))
        }
        actor.serverAdmin?.let { scope ->
            operations.targets(operationId).firstOrNull { !scope.includes(it.companyCode) }?.let {
                throw ExtensionException("forbidden", tr("La empresa {0} no está en tu alcance.", it.companyCode), ExtensionException.Kind.Forbidden)
            }
        }
        if (!checkGroupOwner(sourceCompany)) {
            throw ExtensionException("group_suspended", tr("La empresa de origen está suspendida en su grupo."))
        }
        val execute = executorFor(sourceCompany, extension, header.operation, request, actor)
        runner.retryFailed(operationId, validate = { code -> validateTarget(sourceCompany, extension, code) }, execute = execute)
        val result = result(operationId)
        service.audit(actor.audit, "extension.${header.operation}.retry", sourceCompany, extension.manifest.module, service.details("extension" to extensionId, "operationId" to operationId.toString(), "status" to result.status))
        return result
    }

    /**
     * Call it at startup: operations a restart left running end as failed, and their pending targets
     * as failed ("interrumpida"), so the actor can retry them. Returns how many operations it closed.
     */
    fun recoverInterrupted(): Int = operations.failInterrupted()

    fun result(operationId: Long): GroupOperationResult {
        val header = operations.header(operationId) ?: throw ExtensionException("operation_not_found", tr("La operación no existe."), ExtensionException.Kind.NotFound)
        val targets = operations.targets(operationId)
        return GroupOperationResult(
            operationId, header.extensionId, header.operation, header.sourceCompany.orEmpty(), OperationStatus.of(targets),
            targets.map { GroupTargetResult(it.companyCode, it.status, it.reason, it.attempts) },
        )
    }

    // ---- Group planning ----

    private class GroupPlan(val targets: List<String>, val problems: Map<String, String>, val names: Map<String, String>)

    private fun planGroupOperation(sourceCompany: String, extension: ServerExtension, operation: String, request: GroupOperationRequest, persist: Boolean, scope: ServerAdminScope?): GroupPlan {
        val manifest = extension.manifest
        val source = evaluateGroupOwner(sourceCompany, persist)
        if (source.blocked) throw ExtensionException("group_suspended", tr("La empresa de origen está suspendida en su grupo o no se pudo verificar su business owner."))
        service.withTenant(sourceCompany) { tenant ->
            val row = service.requireInstalled(tenant, manifest.id)
            if (operation == GroupOperationType.Apply && row.status in setOf(ExtensionStatus.Incompatible)) {
                throw ExtensionException("extension_incompatible", tr("La extensión de la empresa de origen es incompatible."))
            }
        }
        if (operation == GroupOperationType.Uninstall) UninstallChoices.resolve(manifest.uninstall.options, request.choices)
        val targets = request.targets.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (targets.size > ExtensionService.MaxGroupTargets) {
            throw ExtensionException("too_many_targets", tr("Elige como máximo {0} empresas por operación.", ExtensionService.MaxGroupTargets), ExtensionException.Kind.BadRequest)
        }
        if (targets.isEmpty()) throw ExtensionException("no_targets", tr("Elige al menos una empresa de destino."), ExtensionException.Kind.BadRequest)
        scope?.let { admin ->
            targets.firstOrNull { !admin.includes(it) }?.let {
                throw ExtensionException("forbidden", tr("La empresa {0} no está en tu alcance.", it), ExtensionException.Kind.Forbidden)
            }
        }
        val members = groupMembers(sourceCompany).associateBy { it.code }
        val problems = HashMap<String, String>()
        for (code in targets) {
            val problem = targetProblem(sourceCompany, extension, code, members[code], persist)
            if (problem != null) problems[code] = problem
        }
        return GroupPlan(targets, problems, members.mapValues { it.value.name })
    }

    // Validation of a target while the operation runs (the same checks again, persisting a suspension).
    private fun validateTarget(sourceCompany: String, extension: ServerExtension, code: String): String? =
        targetProblem(sourceCompany, extension, code, groupMembers(sourceCompany).firstOrNull { it.code == code }, persist = true)

    private fun targetProblem(sourceCompany: String, extension: ServerExtension, code: String, @Suppress("UNUSED_PARAMETER") member: GroupMember?, persist: Boolean): String? {
        val manifest = extension.manifest
        val (source, target) = connections.central().use { central -> companyRow(central, sourceCompany) to companyRow(central, code) }
        val usable = target != null && !target.serverWorkspace
        val inGroup = usable && target!!.active && source != null && target.ownerGroup == source.ownerGroup
        val targetOwner = if (inGroup) evaluateGroupOwner(code, persist) else null
        val moduleEnabled = inGroup && runCatching { service.withTenant(code) { manifest.module in service.enabledModules(it) } }.getOrDefault(false)
        val facts = GroupTargetFacts(
            companyCode = code,
            exists = usable,
            active = target?.active == true,
            sameGroup = inGroup || (usable && source != null && target!!.ownerGroup == source.ownerGroup),
            suspended = target?.suspended == true || targetOwner?.suspendedNow == true,
            ownerEmail = targetOwner?.currentEmail,
            expectedOwnerEmail = if (inGroup) ownerEmailOf(sourceCompany) else null,
            moduleEnabled = moduleEnabled,
            moduleInstalled = modules.isInstalled(manifest.module),
            compatible = service.compatible(manifest),
        )
        return GroupTargetValidator.problem(facts, sourceCompany)
    }

    private fun steps(code: String, extension: ServerExtension, operation: String, copyableSettings: Int): List<String> {
        val manifest = extension.manifest
        val row = runCatching { service.withTenant(code) { storage.row(it, manifest.id) } }.getOrNull()
        if (operation == GroupOperationType.Uninstall) {
            return if (row == null || row.status == ExtensionStatus.Removed) listOf(tr("La extensión no está instalada: no se hace nada"))
            else listOf(tr("Desinstalar la extensión (se borran sus ajustes)"))
        }
        return buildList {
            if (row == null || row.status == ExtensionStatus.Removed) add(tr("Instalar la extensión"))
            if (manifest.migrations.isNotEmpty() || extension.migrationPaths.isNotEmpty()) add(tr("Ejecutar las migraciones pendientes"))
            add(tr("Copiar {0} ajustes de la aplicación, cifrados de nuevo para la empresa; los ajustes de conexión no se copian", copyableSettings))
            if (row?.status != ExtensionStatus.Enabled) add(tr("Activar la extensión"))
        }
    }

    private fun executorFor(sourceCompany: String, extension: ServerExtension, operation: String, request: GroupOperationRequest, actor: ExtensionActor): (String) -> Unit {
        val manifest = extension.manifest
        if (operation == GroupOperationType.Uninstall) {
            val choices = UninstallChoices.resolve(manifest.uninstall.options, request.choices)
            return { code ->
                val installed = service.withTenant(code) { storage.row(it, manifest.id)?.status }
                if (installed != null && installed != ExtensionStatus.Removed) service.uninstallOne(code, extension, choices, actor)
                service.audit(actor.audit, "extension.uninstall", code, manifest.module, service.details("extension" to manifest.id, "from" to sourceCompany, choices = choices))
            }
        }
        // Read once for all targets: plain values live only in this closure while the operation runs.
        val values = copyableSourceSettings(sourceCompany, extension)
        val secretKeys = manifest.settings.filter { it.secret }.map { it.key }.toSet()
        return { code ->
            service.installOne(code, extension, actor)
            service.withTenant(code) { tenant ->
                tenant.inTransaction {
                    values.forEach { (key, value) -> storage.putSetting(tenant, manifest.id, key, value, secret = key in secretKeys) }
                }
            }
            service.enableOne(code, extension, actor)
            service.audit(actor.audit, "extension.apply", code, manifest.module, service.details("extension" to manifest.id, "from" to sourceCompany, keys = values.keys.sorted()))
        }
    }

    /** Settings of the source that may be copied (scope other than "connection"), opened with the source's key. */
    private fun copyableSourceSettings(sourceCompany: String, extension: ServerExtension): Map<String, String> =
        service.withTenant(sourceCompany) { tenant ->
            SettingsCopy.copyable(extension.manifest.settings, storage.settings(tenant, extension.manifest.id).all(includeSecrets = true))
        }

    // ---- Group ownership ----

    private data class GroupOwnerState(val blocked: Boolean, val suspendedNow: Boolean, val currentEmail: String?)

    private fun evaluateGroupOwner(companyCode: String, persist: Boolean): GroupOwnerState {
        val row = connections.central().use { companyRow(it, companyCode) } ?: return GroupOwnerState(blocked = true, suspendedNow = false, currentEmail = null)
        val current = ownerEmailOf(companyCode)?.lowercase()?.takeIf { it.isNotBlank() }
        if (current == null) return GroupOwnerState(blocked = true, suspendedNow = row.suspended, currentEmail = null)
        if (row.suspended) return GroupOwnerState(blocked = true, suspendedNow = true, currentEmail = current)
        val recorded = row.ownerEmail?.lowercase()
        if (recorded == null) {
            // Linked before the baseline existed: trust the current owner and remember it.
            if (persist) recordGroupOwner(companyCode)
            return GroupOwnerState(blocked = false, suspendedNow = false, currentEmail = current)
        }
        if (recorded == current) return GroupOwnerState(blocked = false, suspendedNow = false, currentEmail = current)
        if (persist) {
            connections.central().use { central ->
                central.prepareStatement("UPDATE companies SET group_suspended = TRUE WHERE code = ?").use { update ->
                    update.setString(1, companyCode)
                    update.executeUpdate()
                }
            }
            service.audit(AuditActor.system(), "extension.group.suspended", companyCode, null, service.details())
        }
        return GroupOwnerState(blocked = true, suspendedNow = true, currentEmail = current)
    }

    private class GroupMember(val code: String, val name: String, val suspended: Boolean)

    private fun groupMembers(companyCode: String): List<GroupMember> = connections.central().use { central ->
        central.prepareStatement(
            """
            SELECT member.code, member.name, member.group_suspended
            FROM companies origin
            JOIN companies member ON member.owner_group = origin.owner_group AND member.code <> origin.code
            WHERE origin.code = ? AND member.is_active AND NOT member.is_server_workspace
            ORDER BY lower(member.name)
            """.trimIndent()
        ).use { query ->
            query.setString(1, companyCode)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(GroupMember(rows.getString(1), rows.getString(2), rows.getBoolean(3))) } }
        }
    }

    private class CompanyGroupRow(
        val code: String,
        val active: Boolean,
        val serverWorkspace: Boolean,
        val ownerGroup: String?,
        val suspended: Boolean,
        val ownerEmail: String?,
    )

    private fun companyRow(central: Connection, code: String): CompanyGroupRow? =
        central.prepareStatement(
            "SELECT code, is_active, is_server_workspace, owner_group::text, group_suspended, group_owner_email FROM companies WHERE code = ?"
        ).use { query ->
            query.setString(1, code)
            query.executeQuery().use { rows ->
                if (rows.next()) CompanyGroupRow(rows.getString(1), rows.getBoolean(2), rows.getBoolean(3), rows.getString(4), rows.getBoolean(5), rows.getString(6)) else null
            }
        }

    private fun ownerEmailOf(companyCode: String): String? = connections.tenant(companyCode)?.use { tenant ->
        tenant.prepareStatement(
            "SELECT users.email FROM business_owner owner JOIN application_users users ON users.id = owner.user_id ORDER BY users.email LIMIT 1"
        ).use { query -> query.executeQuery().use { rows -> if (rows.next()) rows.getString(1)?.trim()?.lowercase() else null } }
    }
}

// ── Schema sync per company (collaborator of ExtensionService) ──

/** Schema of each extension per company (EXTENSIONS.md, Updating a package): [ExtensionService.syncSchemas]. */
internal class ExtensionSchemaSync(
    private val service: ExtensionService,
    private val connections: ExtensionConnections,
    private val storage: ExtensionStorage,
    private val registry: ExtensionRegistry,
    private val clock: () -> Instant,
    private val migrationRunner: ExtensionMigrationRunner,
) {
    private val log = LoggerFactory.getLogger(ExtensionService::class.java)
    // Companies the last sync could not read, so an unreachable one is logged when it starts failing, not every hour.
    private val unreachableCompanies = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Brings the schema of every loaded extension to its loaded version in each active company where it is installed (any
     * status but removed, whether or not its module is enabled there). Updating a package (or a module with bundled
     * extensions, or the Core) only replaces the code; this applies the new version's migrations through the provisioning
     * login and then records the version in tenant_extensions. Until then the gate and ExtensionAccess treat the row as
     * incompatible. A company where the migrations fail gets the extension suspended (status incompatible, the error and
     * the previous status kept in tenant V017, its business owner told, one log line); the others go on. Runs at startup
     * after the module migrations, before the module jobs, and then every hour: a suspended row is retried each time
     * and gets its previous status back once its migrations apply. Never throws.
     */
    fun syncSchemas(): ExtensionService.SchemaSyncReport {
        val companies = try {
            service.activeCompanyCodes()
        } catch (failure: Exception) {
            log.error("Extension schemas not checked: the company list could not be read", failure)
            return ExtensionService.SchemaSyncReport(0, 0, listOf("*"))
        }
        var updated = 0
        var suspended = 0
        val unreachable = mutableListOf<String>()
        for (company in companies) {
            try {
                val (done, failed) = syncCompany(company)
                updated += done
                suspended += failed
                if (unreachableCompanies.remove(company)) log.info("Extension schemas of company {} checked again", company)
            } catch (failure: Exception) {
                unreachable += company
                if (unreachableCompanies.add(company)) {
                    log.warn("Extension schemas of company {} not checked ({}); retried every hour", company, failure.message)
                }
            }
        }
        if (updated > 0 || suspended > 0) log.info("Extension schemas: {} brought up to date, {} suspended", updated, suspended)
        return ExtensionService.SchemaSyncReport(updated, suspended, unreachable)
    }

    private fun syncCompany(companyCode: String): Pair<Int, Int> {
        val tenant = connections.tenant(companyCode) ?: return 0 to 0
        return tenant.use {
            var updated = 0
            var suspended = 0
            val applied = runCatching { storage.appliedMigrations(tenant) }.getOrNull()
            for (state in storage.schemaRows(tenant)) {
                if (state.row.status == ExtensionStatus.Removed) continue
                val extension = registry.get(state.row.extensionId) ?: continue
                if (restoreIfCompatibleAgain(companyCode, tenant, state, extension)) {
                    updated++
                    continue
                }
                if (!schemaBehind(state, extension, applied)) continue
                try {
                    migrationRunner.run(companyCode, extension)
                } catch (failure: Exception) {
                    suspendForSchema(companyCode, tenant, extension, state, failure)
                    suspended++
                    continue
                }
                tenant.inTransaction { markSchemaCurrent(tenant, extension) }
                service.audit(
                    AuditActor.system(), "extension.schema_updated", companyCode, extension.manifest.module,
                    service.details("extension" to extension.manifest.id, "from" to state.row.version, "to" to extension.manifest.version),
                )
                updated++
            }
            updated to suspended
        }
    }

    /**
     * An extension a module update made incompatible (ExtensionService.markIncompatible) whose loaded package fits the
     * module again (same version rebuilt, or a newer one with a compatible minimum) gets its previous status back. A
     * different version goes through the migrations first ([markSchemaCurrent] restores it there).
     */
    private fun restoreIfCompatibleAgain(companyCode: String, tenant: Connection, state: TenantExtensionSchemaRow, extension: ServerExtension): Boolean {
        val manifest = extension.manifest
        if (!state.hasSchemaState || state.row.status != ExtensionStatus.Incompatible || state.schemaError != null) return false
        val before = state.statusBeforeError ?: return false
        if (state.row.version != manifest.version || !service.compatible(manifest)) return false
        val restored = tenant.prepareStatement(
            "UPDATE tenant_extensions SET status = ?, status_before_error = NULL, updated_at = ? WHERE extension_id = ? AND status = 'incompatible' AND schema_error IS NULL",
        ).use { statement ->
            statement.setString(1, before)
            statement.setTimestamp(2, Timestamp.from(clock()))
            statement.setString(3, manifest.id)
            statement.executeUpdate()
        }
        if (restored == 0) return false
        service.audit(AuditActor.system(), "extension.compatible_again", companyCode, manifest.module, service.details("extension" to manifest.id, "status" to before))
        return true
    }

    /** The company's schema of [extension] is not the loaded version's: another version recorded, a missing migration or a suspension. */
    internal fun schemaBehind(state: TenantExtensionSchemaRow, extension: ServerExtension, applied: Map<String, Set<String>>?): Boolean {
        if (state.row.version != extension.manifest.version || state.schemaError != null) return true
        if (applied == null) return false
        val done = applied[extension.manifest.id].orEmpty()
        return extension.migrationPaths.any { it.substringAfterLast('/').removeSuffix(".sql") !in done }
    }

    /**
     * After the migrations of the loaded version applied: the row records that version and a suspension ends (the previous
     * status comes back, unless the module is now below the extension's minimum). Call it inside a transaction.
     */
    internal fun markSchemaCurrent(tenant: Connection, extension: ServerExtension) {
        val manifest = extension.manifest
        val now = Timestamp.from(clock())
        if (!storage.hasSchemaState(tenant)) {
            tenant.prepareStatement("UPDATE tenant_extensions SET version = ?, updated_at = ? WHERE extension_id = ? AND version <> ? AND status <> 'removed'").use { statement ->
                statement.setString(1, manifest.version)
                statement.setTimestamp(2, now)
                statement.setString(3, manifest.id)
                statement.setString(4, manifest.version)
                statement.executeUpdate()
            }
            return
        }
        val restored = tenant.prepareStatement(
            """
            UPDATE tenant_extensions
            SET version = ?, updated_at = ?,
                status = CASE WHEN status = 'incompatible' AND status_before_error IS NOT NULL AND ? THEN status_before_error ELSE status END,
                schema_error = NULL, status_before_error = NULL
            WHERE extension_id = ? AND status <> 'removed' AND (version <> ? OR schema_error IS NOT NULL OR status_before_error IS NOT NULL)
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, manifest.version)
            statement.setTimestamp(2, now)
            statement.setBoolean(3, service.compatible(manifest))
            statement.setString(4, manifest.id)
            statement.setString(5, manifest.version)
            statement.executeUpdate()
        }
        if (restored > 0) {
            service.recordActivity(tenant, null, extension, com.ideasdeveloper.bms.server.activity.ActivityActions.Updated, "El servidor aplico las migraciones de la extension ${manifest.displayName} ${manifest.version}.")
        }
    }

    private fun suspendForSchema(companyCode: String, tenant: Connection, extension: ServerExtension, state: TenantExtensionSchemaRow, failure: Exception) {
        val manifest = extension.manifest
        val reason = (failure.message ?: failure.javaClass.simpleName).lines().first().take(400)
        val already = state.schemaError
        try {
            tenant.inTransaction {
                if (state.hasSchemaState) {
                    tenant.prepareStatement(
                        """
                        UPDATE tenant_extensions
                        SET status = 'incompatible', updated_at = ?, schema_error = ?,
                            status_before_error = COALESCE(status_before_error, CASE WHEN status IN ('installed', 'enabled', 'disabled') THEN status END)
                        WHERE extension_id = ? AND status <> 'removed'
                        """.trimIndent()
                    ).use { statement ->
                        statement.setTimestamp(1, Timestamp.from(clock()))
                        statement.setString(2, reason)
                        statement.setString(3, manifest.id)
                        statement.executeUpdate()
                    }
                } else if (state.row.status != ExtensionStatus.Incompatible) {
                    service.setStatus(tenant, manifest.id, ExtensionStatus.Incompatible)
                }
                if (already == null) {
                    service.recordActivity(tenant, null, extension, com.ideasdeveloper.bms.server.activity.ActivityActions.StatusChanged, "El servidor suspendio la extension ${manifest.displayName}: no se pudieron aplicar las migraciones de la version ${manifest.version}.")
                }
            }
        } catch (written: Exception) {
            log.error("Extension {} could not be suspended in company {}", manifest.id, companyCode, written)
        }
        // Logged, told and audited once per suspension (and again only if the error changes), not on every retry.
        if (already == reason) {
            log.debug("Extension {} still suspended in company {}: {}", manifest.id, companyCode, reason)
            return
        }
        log.error("Extension {} {} suspended in company {}: its migrations failed", manifest.id, manifest.version, companyCode, failure)
        runCatching {
            service.notifyBusinessOwner(tenant, manifest.module) {
                NotificationText(
                    tr("Extensión suspendida: {0}", trIn(I18n.extensionNamespace(manifest.id), manifest.displayName)),
                    tr("No se pudo poner al día la base de datos de la empresa para la versión {0} ({1}). La extensión queda desactivada; el servidor lo vuelve a intentar cada hora y al reiniciar.", manifest.version, reason),
                )
            }
        }.onFailure { log.warn("Business owner of company {} not told about extension {}: {}", companyCode, manifest.id, it.message) }
        service.audit(AuditActor.system(), "extension.suspended", companyCode, manifest.module, service.details("extension" to manifest.id, "version" to manifest.version, "error" to reason))
    }
}
