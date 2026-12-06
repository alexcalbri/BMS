package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.server.i18n.localizedPayload
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.extensions.ServerExtension
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.ModuleDefinition
import com.ideasdeveloper.bms.server.modules.ModuleMcp
import com.ideasdeveloper.bms.server.modules.ModuleNavigation
import com.ideasdeveloper.bms.server.modules.ModuleSummaries
import com.ideasdeveloper.bms.modules.crm.screens.CrmNavigation
import com.ideasdeveloper.bms.modules.crm.summaries.CrmSummaries
import com.ideasdeveloper.bms.server.notifications.ModuleNotifier
import com.ideasdeveloper.bms.server.modules.SettingsTable
import com.ideasdeveloper.bms.server.modules.ModuleJob
import com.ideasdeveloper.bms.server.modules.ModulePermissionDefinition
import com.ideasdeveloper.bms.server.modules.CustomerTimeline
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.modules.UserIdentity
import com.ideasdeveloper.bms.server.modules.ServerModule
import com.ideasdeveloper.bms.server.modules.ServerModuleProvider
import com.ideasdeveloper.bms.server.mail.SmtpSettings
import com.ideasdeveloper.bms.server.modules.requireModuleAccess
import com.ideasdeveloper.bms.server.outbound.OutboundQueue
import com.ideasdeveloper.bms.server.storage.StorageQuotaException
import com.ideasdeveloper.bms.ui.ModuleUiEntry
import com.ideasdeveloper.bms.ui.UiJson
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiScreen
import com.ideasdeveloper.bms.ui.UiSuggestions
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.server.response.respondOutputStream
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.contentType
import com.ideasdeveloper.bms.ui.UiFileRef
import java.net.URLDecoder
import com.ideasdeveloper.bms.ui.UiTone
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import com.ideasdeveloper.bms.server.ui.isUiAutosave
import com.ideasdeveloper.bms.server.ui.respondAutosaveError
import com.ideasdeveloper.bms.server.ui.respondFormSaved
import com.ideasdeveloper.bms.modules.crm.routes.CrmAutosave
import com.ideasdeveloper.bms.modules.crm.routes.CrmAutosaveReplies
import com.ideasdeveloper.bms.modules.crm.routes.CrmAutosaveReply
import com.ideasdeveloper.bms.modules.crm.leads.CrmDeferredEvents
import com.ideasdeveloper.bms.server.http.PublicOrigin
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import io.ktor.server.request.receiveParameters
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.time.LocalDateTime
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.routes.CrmScreenActions
import com.ideasdeveloper.bms.modules.crm.automation.CrmAutomationEngine
import com.ideasdeveloper.bms.modules.crm.automation.CrmAutomationStore
import com.ideasdeveloper.bms.modules.crm.customers.CrmCustomerEvents
import com.ideasdeveloper.bms.modules.crm.customers.CrmCustomerTimeline
import com.ideasdeveloper.bms.modules.crm.customers.CrmLeadEvents
import com.ideasdeveloper.bms.modules.crm.mail.CrmMailMigration
import com.ideasdeveloper.bms.modules.crm.mcp.CrmMcpTools
import com.ideasdeveloper.bms.modules.crm.people.CrmNotify
import com.ideasdeveloper.bms.modules.crm.screens.CrmDownloads
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensionPermissions
import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.api.CrmInbound
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.modules.crm.importing.CrmImportSources

object CrmServerModule : ServerModule {
    override val migrationPaths = listOf(
        "modules/crm/migrations/V001__create_crm.sql",
        "modules/crm/migrations/V002__inbox_and_channels.sql",
        "modules/crm/migrations/V003__meta_channels.sql",
        "modules/crm/migrations/V004__encuentra24.sql",
        "modules/crm/migrations/V005__wordpress_and_items.sql",
        "modules/crm/migrations/V006__cloudbeds.sql",
        "modules/crm/migrations/V007__imports.sql",
        "modules/crm/migrations/V008__monday_token.sql",
        "modules/crm/migrations/V009__monday_background_read.sql",
        "modules/crm/migrations/V010__custom_fields_and_attachments.sql",
        "modules/crm/migrations/V011__attachments_in_file_storage.sql",
        "modules/crm/migrations/V012__import_fields_and_files.sql",
        "modules/crm/migrations/V013__meta_channel_tokens.sql",
        "modules/crm/migrations/V014__meta_server_app.sql",
        "modules/crm/migrations/V015__exit_automation_and_show_archived.sql",
        "modules/crm/migrations/V016__leads_view_preference.sql",
        "modules/crm/migrations/V017__lead_owners.sql",
        "modules/crm/migrations/V018__lead_mentions.sql",
        "modules/crm/migrations/V019__field_sections_and_stay_dates.sql",
        "modules/crm/migrations/V020__system_sections.sql",
        "modules/crm/migrations/V021__automations_templates_translation.sql",
        "modules/crm/migrations/V022__extensions_and_secrets.sql",
        "modules/crm/migrations/V023__translate_staff_notes.sql",
        "modules/crm/migrations/V024__import_job_actor.sql",
        "modules/crm/migrations/V025__stage_color.sql",
        "modules/crm/migrations/V026__list_columns.sql",
        "modules/crm/migrations/V027__autosave.sql",
        "modules/crm/migrations/V028__field_translations.sql",
        "modules/crm/migrations/V029__fields_require_section.sql",
        "modules/crm/migrations/V030__text_intake.sql",
    )

    override val runtimeTables = listOf(
        "crm_settings",
        "crm_stages",
        "crm_interests",
        "crm_user_interests",
        "crm_leads",
        "crm_lead_owners",
        "crm_lead_mentions",
        "crm_activity",
        "crm_identities",
        "crm_messages",
        "crm_mail_settings",
        "crm_email_templates",
        "crm_outbox",
        "crm_spam_settings",
        "crm_spam_log",
        "crm_user_settings",
        "crm_lead_items",
        "crm_reservations",
        "crm_import_jobs",
        "crm_import_rows",
        "crm_import_presets",
        "crm_field_sections",
        "crm_field_definitions",
        "crm_attachments",
        "crm_template_translations",
        "crm_automations",
        "crm_automation_runs",
        "crm_text_queue",
    )

    /**
     * A duplicated company gets the same pipeline, interests, custom fields, templates, spam rules
     * and import presets. Leads, conversations and per-user settings stay behind, and so do the
     * integrations (mail and the ones the extensions bring): they are connected again.
     */
    override val duplicatedSettings = listOf(
        // The translation key is a credential of the integration: the copy connects it again.
        SettingsTable("crm_settings", reset = mapOf("digest_sent_on" to null, "translation_api_key" to "", "extensions_migrated_at" to null)),
        SettingsTable("crm_stages"),
        SettingsTable("crm_interests"),
        SettingsTable("crm_field_sections"),
        // Fields created by an extension of the original company are the copy's own: its extensions start uninstalled.
        SettingsTable("crm_field_definitions", reset = mapOf("extension_id" to null)),
        SettingsTable("crm_email_templates"),
        // Rules come off and forget who they notified (users are not copied); stages, templates and fields keep their ids, so the rest still points to them.
        SettingsTable("crm_automations", reset = mapOf("enabled" to false, "notify_user_ids" to "[]")),
        SettingsTable("crm_spam_settings"),
        SettingsTable("crm_import_presets"),
    )

    // Integrations of the CRM that each company installs on its own (EXTENSIONS.md). All of them are packages now (extensions/...): none ships bundled.
    override val bundledExtensions: List<ServerExtension>
        get() = emptyList()

    override fun linkExtensions(extensions: List<ServerExtension>) {
        CrmModuleExtensions.link(extensions)
    }

    override val mcp: ModuleMcp
        get() = CrmMcpTools.mcp

    override val navigation: ModuleNavigation
        get() = CrmNavigation

    override val summaries: ModuleSummaries
        get() = CrmSummaries

    override val customerTimeline: CustomerTimeline
        get() = CrmCustomerTimeline.timeline

    private val secretsWarned = java.util.concurrent.atomic.AtomicBoolean(false)

    // Los trabajos del CRM y, despues, los de las extensiones enlazadas (ver CrmExtensionJobs).
    override val jobs: List<ModuleJob>
        get() = ownJobs + CrmExtensionJobs.of(CrmModuleExtensions.linkedExtensions(), ownJobs.map { it.id })

    private val ownJobs = listOf(
        // Notifications, digests and scheduled emails queued in crm_outbox.
        ModuleJob("outbox", Duration.ofMinutes(1)) { context ->
            val smtp = CrmMail.smtp(context.tenant, context.access.serverMail, context.access.secrets)
            if (smtp == null) CrmNotify.warnNoSmtp(context.tenant, context.companyCode)
            CrmNotify.sendQueued(context.tenant, smtp, 30)
        },
        // Una sola vez por empresa: el SMTP propio que tuviera el CRM pasa al SMTP de la empresa (company_mail_settings); gana sobre el de Hotspot.
        ModuleJob("mail-migration", Duration.ofMinutes(5)) { context ->
            val log = org.slf4j.LoggerFactory.getLogger("CrmMailMigration")
            val result = CrmMailMigration.run(context.tenant, context.access.secrets)
            when (result.outcome) {
                CrmMailMigration.Outcome.Migrated -> log.info("CRM {}: SMTP propio del CRM sembrado en el SMTP de la empresa (fuente: CRM, {}).", context.companyCode, result.detail)
                CrmMailMigration.Outcome.KeptCompany -> log.info("CRM {}: la empresa ya tenia SMTP; no se pisa y se descarta el del CRM ({}).", context.companyCode, result.detail)
                CrmMailMigration.Outcome.Skipped -> log.info("CRM {}: SMTP propio del CRM sin uso, se limpia ({}).", context.companyCode, result.detail)
                CrmMailMigration.Outcome.Waiting -> log.warn("CRM {}: el SMTP propio del CRM sigue sin migrar ({}).", context.companyCode, result.detail)
                CrmMailMigration.Outcome.Failed -> log.warn("CRM {}: {}.", context.companyCode, result.detail)
                CrmMailMigration.Outcome.Absent -> Unit
            }
        },
        ModuleJob("digest", Duration.ofMinutes(15)) { context -> CrmNotify.digestIfDue(context.tenant, LocalDateTime.now()) },
        // Follow-ups due: in-app notice (and email) to the assigned users, once per lead and date.
        ModuleJob("followups", Duration.ofMinutes(15)) { context -> CrmNotify.followUpsDue(context.tenant, context.notifier, java.time.Instant.now()) },
        // Replies of customers by email.
        ModuleJob("imap", Duration.ofMinutes(5)) { context -> readMailbox(context.tenant, context.access.secrets) },
        // New-lead notices, webhook and automations that wait for the form to be left (or 2 minutes).
        ModuleJob("lead-deferred-events", Duration.ofMinutes(1)) { context -> CrmDeferredEvents.flushDue(context.tenant, context.notifier) },
        // Date automations: run (once per lead and value of the date) or warn about missing data.
        ModuleJob("automations", Duration.ofMinutes(5)) { context -> CrmAutomationEngine.runDue(context.tenant, context.notifier) },
        // Event automations (lead created, stage or field changed, new message) are queued when the event happens and run here, up to 50 a minute;
        // runs stuck in "running" are marked failed.
        ModuleJob("automation-events", Duration.ofMinutes(1)) { context -> CrmAutomationEngine.processPending(context.tenant, context.notifier) },
        // Old rows of crm_automation_runs: 90 days, except the date and warning keys (a year).
        ModuleJob("automations-purge", Duration.ofHours(24)) { context -> CrmAutomationStore.purge(context.tenant) },
        // Archive after check-out (without the reservations extension): leads of the chosen stages whose end date arrived.
        ModuleJob("exit-archive", Duration.ofMinutes(15)) { context -> CrmExit.archiveDue(context.tenant, java.time.Instant.now()) },
        // Imports: what the external sources queued (CrmImportSources) is read, then imports in progress apply 300 rows
        // a minute: the generic runner first and then the one of each source.
        ModuleJob("import", Duration.ofMinutes(1), longRunning = true, run = { context ->
            CrmImportSources.readQueued(context.tenant)
            CrmImportSources.runPending(context.tenant, 300, java.time.LocalDate.now(), context.access.files(context.companyCode, CrmModule.id))
        }),
        // Once per company (and again until the master key exists): the plain-text secrets of the CRM are sealed.
        ModuleJob("extensions-migration", Duration.ofMinutes(10)) { context ->
            val sealed = CrmSecrets.migrateTenant(context.tenant, context.access.secrets)
            if (sealed > 0) {
                org.slf4j.LoggerFactory.getLogger("CrmExtensions").info("CRM {}: {} secreto(s) cifrados.", context.companyCode, sealed)
            } else if (!context.access.secrets.available && secretsWarned.compareAndSet(false, true)) {
                org.slf4j.LoggerFactory.getLogger("CrmExtensions").warn("CRM: sin BMS_MASTER_KEY los secretos de las integraciones siguen sin cifrar.")
            }
        },
        // Free text of the leads saved in Spanish (TRADUCCION_DATOS_DISENO.md): the queue of V030 and the backfill of the old leads, up to 40
        // a minute and 20 s a run. Its own lane: a run every minute per company must not queue the imports behind it.
        ModuleJob("text-intake", Duration.ofMinutes(1), lane = "text-intake") { context ->
            com.ideasdeveloper.bms.modules.crm.texts.CrmTextIntake.run(context.tenant, context.access.textTranslation.intake)
        },
        // Stored files of removed attachments, deleted leads and forms never saved.
        ModuleJob("attachments-cleanup", Duration.ofMinutes(15)) { context ->
            CrmAttachments.cleanup(context.tenant, context.access.files(context.companyCode, CrmModule.id))
        },
        // Delivers the queue of notices to the external services (extensions with crm.leads.export), with retries.
        OutboundQueue.job(CrmModule.id, CrmOutboundSource, { CrmModuleExtensions.outboundSinks() }) { context -> context.access.files(context.companyCode, CrmModule.id) },
    )

    /** Reads new mail of the company's mailbox into the conversation of each sender's lead. */
    private fun readMailbox(tenant: Connection, secrets: com.ideasdeveloper.bms.server.security.SecretBox) {
        val settings = CrmMail.load(tenant)
        if (!settings.imapReady) return
        // El remitente del SMTP de la empresa: sus propios correos no se importan como respuestas de clientes.
        val ownFrom = CrmMail.companySmtp(tenant, secrets)?.from
        val (validity, last) = try {
            CrmMail.poll(settings, 50, ownFrom) { mail ->
                CrmInbox.receive(
                    tenant,
                    CrmInbound(
                        channel = "email",
                        name = mail.fromName,
                        email = mail.fromEmail,
                        message = CrmMail.withoutQuote(mail.text),
                        subject = mail.subject,
                        messageId = mail.messageId,
                        source = "Correo",
                        sentAt = mail.sentAt,
                    ),
                ) { leadId -> CrmNotify.newLead(tenant, leadId) }
            }
        } catch (failure: Exception) {
            CrmMail.recordPoll(tenant, null, null, failure.message ?: failure.javaClass.simpleName)
            return
        }
        CrmMail.recordPoll(tenant, validity, last, "")
    }

    override val definition = ModuleDefinition(
        id = CrmModule.id,
        displayName = CrmModule.displayName,
        description = "Leads ligados a Clientes con pipeline de etapas, seguimientos, actividad e intereses opcionales que reparten los leads entre usuarios.",
        version = "0.46.0",
        minCoreVersion = "0.25.0",
        minAppVersion = "0.16.0",
        supportsExtensions = true,
        permissions = listOf(
            ModulePermissionDefinition(CrmScreens.View, "Usar el CRM", "Permite ver el pipeline, los leads y los seguimientos de sus intereses o asignados."),
            ModulePermissionDefinition(CrmScreens.Manage, "Gestionar leads", "Permite crear y editar leads, moverlos de etapa y agregar notas. Quien es mencionado en una nota puede leer ese lead y responder con notas sin este permiso."),
            ModulePermissionDefinition(CrmScreens.Delete, "Eliminar leads", "Permite eliminar leads (el cliente queda en Clientes)."),
            ModulePermissionDefinition(CrmScreens.Reception, "Recepcion de leads", "Permite ver y categorizar los leads que aun no tienen interes."),
            ModulePermissionDefinition(CrmScreens.SeeAll, "Ver todos los leads", "Permite ver los leads de todos los intereses y filtrarlos por interes."),
            ModulePermissionDefinition(CrmScreens.Assign, "Asignar leads", "Permite elegir a quienes se asigna un lead (puede ser mas de uno) y aprobar o descartar las sugerencias."),
            ModulePermissionDefinition(CrmScreens.Settings, "Configurar CRM", "Permite cambiar etapas, intereses, correo, plantillas, anti-spam y avisos del equipo."),
        ),
        ui = ModuleUiEntry(type = "native", entry = CrmScreens.UiRoute, home = "home"),
        extensionPermissions = CrmExtensionPermissions.all,
    )

    override fun routes(route: Route, access: ModuleAccessService) {
        CrmCustomerEvents.access = access
        // The dynamic translation of Core (stage names, notes) asks the provider configured in the CRM settings of each company.
        access.registerTextTranslator(CrmModule.id, CrmTranslate.textTranslator())
        CrmLeadEvents.access = access
        // Secrets of the integrations are sealed with the key of each company database (CrmSecrets).
        CrmSecrets.box = access.secrets
        // The integrations are extensions (los paquetes en extensions/...): their public routes live under /modules/crm/extensions/<id>.
        // The old /modules/crm/meta/..., /modules/crm/hooks/... and /modules/crm/wordpress/... routes no longer answer.

        route.route(CrmScreens.UiRoute) {
            // Files of the lead forms: uploads wait for the form to be saved (see CrmAttachments).
            post("/files") {
                val permissions = call.requireModuleAccess(access, CrmModule.id) ?: return@post
                if (!permissions.has(CrmScreens.Manage)) {
                    return@post call.respond(HttpStatusCode.Forbidden, CrmErrorResponse("missing_permission", tr("No tienes permiso para esta accion.")))
                }
                val length = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                if (length != null && length > CrmAttachments.MaxFileBytes) {
                    return@post call.respond(HttpStatusCode.PayloadTooLarge, CrmErrorResponse("too_large", tr("El archivo supera el maximo de {0} MB.", CrmAttachments.MaxFileBytes / (1024 * 1024))))
                }
                fun header(name: String) = call.request.headers[name]?.let { runCatching { URLDecoder.decode(it, Charsets.UTF_8) }.getOrNull() }.orEmpty()
                val name = header("X-File-Name")
                val path = header("X-File-Path")
                val contentType = call.request.contentType().withoutParameters().toString()
                val companyCode = access.companyCode(call)
                    ?: return@post call.respond(HttpStatusCode.BadRequest, CrmErrorResponse("MISSING_COMPANY", tr("La empresa es requerida.")))
                // Storage quota of the company (STORAGE_QUOTA.md): refused before reading the body.
                val files = access.files(companyCode, CrmModule.id)
                try {
                    files.checkRoom(length)
                } catch (refused: StorageQuotaException) {
                    return@post call.respond(HttpStatusCode.fromValue(refused.httpStatus), CrmErrorResponse(refused.code, refused.message.orEmpty()))
                }
                // The body goes straight to the file storage; it is never held in memory whole.
                val body = call.receiveChannel().toInputStream()
                val result = withContext(Dispatchers.IO) {
                    access.tenantConnectionForCompany(companyCode)?.use { tenant ->
                        runCatching {
                            val actor = CrmRepository.actor(tenant, permissions, access.userIdentity(tenant, permissions))
                            CrmAttachments.upload(tenant, files, name, path, contentType, body, actor.name)
                        }
                    }
                } ?: return@post call.respond(HttpStatusCode.Forbidden, CrmErrorResponse("TENANT_UNAVAILABLE", tr("No se pudo abrir la empresa.")))
                result.fold(
                    onSuccess = { ref -> call.respondText(UiJson.encodeToString(UiFileRef.serializer(), ref), ContentType.Application.Json) },
                    onFailure = { failure ->
                        when (failure) {
                            is CrmValidationException -> call.respond(HttpStatusCode.BadRequest, CrmErrorResponse("invalid_file", failure.message.orEmpty()))
                            // Quota, free-disk floor or uploads in progress reached while the body arrived: no file is left.
                            is StorageQuotaException -> call.respond(HttpStatusCode.fromValue(failure.httpStatus), CrmErrorResponse(failure.code, failure.message.orEmpty()))
                            else -> call.respond(HttpStatusCode.InternalServerError, CrmErrorResponse("DATABASE_ERROR", tr("No se pudo guardar el archivo.")))
                        }
                    },
                )
            }

            // A file of a lead the user can see, or a pending upload (only its id, just returned to the uploader, reaches it).
            get("/files/{id}") {
                val permissions = call.requireModuleAccess(access, CrmModule.id) ?: return@get
                val id = call.parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                    ?: return@get call.respond(HttpStatusCode.NotFound)
                val companyCode = access.companyCode(call)
                    ?: return@get call.respond(HttpStatusCode.BadRequest, CrmErrorResponse("MISSING_COMPANY", tr("La empresa es requerida.")))
                val file = withContext(Dispatchers.IO) {
                    access.tenantConnectionForCompany(companyCode)?.use { tenant ->
                        CrmAttachments.file(tenant, access.files(companyCode, CrmModule.id), id)?.takeIf { stored ->
                            val leadId = stored.leadId ?: return@takeIf permissions.has(CrmScreens.Manage)
                            val lead = CrmRepository.lead(tenant, leadId) ?: return@takeIf false
                            // Reading a file is reading the lead: a mention is enough (never for uploading or linking).
                            CrmMentions.access(tenant, CrmRepository.scope(tenant, permissions), lead).canRead
                        }
                    }
                } ?: return@get call.respond(HttpStatusCode.NotFound, CrmErrorResponse("not_found", tr("Ese archivo ya no esta disponible.")))
                call.response.header(
                    HttpHeaders.ContentDisposition,
                    ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, file.ref.name).toString(),
                )
                // The type was written by whoever uploaded the file: only a short safe list is respected, the rest is octet-stream.
                val type = CrmDownloads.contentType(file.contentType)
                call.response.header("X-Content-Type-Options", "nosniff")
                val content = withContext(Dispatchers.IO) { file.open() }
                    ?: return@get call.respond(HttpStatusCode.NotFound, CrmErrorResponse("missing_content", tr("El archivo ya no esta en el almacenamiento del servidor.")))
                call.respondOutputStream(type) { content.use { it.copyTo(this) } }
            }

            // Customers matching the contact typed in the new lead form (UiField.suggest).
            get("/suggest/customers") {
                val permissions = call.requireModuleAccess(access, CrmModule.id) ?: return@get
                if (!permissions.has(CrmScreens.Manage)) {
                    return@get call.respond(HttpStatusCode.Forbidden, CrmErrorResponse("missing_permission", tr("No tienes permiso para esta accion.")))
                }
                val query = call.request.queryParameters
                call.respondTenant(access, UiSuggestions.serializer()) { tenant ->
                    CrmScreens.customerSuggestions(
                        CrmRepository.customerSuggestions(
                            tenant,
                            // Without "see all" only customers with a lead in the user's scope are suggested.
                            CrmRepository.scope(tenant, permissions),
                            field = query["field"].orEmpty(),
                            query = query["q"].orEmpty().take(200),
                            email = query["email"].orEmpty().take(254),
                            phone = query["phone"].orEmpty().take(40),
                        ),
                    )
                }
            }

            // Users the note of a lead can mention, while "@" is typed (UiSuggest.trigger). Same rule as adding a note:
            // without it (or for a lead the user cannot reach) the list is empty.
            get("/suggest/mentions") {
                val permissions = call.requireModuleAccess(access, CrmModule.id) ?: return@get
                val query = call.request.queryParameters
                call.respondTenant(access, UiSuggestions.serializer()) { tenant ->
                    val context = CrmScreens.Context.load(tenant, permissions)
                    val lead = query["lead"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }?.let { CrmRepository.lead(tenant, it) }
                    // Only who can give access by mentioning (lead inside their scope + manage): a mention-only reader gets nothing.
                    val allowed = lead != null && permissions.has(CrmScreens.View) && permissions.has(CrmScreens.Manage) &&
                        CrmMentions.canGrant(context.readAccess(lead))
                    if (!allowed) UiSuggestions()
                    else CrmMentions.suggestions(CrmMentions.suggest(context.mentionable, query["q"].orEmpty().take(100), context.scope.userId))
                }
            }

            get("/{screen}") {
                val permissions = call.requireModuleAccess(access, CrmModule.id) ?: return@get
                // The id as asked (old routes like "pipeline" or "bulk" open their own view or tab); build() resolves it.
                val screen = call.screenId(permissions, canonical = false) ?: return@get
                val params = call.request.queryParameters.entries().associate { it.key to it.value.firstOrNull().orEmpty() }
                call.respondScreen(access) { tenant -> CrmScreens.build(screen, CrmScreens.Context.load(tenant, permissions, access.serverMail, PublicOrigin.forRequest(call)), params) }
            }

            post("/{screen}") {
                val permissions = call.requireModuleAccess(access, CrmModule.id) ?: return@post
                val screen = call.screenId(permissions) ?: return@post
                val params = call.request.queryParameters.entries().associate { it.key to it.value.firstOrNull().orEmpty() }
                val body = call.receiveText()
                val values = runCatching { UiJson.parseToJsonElement(body).jsonObject.mapValues { it.value.jsonPrimitive.contentOrNull.orEmpty() } }.getOrNull().orEmpty()
                val required = when (screen) {
                    "settings", "automations", "mail", "templates", "spam", "team", "integrations", "import", "importjob" -> CrmScreens.Settings
                    // Approving or discarding a suggestion needs canAssign (assign or see-all), checked in action().
                    "lead" -> when (params["op"]) {
                        "delete" -> CrmScreens.Delete
                        "approve", "discard" -> null
                        // Answering with a note is also open to who was mentioned in the lead (checked in action()).
                        "note" -> null
                        else -> CrmScreens.Manage
                    }
                    // Las pantallas de una extension piden el permiso de su seccion.
                    else -> CrmScreenProviders.section(screen)?.second?.permission ?: CrmScreens.Manage
                }
                if (required != null && !permissions.has(required)) {
                    return@post call.respond(HttpStatusCode.Forbidden, CrmErrorResponse("missing_permission", tr("No tienes permiso para esta accion.")))
                }
                if (call.isUiAutosave()) {
                    return@post call.respondAutosave(access, permissions, screen, params, values)
                }
                call.respondScreen(access) { tenant -> CrmScreenActions.run(tenant, permissions, access.serverMail, PublicOrigin.forRequest(call), screen, params, values, access.userIdentity(tenant, permissions), access.notificationsFor(CrmModule.id)) }
            }
        }
    }

    private suspend fun ApplicationCall.screenId(permissions: ModulePermissions, canonical: Boolean = true): String? {
        val requested = parameters["screen"].orEmpty()
        val screen = if (requested == "home") CrmScreens.home(permissions) else requested.takeIf { CrmScreens.isScreen(it) }?.let { if (canonical) CrmScreens.canonical(it) else it }
        if (screen == null) respond(HttpStatusCode.NotFound, CrmErrorResponse("UNKNOWN_SCREEN", tr("Seccion no encontrada o sin permisos.")))
        return screen
    }

    // The automatic save of a form (X-Ui-Autosave: 1): the same actions as the buttons, answered as a UiFormSaved (AUTOGUARDADO_CONTRATO.md).
    private suspend fun ApplicationCall.respondAutosave(access: ModuleAccessService, permissions: ModulePermissions, screen: String, params: Map<String, String>, values: Map<String, String>) {
        val companyCode = access.companyCode(this)
            ?: return respond(HttpStatusCode.BadRequest, CrmErrorResponse("MISSING_COMPANY", tr("La empresa es requerida.")))
        val connection = withContext(Dispatchers.IO) { access.tenantConnectionForCompany(companyCode) }
            ?: return respond(HttpStatusCode.Forbidden, CrmErrorResponse("TENANT_UNAVAILABLE", tr("No se pudo abrir la empresa.")))
        try {
            val reply = connection.use { tenant ->
                withContext(Dispatchers.IO) {
                    CrmAutosaveReplies.of(
                        CrmAutosave.run(
                            tenant, permissions, access.serverMail, PublicOrigin.forRequest(this@respondAutosave), screen, params, values,
                            access.userIdentity(tenant, permissions), access.notificationsFor(CrmModule.id),
                        ),
                    )
                }
            }
            when (reply) {
                is CrmAutosaveReply.Form -> respondFormSaved(reply.status, reply.body)
                is CrmAutosaveReply.Refused -> respondAutosaveError(reply.status, reply.code, reply.message)
            }
        } catch (failure: SQLException) {
            respond(HttpStatusCode.InternalServerError, CrmErrorResponse("DATABASE_ERROR", tr("No se pudo completar la operacion.")))
        }
    }

    // Opens the tenant database of the authorized company, runs [block] and responds with its screen.
    private suspend fun ApplicationCall.respondScreen(access: ModuleAccessService, block: (Connection) -> UiScreen) =
        respondTenant(access, UiScreen.serializer(), block)

    // Opens the tenant database of the authorized company, runs [block] and responds with its result as JSON.
    private suspend fun <T> ApplicationCall.respondTenant(access: ModuleAccessService, serializer: KSerializer<T>, block: (Connection) -> T) {
        val companyCode = access.companyCode(this)
            ?: return respond(HttpStatusCode.BadRequest, CrmErrorResponse("MISSING_COMPANY", tr("La empresa es requerida.")))
        val connection = withContext(Dispatchers.IO) { access.tenantConnectionForCompany(companyCode) }
            ?: return respond(HttpStatusCode.Forbidden, CrmErrorResponse("TENANT_UNAVAILABLE", tr("No se pudo abrir la empresa.")))
        try {
            val result = connection.use { tenant -> withContext(Dispatchers.IO) { block(tenant) } }
            respondText(UiJson.encodeToString(serializer, localizedPayload(result)), ContentType.Application.Json)
        } catch (failure: SQLException) {
            respond(HttpStatusCode.InternalServerError, CrmErrorResponse("DATABASE_ERROR", tr("No se pudo completar la operacion.")))
        }
    }
}

@Serializable
data class CrmErrorResponse(val code: String, val message: String)

class CrmServerModuleProvider : ServerModuleProvider {
    override fun create(): ServerModule = CrmServerModule
}
