package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.modules.crm.fields.CrmFieldTexts

import com.ideasdeveloper.bms.modules.crm.providers.CrmProviderGuard
import com.ideasdeveloper.bms.modules.crm.providers.CrmLegacyIds
import com.ideasdeveloper.bms.modules.crm.api.CrmScreenContext
import com.ideasdeveloper.bms.server.i18n.localizedFor
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.mail.SmtpSettings
import com.ideasdeveloper.bms.ui.UiBadge
import com.ideasdeveloper.bms.ui.UiBoard
import com.ideasdeveloper.bms.ui.UiBoardCard
import com.ideasdeveloper.bms.ui.UiBoardColumn
import com.ideasdeveloper.bms.ui.UiButton
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiField
import com.ideasdeveloper.bms.ui.UiFieldValues
import com.ideasdeveloper.bms.ui.UiSuggestions
import com.ideasdeveloper.bms.ui.UiSuggestion
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiGrid
import com.ideasdeveloper.bms.ui.UiList
import com.ideasdeveloper.bms.ui.UiListItem
import com.ideasdeveloper.bms.ui.UiMetric
import com.ideasdeveloper.bms.ui.UiNavItem
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiOpenExtensions
import com.ideasdeveloper.bms.ui.UiNavigation
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.modules.crm.routes.CrmSettingsAutosave
import com.ideasdeveloper.bms.ui.UiRequest
import com.ideasdeveloper.bms.ui.UiRow
import com.ideasdeveloper.bms.ui.UiScreen
import com.ideasdeveloper.bms.ui.UiText
import com.ideasdeveloper.bms.ui.UiTextStyle
import com.ideasdeveloper.bms.ui.UiTone
import java.sql.Connection
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.screens.CrmSettingsScreens.settings
import com.ideasdeveloper.bms.modules.crm.screens.CrmLeadDetailScreens.fileValues
import com.ideasdeveloper.bms.modules.crm.screens.CrmLeadDetailScreens.newLead
import com.ideasdeveloper.bms.modules.crm.screens.CrmLeadDetailScreens.leadDetail
import com.ideasdeveloper.bms.modules.crm.actions.CrmBoardActions
import com.ideasdeveloper.bms.modules.crm.mail.CrmTexts
import com.ideasdeveloper.bms.modules.crm.screens.CrmAdminScreens
import com.ideasdeveloper.bms.modules.crm.screens.CrmAutomationScreens
import com.ideasdeveloper.bms.modules.crm.screens.CrmExitScreens
import com.ideasdeveloper.bms.modules.crm.screens.CrmImportScreens
import com.ideasdeveloper.bms.modules.crm.screens.CrmLeadTable
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensions
import com.ideasdeveloper.bms.modules.crm.api.CrmField
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmLeadFilter
import com.ideasdeveloper.bms.modules.crm.api.CrmScope
import com.ideasdeveloper.bms.modules.crm.api.CrmStage
import com.ideasdeveloper.bms.modules.crm.api.CrmUser
import com.ideasdeveloper.bms.modules.crm.api.StageKind
import com.ideasdeveloper.bms.modules.crm.api.StageTone
import com.ideasdeveloper.bms.modules.crm.api.CrmPermissionIds
import com.ideasdeveloper.bms.modules.crm.api.CrmRoutes

/** CRM screens built from generic UI pieces; the app draws them with the user's theme. */
object CrmScreens {
    const val UiRoute = CrmRoutes.UiRoute

    const val View = CrmPermissionIds.View
    const val Manage = CrmPermissionIds.Manage
    const val Delete = CrmPermissionIds.Delete
    const val Reception = CrmPermissionIds.Reception
    const val SeeAll = CrmPermissionIds.SeeAll
    const val Settings = CrmPermissionIds.Settings
    const val Assign = CrmPermissionIds.Assign

    val MentionedBadge = msg("Mencionado")
    private const val BoardPerStage = 30
    internal const val PageSize = 50
    private val AllOption = msg("Todos")
    private val MineOption = msg("Mis leads")

    // [alsoPermission] opens the section too (assigners reach the suggestions in "Sin calificar").
    private data class Section(val id: String, val label: String, val permission: String, val alsoPermission: String? = null) {
        fun allows(permissions: ModulePermissions) = permissions.has(permission) || alsoPermission != null && permissions.has(alsoPermission)
    }

    // The menu: Nuevo lead, Leads (pipeline and list), Sin calificar, Seguimientos and Configuracion (tabs).
    private val sections = listOf(
        Section("new", msg("Nuevo lead"), Manage),
        Section("leads", msg("Leads"), View),
        // Id "reception" and the Reception permission stay: "Recepcion" is a role.
        Section("reception", msg("Sin calificar"), Reception, alsoPermission = Assign),
        Section("followups", msg("Seguimientos"), View),
        Section("settings", msg("Configuracion"), Settings),
    )

    /** A tab of "Configuracion": [screen] is the id that opens it (the old section ids), [permission] who sees the tab. */
    class SettingsTab(val screen: String, val label: String, val permission: String)

    private val settingsTabs = listOf(
        SettingsTab("settings", msg("General"), Settings),
        SettingsTab("automations", msg("Automatizaciones"), Settings),
        SettingsTab("team", msg("Equipo"), Settings),
        SettingsTab("mail", msg("Correo"), Settings),
        SettingsTab("templates", msg("Plantillas"), Settings),
        SettingsTab("spam", msg("Anti-spam"), Settings),
        SettingsTab("integrations", msg("Integraciones"), Settings),
        SettingsTab("import", msg("Importar"), Settings),
    )

    // Screens outside the menu: the lead detail, the "pipeline" view of Leads, the other tabs of Configuracion
    // (their old section ids) and the screens opened from a lead or an import.
    private val hidden = mapOf("lead" to View, "pipeline" to View, "importjob" to Settings) +
        settingsTabs.filter { it.screen != "settings" }.associate { it.screen to it.permission }

    // Old screen ids that still open: "Asignaciones" now lives in "Sin calificar" and "Acciones en lote" in the list of Leads.
    private val aliases = mapOf("assignments" to "reception", "bulk" to "leads")

    // Only the fixed aliases of the CRM: it never asks the providers (their sections are validated against it).
    private fun ownCanonical(id: String) = aliases[id] ?: id

    /** The screen an old id opens: the CRM aliases, and the ones a provider declared and CrmLegacyIds allows ("rooms" -> "cloudbeds_rooms"). */
    fun canonical(id: String): String = aliases[id] ?: CrmScreenProviders.aliasTarget(id) ?: id

    /** Whether [id] is one of the old screen ids a provider attends (opened from a lead: it is framed under Leads). */
    private fun isLegacyScreen(id: String) = id in CrmLegacyIds.screenAliases || id in CrmLegacyIds.screenAliases.values

    // View of Leads an old route opens ("pipeline", "bulk"); null: the one the user used last.
    private val forcedViews = mapOf("pipeline" to "pipeline", "bulk" to "list")

    fun forcedView(id: String): String? = forcedViews[id]

    const val ViewKey = "view"
    const val ViewPipeline = "pipeline"
    const val ViewList = "list"
    internal val leadViewIds = setOf(ViewPipeline, ViewList)

    /** The view sent with the request wins over the remembered one; none (or an unknown one) keeps the remembered one. */
    fun resolveLeadsView(param: String?, stored: String): String = param?.takeIf { it in leadViewIds } ?: stored.takeIf { it in leadViewIds } ?: ViewPipeline

    // The tab of Configuracion a screen belongs to (null: it is not in Configuracion).
    fun settingsTabOf(id: String): String? = canonical(id).let { screen -> if (screen == "importjob") "import" else screen.takeIf { s -> settingsTabs.any { it.screen == s } } }

    /** Screens of the tabs of Configuracion the user sees (a tab with its own permission hides without it). */
    fun visibleTabs(permissions: ModulePermissions): List<String> = settingsTabs.filter { permissions.has(it.permission) }.map { it.screen }

    // Menu item a screen belongs to.
    private fun menuItemOf(screen: String): String = when {
        screen in setOf("pipeline", "leads", "lead") || isLegacyScreen(screen) -> "leads"
        settingsTabOf(screen) != null -> "settings"
        else -> CrmScreenProviders.section(screen)?.let { (provider, section) ->
            // Una seccion oculta de una extension marca su propio id, o la primera del menu del mismo proveedor.
            if (section.inMenu) section.id else CrmScreenProviders.sections(provider).firstOrNull { it.inMenu }?.id ?: section.id
        } ?: screen
    }

    /** Si [id] es una pantalla propia del CRM (las de las extensiones no cuentan). */
    internal fun isOwnScreen(id: String) = ownCanonical(id).let { screen -> sections.any { it.id == screen } || screen in hidden }

    fun isScreen(id: String) = isOwnScreen(id) || CrmScreenProviders.section(canonical(id)) != null

    fun permissionFor(screen: String): String? = canonical(screen).let { id ->
        sections.firstOrNull { it.id == id }?.permission ?: hidden[id] ?: CrmScreenProviders.section(id)?.second?.permission
    }

    // First screen a user opens: the leads, then what is waiting for them, then the rest.
    private val homeOrder = listOf("leads", "reception", "followups", "new", "settings")

    fun home(permissions: ModulePermissions): String? = homeOrder.firstOrNull { canOpen(it, permissions) }

    // Whether the user may open the screen [id] (a section with an alternative permission counts both).
    fun canOpen(id: String, permissions: ModulePermissions): Boolean {
        val screen = canonical(id)
        sections.firstOrNull { it.id == screen }?.let { return it.allows(permissions) }
        hidden[screen]?.let { return permissions.has(it) }
        return CrmScreenProviders.section(screen)?.second?.let { permissions.has(it.permission) } ?: false
    }

    // Ids of the sections the user sees in the menu ([interestsEnabled]: no section depends on it today).
    fun menu(permissions: ModulePermissions, interestsEnabled: Boolean): List<String> =
        sections.filter { it.allows(permissions) }.map { it.id }

    /** Everything a screen needs, loaded once per request. */
    class Context(
        override val tenant: Connection,
        override val permissions: ModulePermissions,
        override val scope: CrmScope,
        override val stages: List<CrmStage>,
        val interests: List<CrmInterest>,
        override val users: List<CrmUser>,
        // Server SMTP, used when the company sends with it.
        val serverMail: SmtpSettings? = null,
        // Public origin of this server (https://host), for the webhook URLs shown in Integraciones.
        override val publicBase: String = "",
        override val today: LocalDate = LocalDate.now(),
        // Custom lead fields defined in Configuracion.
        override val fields: List<CrmField> = emptyList(),
        // Sections of the custom fields and the date fields that are the check-in and check-out.
        val sections: List<CrmFieldSection> = emptyList(),
        val stay: CrmStayMapping = CrmStayMapping.None,
    ) : CrmScreenContext {
        val names = CrmNames(users, interests)
        val interestsEnabled get() = scope.interestsEnabled

        // The company works with interests: the switch is on, or it has some in its catalog (switched off later, or created by an import).
        val interestsInUse get() = interestsEnabled || interests.isNotEmpty()
        fun stage(id: UUID) = stages.firstOrNull { it.id == id }

        // Stage names as the viewer reads them (dynamic translation, I18N.md §8); the stored names stay the values. One call per request.
        private val stageLabels: Map<String, String> by lazy {
            val names = stages.map { it.name }
            names.zip(CrmTexts.labels(tenant, permissions.companyCode, names)).toMap()
        }

        /**
         * The names of the fields, their options and the sections as the viewer reads them: manual translation, else automatic (with cache), else the
         * base text. One call for the whole screen; the stored texts stay the values.
         */
        val fieldTexts: CrmFieldTexts.Viewer by lazy { CrmFieldTexts.Viewer.of(tenant, permissions.companyCode, fields, sections) }

        /** The name of a stage in the viewer's language (the name itself when there is no translation). */
        fun stageLabel(name: String): String = stageLabels[name] ?: name

        /** [UiField.optionLabels] for [options] that mix stage names and fixed texts (null when nothing changes). */
        fun optionLabels(options: List<String>): List<String>? = options.map { stageLabels[it] ?: tr(it) }.takeIf { it != options }

        // Interests the user may see and assign (all of them with "see all").
        val usableInterests get() = interests.filter { scope.seesAll || it.id in scope.interests }

        // Who may choose a lead's responsible user: assigners and users that see every lead.
        val canAssign get() = permissions.has(Assign) || scope.seesAll

        // The leads where the user has an active mention (one read, only when needed).
        val mentionedLeadIds: Set<UUID> by lazy { scope.userId?.let { CrmMentions.leadIds(tenant, it) }.orEmpty() }

        /** How the user reaches [lead]: with their scope (full) or only through a mention (read and notes). Writes ask [CrmMentions.LeadAccess.canWrite]. */
        fun readAccess(lead: CrmLead): CrmMentions.LeadAccess =
            if (scope.canSee(lead.interestId, lead.ownerUserIds)) CrmMentions.LeadAccess.Full
            else CrmMentions.leadAccess(scope, lead.interestId, lead.ownerUserIds, lead.id in mentionedLeadIds, lead.archivedAt != null)

        // Users a note can mention: anybody with access to the CRM.
        val mentionable: List<CrmUser> by lazy { CrmRepository.mentionableUsers(tenant) }

        companion object {
            fun load(tenant: Connection, permissions: ModulePermissions, serverMail: SmtpSettings? = null, publicBase: String = "") = Context(
                tenant, permissions, CrmRepository.scope(tenant, permissions),
                CrmRepository.stages(tenant), CrmRepository.interests(tenant), CrmRepository.users(tenant), serverMail, publicBase = publicBase,
                fields = CrmFields.all(tenant), sections = CrmFieldSections.all(tenant), stay = CrmStay.load(tenant),
            )
        }
    }

    fun build(
        requested: String,
        context: Context,
        params: Map<String, String>,
        notice: UiNotice? = null,
        submitted: Map<String, String>? = null,
    ): UiScreen {
        val screen = canonical(requested)
        val permission = permissionFor(screen)
            ?: return frame(context, screen, tr("Lead"), UiNotice(tr("Esa pantalla no existe."), UiTone.Warning), emptyList())
        val section = sections.firstOrNull { it.id == screen }
        CrmScreenProviders.section(screen)?.let { (provider, extensionSection) ->
            if (!context.permissions.has(permission)) {
                return frame(context, screen, extensionSection.label, UiNotice(tr("No tienes permiso para ver esta seccion."), UiTone.Danger), emptyList())
            }
            // An old id ("rooms", "properties") belongs to a lead: it opens inside Leads, only for a lead the user can see.
            val ofLead = requested != screen && CrmLegacyIds.screenAliases[requested] == screen
            if (!ofLead && !CrmScreenProviders.enabled(context.tenant, provider)) {
                return frame(context, screen, extensionSection.label, UiNotice(CrmExtensions.inactiveMessage(provider.extensionId), UiTone.Warning), emptyList())
            }
            val label = if (ofLead) tr(extensionSection.label) else extensionSection.label
            if (ofLead) {
                params["lead"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }?.let { CrmRepository.lead(context.tenant, it) }
                    ?.takeIf { context.scope.canSee(it.interestId, it.ownerUserIds) }
                    ?: return frame(context, "leads", label, UiNotice(tr("Ese lead no existe o no tienes acceso."), UiTone.Warning), emptyList())
            }
            return CrmProviderGuard.callOr(
                provider.extensionId, "screen",
                { frame(context, screen, extensionSection.label, UiNotice(tr("No se pudo abrir esta pantalla de la extension."), UiTone.Danger), emptyList()) },
            ) {
                val body = localizedFor(provider, provider.screen(context, screen, params, submitted))
                if (ofLead) frame(context, "leads", label, notice, body, showTitle = false) else frame(context, screen, extensionSection.label, notice, body)
            }
        }
        val title = when {
            section != null -> tr(section.label)
            screen == "pipeline" -> tr("Leads")
            settingsTabOf(screen) != null -> tr("Configuracion")
            else -> tr("Lead")
        }
        val allowed = section?.allows(context.permissions) ?: context.permissions.has(permission)
        // Old routes: "pipeline" and "bulk" open their own view of Leads; the other screens ignore it.
        val forced = forcedView(requested)
        if (!allowed) {
            return frame(context, screen, title, UiNotice(tr("No tienes permiso para ver esta seccion."), UiTone.Danger), emptyList())
        }
        if (screen == "lead") {
            // Opening the lead also works through a mention (read-only, with notes): see CrmMentions.LeadAccess.
            val lead = params["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }?.let { CrmRepository.lead(context.tenant, it) }
                ?.takeIf { context.readAccess(it).canRead }
                ?: return frame(context, "leads", tr("Lead"), notice ?: UiNotice(tr("Ese lead no existe o no tienes acceso."), UiTone.Warning), leadViews(context, null, emptyMap()))
            return frame(context, "leads", lead.name, notice, leadDetail(context, lead, submitted), showTitle = false)
        }
        val body = when (screen) {
            "pipeline", "leads" -> leadViews(context, forced, params)
            "reception" -> reception(context, params)
            "followups" -> followUps(context, params)
            "new" -> newLead(context, submitted)
            "mail" -> tabBar(context, screen) + CrmAdminScreens.mail(context, submitted)
            "templates" -> tabBar(context, screen) + CrmAdminScreens.templates(context, params, submitted)
            "spam" -> tabBar(context, screen) + CrmAdminScreens.spam(context, submitted)
            "team" -> tabBar(context, screen) + CrmAdminScreens.team(context)
            "integrations" -> tabBar(context, screen) + CrmIntegrationScreens.integrations(context, params, submitted)
            "import" -> tabBar(context, screen) + CrmImportScreens.imports(context, params)
            "importjob" -> tabBar(context, screen) + CrmImportScreens.job(context, params)
            "automations" -> tabBar(context, screen) + automations(context, params, submitted)
            else -> tabBar(context, screen) + settings(context, params, submitted)
        }
        return frame(context, screen, title, notice, body)
    }

    private fun frame(context: Context, selected: String, title: String, notice: UiNotice?, body: List<UiNode>, showTitle: Boolean = true) = UiScreen(
        title = title,
        navigation = UiNavigation(
            title = CrmModule.displayName,
            items = menuItems(context),
            selected = menuItemOf(selected),
        ),
        notice = notice,
        body = (if (showTitle) listOf<UiNode>(UiText(title, UiTextStyle.Title)) else emptyList()) +
            (if (selected in setOf("settings", "spam", "team")) CrmSettingsAutosave.attach(body) else body),
    )

    // Menu items: the own sections, with the active extensions' sections (that the user may open) before "settings".
    private fun menuItems(context: Context): List<UiNavItem> = menuItems(context.tenant, context.permissions, context.interestsEnabled)

    // Also the module's entry of the app's sidebar (CrmNavigation): the same items as the menu of every screen. Only the sidebar
    // ([withSubmenus]) shows the interests under "Leads"; the menu of the screens does not change.
    fun menuItems(tenant: Connection, permissions: ModulePermissions, interestsEnabled: Boolean, withSubmenus: Boolean = false): List<UiNavItem> {
        val own = menu(permissions, interestsEnabled)
        val ownItems = sections.filter { it.id in own }.map { section ->
            val children = if (withSubmenus && section.id == "leads") leadsSubmenu(tenant, permissions, interestsEnabled) else null
            section.id to UiNavItem(section.id, tr(section.label), UiNavigate(section.id), children)
        }
        val extra = CrmScreenProviders.active(tenant).flatMap { provider ->
            CrmScreenProviders.sections(provider).filter { it.inMenu && permissions.has(it.permission) }
                .map { UiNavItem(it.id, it.label, UiNavigate(it.id)) }
        }
        val settingsAt = ownItems.indexOfFirst { it.first == "settings" }.takeIf { it >= 0 } ?: ownItems.size
        return ownItems.map { it.second }.let { it.take(settingsAt) + extra + it.drop(settingsAt) }
    }

    /**
     * Under "Leads": "Todos" and one entry per interest the user may use, each opening Leads filtered by it (the view, list or pipeline, is the
     * one the user last chose). Null without interests: no submenu. The filter travels by the interest's name, as the dropdown of the list does.
     */
    private fun leadsSubmenu(tenant: Connection, permissions: ModulePermissions, interestsEnabled: Boolean): List<UiNavItem>? {
        val interests = CrmRepository.interests(tenant)
        if (!interestsEnabled && interests.isEmpty()) return null
        // With the switch on, a user sees the interests of their scope; with it off there is no scope: every interest is a filter.
        val usable = if (interestsEnabled) CrmRepository.scope(tenant, permissions).let { scope -> interests.filter { scope.seesAll || it.id in scope.interests } } else interests
        if (usable.isEmpty()) return null
        return listOf(UiNavItem("leads-all", tr("Todos"), UiNavigate("leads"))) +
            usable.map { UiNavItem("leads-interest-${it.id}", it.name, UiNavigate("leads", mapOf("fInterest" to it.name))) }
    }

    // Tabs of Configuracion: a row of buttons (the module navigation has one level), the current one in primary.
    private fun tabBar(context: Context, current: String): List<UiNode> {
        val selected = settingsTabOf(current)
        val tabs = settingsTabs.filter { context.permissions.has(it.permission) }
        val buttons = tabs.map { UiButton(tr(it.label), UiNavigate(it.screen), style = if (it.screen == selected) "primary" else "secondary") }
        // Ultima pestana: abre la pantalla nativa de extensiones filtrada al CRM (apps viejas la ignoran).
        val extensions = UiButton(tr("Extensiones"), UiOpenExtensions(CrmModule.id), style = "secondary").takeIf { context.permissions.has(Settings) }
        return listOf(UiRow(buttons + listOfNotNull(extensions)))
    }

    // Tab Automatizaciones: the rules of the company (CrmAutomationScreens) and the exit rule.
    internal fun automations(context: Context, params: Map<String, String>, submitted: Map<String, String>?): List<UiNode> =
        CrmAutomationScreens.tab(context, params, submitted) + CrmExitScreens.card(context, submitted)

    // ---- Filters ----

    // Filter values travel as the names shown in the dropdowns (fInterest, fOwner, fStage, q).
    fun filter(context: Context, params: Map<String, String>): CrmLeadFilter {
        val interest = params["fInterest"].orEmpty()
        val owner = params["fOwner"].orEmpty()
        return CrmLeadFilter(
            interestId = context.interests.firstOrNull { it.name == interest }?.id,
            withoutInterest = interest == CrmForms.NoInterest,
            ownerUserId = if (owner == MineOption) context.scope.userId else context.users.firstOrNull { it.name == owner }?.id,
            unassigned = owner == CrmForms.Unassigned,
            stageId = context.stages.firstOrNull { it.name == params["fStage"] }?.id,
            search = params["q"].orEmpty().take(100),
        )
    }

    // Request parameter with the assigned users (ids separated by comma) a lead form was drawn with.
    const val OwnersBeforeKey = "owners0"

    // Fields of the stage editor with the manual translation of the name, one per language ("stageName_en").
    const val StageTranslationPrefix = "stageName_"

    internal const val ShowArchivedKey = "showArchived"
    private const val ArchivedColumn = "archived"

    // [keep]: the filters and page of the view, so the user comes back to the same place.
    internal fun restoreRequest(lead: CrmLead, from: String?, keep: Map<String, String> = emptyMap()) =
        UiRequest(UiRoute + "/lead", params = keep + mapOf("id" to lead.id.toString(), "op" to "restore") + listOfNotNull(from?.let { "from" to it }))

    /**
     * Cards and list rows only open the lead, so the archived ones of a view get their "Restaurar" buttons
     * in a card of their own below it (null when there is nothing to restore or the user cannot).
     */
    private fun restoreCard(context: Context, archived: List<CrmLead>, from: String, keep: Map<String, String>): UiNode? {
        if (!context.permissions.has(Manage) || archived.isEmpty()) return null
        return UiCard(
            archived.map { lead ->
                UiRow(listOf(UiText(lead.name), UiButton(tr("Restaurar"), restoreRequest(lead, from, keep), style = "secondary")))
            },
            title = tr("Restaurar archivados ({0})", archived.size),
            collapsible = true,
            expanded = false,
        )
    }

    internal fun filterParams(params: Map<String, String>) = params.filterKeys { it in setOf("fInterest", "fOwner", "fStage", "q", ShowArchivedKey) }.filterValues { it.isNotBlank() }

    /** The checkbox sent with the filters wins over the remembered one; none sent keeps the remembered one. */
    fun resolveShowArchived(param: String?, stored: Boolean): Boolean = param?.let { it == "true" } ?: stored

    /**
     * "Mostrar archivados" of the lead views. Remembered per user in crm_user_settings; the server owner
     * has no user row, so it only lasts while the filter is sent.
     */
    private fun showArchived(context: Context, params: Map<String, String>): Boolean {
        val userId = context.scope.userId
        val stored = userId?.let { CrmRepository.showArchived(context.tenant, it) } ?: false
        val chosen = resolveShowArchived(params[ShowArchivedKey], stored)
        if (userId != null && chosen != stored) CrmRepository.setShowArchived(context.tenant, userId, chosen)
        return chosen
    }

    private fun filterForm(
        context: Context,
        screen: String,
        params: Map<String, String>,
        withStage: Boolean,
        withSearch: Boolean,
        // Pipeline and list: the "Mostrar archivados" checkbox, with the state [archivedShown].
        archivedShown: Boolean? = null,
        // Sent along with the form values by "Filtrar" (the view of Leads).
        submitParams: Map<String, String> = emptyMap(),
    ): UiNode {
        val fields = buildList {
            if (withSearch) add(UiField("q", tr("Buscar"), placeholder = tr("Nombre, correo, telefono, origen o mensaje")))
            if (context.interestsEnabled) {
                val options = listOf(AllOption) + context.usableInterests.map { it.name } + listOfNotNull(CrmForms.NoInterest.takeIf { context.scope.seesAll || context.scope.reception })
                add(UiField("fInterest", tr("Interes"), type = "dropdown", options = options))
            }
            val owners = listOf(AllOption) + listOfNotNull(MineOption.takeIf { context.scope.userId != null }) + CrmForms.Unassigned + context.users.map { it.name }
            add(UiField("fOwner", tr("Asignado"), type = "dropdown", options = owners))
            if (withStage) {
                // With "Mostrar archivados" the table of the list also offers every archived lead on its own.
                val stageOptions = listOf(AllOption) + context.stages.map { it.name } + listOfNotNull(CrmLeadTable.ArchivedOption.takeIf { archivedShown == true })
                add(UiField("fStage", tr("Etapa"), type = "dropdown", options = stageOptions, optionLabels = context.optionLabels(stageOptions)))
            }
            if (archivedShown != null) add(UiField(ShowArchivedKey, tr("Mostrar archivados"), type = "boolean"))
        }
        val values = fields.associate {
            it.key to when {
                it.key == ShowArchivedKey -> archivedShown.toString()
                else -> params[it.key] ?: if (it.type == "dropdown") AllOption else ""
            }
        }
        return UiCard(
            listOf(
                UiForm(
                    "filters", fields, values,
                    submit = UiButton(tr("Filtrar"), UiNavigate(screen, submitParams, formId = "filters"), style = "secondary"),
                    minFieldWidth = 200,
                ),
            ),
        )
    }

    // ---- Pipeline ----

    /**
     * "Leads": the pipeline and the list share the filters (interest, "Mis leads", search and "Mostrar archivados")
     * and a selector. [forced] is the view an old route asks for; otherwise the one sent with the request, or
     * the last one the user chose.
     */
    private fun leadViews(context: Context, forced: String?, params: Map<String, String>): List<UiNode> {
        val view = leadsView(context, forced, params)
        val showArchived = showArchived(context, params)
        val canManage = context.permissions.has(Manage)
        val selector = UiRow(
            listOfNotNull(
                // The filter form travels with the switch, so both views show the same filters.
                UiButton(tr("Pipeline"), UiNavigate("leads", mapOf(ViewKey to ViewPipeline), formId = "filters"), style = if (view == ViewPipeline) "primary" else "secondary"),
                UiButton(tr("Lista"), UiNavigate("leads", mapOf(ViewKey to ViewList), formId = "filters"), style = if (view == ViewList) "primary" else "secondary"),
                UiButton(tr("Nuevo lead"), UiNavigate("new")).takeIf { canManage },
            ),
        )
        val filters = filterForm(context, "leads", params, withStage = view == ViewList, withSearch = true, archivedShown = showArchived, submitParams = mapOf(ViewKey to view))
        return if (view == ViewPipeline) {
            listOf(summary(context), selector, filters) + pipelineBody(context, params, showArchived)
        } else {
            listOf(selector, filters) + CrmLeadTable.body(context, params, showArchived)
        }
    }

    /**
     * The view to show. The person's choice is remembered by the Core's generic preferences, for the users of the company and for the
     * server owner alike. An old route that forces a view does not change the choice.
     */
    private fun leadsView(context: Context, forced: String?, params: Map<String, String>): String {
        if (forced != null) return forced
        val stored = CrmRepository.leadsView(context.tenant, context.permissions)
        val chosen = resolveLeadsView(params[ViewKey], stored)
        if (chosen != stored) CrmRepository.setLeadsView(context.tenant, context.permissions, chosen)
        return chosen
    }

    private fun pipelineBody(context: Context, params: Map<String, String>, showArchived: Boolean): List<UiNode> {
        // The stage filter is the list's: the board always shows every stage.
        // The board also shows the leads the user was mentioned in (read-only: moving them is refused).
        val filter = filter(context, params - "fStage").copy(withMentions = true)
        val (byStage, totals) = CrmRepository.board(context.tenant, context.scope, filter, BoardPerStage)
        val canMove = context.permissions.has(Manage)
        val keep = filterParams(params) - "fStage" + (ShowArchivedKey to showArchived.toString())
        val stageColumns = context.stages.map { stage ->
            val cards = byStage[stage.id].orEmpty()
            val total = totals[stage.id] ?: 0
            UiBoardColumn(
                id = stage.id.toString(),
                title = context.stageLabel(stage.name),
                tone = stage.tone.id,
                caption = if (total > cards.size) tr("Mostrando {0} de {1}", cards.size, total) else "",
                cards = cards.map { card(context, it, stage) },
                footer = if (total > cards.size) UiButton(tr("Ver todos"), UiNavigate("bulk", keep + ("fStage" to stage.name)), style = "secondary") else null,
            )
        }
        // After the last stage: leads archived (they are left out of the stage columns above).
        var archivedShownLeads = emptyList<CrmLead>()
        val archivedColumn = if (showArchived) {
            val archivedFilter = filter.copy(archived = true)
            val archivedTotal = CrmRepository.count(context.tenant, context.scope, archivedFilter)
            val archived = CrmRepository.leads(context.tenant, context.scope, archivedFilter, BoardPerStage, 0)
            archivedShownLeads = archived
            listOf(
                UiBoardColumn(
                    id = ArchivedColumn,
                    title = tr("Archivados"),
                    tone = StageTone.Neutral.id,
                    caption = if (archivedTotal > archived.size) tr("Mostrando {0} de {1}", archived.size, archivedTotal) else "",
                    cards = archived.map { card(context, it, context.stage(it.stageId)) },
                    footer = if (archivedTotal > archived.size) UiButton(tr("Ver todos"), UiNavigate("bulk", keep), style = "secondary") else null,
                ),
            )
        } else {
            emptyList()
        }
        return listOfNotNull(
            UiBoard(
                columns = stageColumns + archivedColumn,
                move = if (canMove) UiRequest(UiRoute + "/pipeline", params = keep + ("op" to "move")) else null,
                emptyText = tr("Crea etapas en Configuracion."),
                actions = CrmBoardActions.declared(context, keep, archivedColumn = showArchived),
            ),
            restoreCard(context, archivedShownLeads.filter { context.readAccess(it).canWrite }, "pipeline", keep),
        )
    }

    private fun summary(context: Context): UiNode {
        val summary = CrmRepository.summary(context.tenant, context.scope, context.today.minusDays(29), context.today)
        return UiGrid(
            listOf(
                UiCard(listOf(UiMetric(tr("Leads abiertos"), summary.open.toString()))),
                UiCard(listOf(UiMetric(tr("Nuevos (30 dias)"), summary.createdSince.toString()))),
                UiCard(listOf(UiMetric(tr("Ganados (30 dias)"), summary.wonSince.toString(), captionTone = UiTone.Success))),
                UiCard(
                    listOf(
                        UiMetric(
                            tr("Seguimientos vencidos"), summary.overdue.toString(),
                            caption = if (summary.overdue > 0) tr("Revisa Seguimientos") else tr("Al dia"),
                            captionTone = if (summary.overdue > 0) UiTone.Danger else UiTone.Success,
                        ),
                    ),
                ),
            ),
            minItemWidth = 180,
        )
    }

    private fun badges(context: Context, lead: CrmLead, stage: CrmStage?): List<UiBadge> = buildList {
        if (context.interestsEnabled) {
            add(if (lead.interestId == null) UiBadge(tr(CrmForms.NoInterest), UiTone.Warning) else UiBadge(context.names.interest(lead.interestId), UiTone.Info))
        }
        if (stage?.kind == StageKind.Open) followUpState(lead.followUpOn, context.today)?.let { (label, tone) -> add(UiBadge(label, tone)) }
        lead.suggestedOwnerUserId?.let { add(UiBadge(tr("Sugerido: {0}", context.names.user(it)), UiTone.Info)) }
        if (lead.reviewReason.isNotEmpty()) add(UiBadge(tr("Por revisar"), UiTone.Danger))
        if (lead.archivedAt != null) add(UiBadge(tr("Archivado"), UiTone.Neutral))
        // Seen only because of a mention (not inside the user's scope): read and notes.
        if (context.readAccess(lead) == CrmMentions.LeadAccess.ReadNotes) add(UiBadge(tr(MentionedBadge), UiTone.Info))
    }

    private fun card(context: Context, lead: CrmLead, stage: CrmStage?) = UiBoardCard(
        id = lead.id.toString(),
        title = lead.name,
        subtitle = lead.message.ifBlank { lead.source }.replace('\n', ' ').let { if (it.length > 90) it.take(87) + "..." else it },
        details = listOfNotNull(
            // Initials of everybody assigned; the names are in the lead.
            lead.ownerUserIds.takeIf { it.isNotEmpty() }?.let { tr("Asignados: {0}", CrmAssignees.initialsLabels(context.names, it).joinToString(", ")) },
            // Archived leads sit outside the stages: say where they were.
            stage?.takeIf { lead.archivedAt != null }?.let { tr("Etapa: {0}", context.stageLabel(it.name)) },
            lead.estimatedValue?.let { tr("Valor: {0}", it.toPlainString()) },
        ) + CrmStay.cardLines(lead, CrmStay.effective(context.stay, context.fields), context.fields),
        badges = badges(context, lead, stage),
        action = UiNavigate("lead", mapOf("id" to lead.id.toString())),
    )

    // ---- Lists ----

    private fun listItem(context: Context, lead: CrmLead, suggestion: Boolean = false) = UiListItem(
        title = lead.name,
        subtitle = listOf(
            context.stage(lead.stageId)?.name?.let { context.stageLabel(it) }.orEmpty(), lead.email, lead.phone,
            lead.ownerUserIds.takeIf { it.isNotEmpty() }?.let { CrmAssignees.initialsLabels(context.names, it).joinToString(", ") }.orEmpty(),
            lead.suggestedOwnerUserId.takeIf { suggestion }?.let { tr("Sugerido: {0}", context.names.user(it)) }.orEmpty(),
        ).filter { it.isNotBlank() }.joinToString(" - "),
        trailing = lead.createdAt.atZone(ZoneId.systemDefault()).toLocalDate().toString(),
        badges = badges(context, lead, context.stage(lead.stageId)),
        action = UiNavigate("lead", mapOf("id" to lead.id.toString())),
    )

    internal fun pager(screen: String, params: Map<String, String>, page: Int, total: Int, extra: Map<String, String> = emptyMap()): UiNode? {
        val pages = (total + PageSize - 1) / PageSize
        if (pages <= 1) return null
        val keep = filterParams(params) + extra
        return UiRow(
            listOfNotNull(
                UiButton(tr("Anterior"), UiNavigate(screen, keep + ("page" to (page - 1).toString())), style = "secondary").takeIf { page > 1 },
                UiText(tr("Pagina {0} de {1}", page, pages), UiTextStyle.Caption),
                UiButton(tr("Siguiente"), UiNavigate(screen, keep + ("page" to (page + 1).toString())), style = "secondary").takeIf { page < pages },
            ),
        )
    }

    /** The page of the list view the filters and page of [params] show. */
    class ListPage(val leads: List<CrmLead>, val total: Int, val page: Int) {
        /** The leads of the page the user may act on (bulk bar, restore): the ones seen through a mention only are read-only. */
        fun writable(context: Context): List<CrmLead> = leads.filter { context.readAccess(it).canWrite }
    }

    /** What the list view shows for [params]; the bulk bar uses it to know which leads the checkboxes were drawn for. */
    fun listPage(context: Context, params: Map<String, String>, showArchived: Boolean = showArchived(context, params)): ListPage {
        // Archived leads come mixed in, marked "Archivado" (with the checkbox, or when the search matches them).
        val filter = filter(context, params).copy(includeArchived = archivedInList(params, showArchived), withMentions = true)
        val total = CrmRepository.count(context.tenant, context.scope, filter)
        val page = (params["page"]?.toIntOrNull() ?: 1).coerceIn(1, maxOf(1, (total + PageSize - 1) / PageSize))
        return ListPage(CrmRepository.leads(context.tenant, context.scope, filter, PageSize, (page - 1) * PageSize), total, page)
    }

    /** The list view shows archived leads with "Mostrar archivados" or when a text search is typed; filters alone never bring them. */
    internal fun archivedInList(params: Map<String, String>, showArchived: Boolean): Boolean = showArchived || params["q"].orEmpty().isNotBlank()

    private fun reception(context: Context, params: Map<String, String>): List<UiNode> {
        val filter = CrmLeadFilter(unqualified = true)
        val total = CrmRepository.count(context.tenant, context.scope, filter)
        val page = (params["page"]?.toIntOrNull() ?: 1).coerceIn(1, maxOf(1, (total + PageSize - 1) / PageSize))
        val leads = CrmRepository.leads(context.tenant, context.scope, filter, PageSize, (page - 1) * PageSize)
        // Every pending suggestion in the user's scope, even for leads already qualified or on another page.
        val suggested = if (context.canAssign) CrmRepository.pendingSuggestions(context.tenant, context.scope, 100) else emptyList()
        val suggestions = UiCard(
            suggested.map { lead ->
                val id = mapOf("id" to lead.id.toString(), "from" to "reception")
                UiRow(
                    listOfNotNull(
                        UiText(tr("{0} - Sugerido: {1}", lead.name, context.names.user(lead.suggestedOwnerUserId))),
                        UiButton(tr("Aprobar"), UiRequest(UiRoute + "/lead", params = id + ("op" to "approve"))),
                        UiButton(tr("Descartar"), UiRequest(UiRoute + "/lead", params = id + ("op" to "discard")), style = "secondary"),
                    ),
                )
            },
            title = tr("Sugerencias de asignado ({0})", suggested.size),
        ).takeIf { suggested.isNotEmpty() }
        return listOfNotNull(
            UiText(tr("Leads sin usuarios asignados y sin interes. Abre cada uno y dale un interes o asignalo a alguien: saldra de esta lista en cuanto tenga al menos uno de los dos. El usuario que sugiere el origen del lead se aprueba (se anade a los asignados) o se descarta aqui.")),
            suggestions,
            UiCard(
                listOfNotNull(UiList(leads.map { listItem(context, it, suggestion = context.canAssign) }, emptyText = tr("No hay leads por calificar.")), pager("reception", params, page, total)),
                title = tr("{0} sin calificar", total),
            ),
        )
    }

    private fun followUps(context: Context, params: Map<String, String>): List<UiNode> {
        val filter = filter(context, params)
        val leads = CrmRepository.followUps(context.tenant, context.scope, filter, context.today.plusDays(7), 200)
        val overdue = leads.filter { it.followUpOn!!.isBefore(context.today) }
        val today = leads.filter { it.followUpOn == context.today }
        val upcoming = leads.filter { it.followUpOn!!.isAfter(context.today) }
        fun group(title: String, items: List<CrmLead>, empty: String) = UiCard(
            listOf(UiList(items.map { listItem(context, it).copy(trailing = it.followUpOn.toString()) }, emptyText = empty)),
            title = "$title (${items.size})",
        )
        return listOf(
            filterForm(context, "followups", params, withStage = false, withSearch = false),
            group(tr("Vencidos"), overdue, tr("Sin seguimientos vencidos.")),
            group(tr("Hoy"), today, tr("Nada para hoy.")),
            group(tr("Proximos 7 dias"), upcoming, tr("Sin seguimientos en la proxima semana.")),
        )
    }

    // ---- Lead form ----

    // Route the new lead form asks while the contact is typed, to reuse an existing customer.
    const val CustomerSuggestRoute = CrmRoutes.CustomerSuggestRoute

    // Route the note of a lead asks while "@" is typed (the lead id goes as ?lead=).
    const val MentionSuggestRoute = "$UiRoute/suggest/mentions"

    // Where the app uploads and downloads the files of the lead form (see CrmServerModule).
    const val FilesRoute = "$UiRoute/files"

    /** Suggestions of the new lead form: choosing one fills the contact and links that customer. */
    fun customerSuggestions(customers: List<CrmRepository.CustomerSuggestion>): UiSuggestions {
        val exact = customers.any { it.exact }
        return UiSuggestions(
            heading = if (exact) tr("Ya existe un cliente con este correo o telefono: el lead se le asignara.") else tr("Clientes existentes"),
            items = customers.map { customer ->
                val leads = when (customer.openLeads) {
                    0 -> ""
                    1 -> tr("1 lead abierto")
                    else -> tr("{0} leads abiertos", customer.openLeads)
                }
                UiSuggestion(
                    title = customer.name.ifBlank { customer.email.ifBlank { customer.phone } },
                    subtitle = listOf(customer.email, customer.phone, leads).filter { it.isNotBlank() }.joinToString(" - "),
                    values = mapOf("name" to customer.name, "email" to customer.email, "phone" to customer.phone, "customerId" to customer.id.toString()),
                )
            },
        )
    }

    fun leadValues(context: Context, lead: CrmLead, legacyOwners: List<CrmUser> = emptyList()): Map<String, String> = mapOf(
        "name" to lead.name,
        "email" to lead.email,
        "phone" to lead.phone,
        "customerCode" to lead.customerCode,
        "language" to lead.language,
        "stage" to context.stage(lead.stageId)?.name.orEmpty(),
        "interest" to context.names.interest(lead.interestId),
        "owner" to UiFieldValues.options(lead.ownerUserIds.mapNotNull { id -> (context.users + legacyOwners).firstOrNull { it.id == id }?.name }),
        "followUpOn" to lead.followUpOn?.toString().orEmpty(),
        "source" to lead.source,
        "estimatedValue" to lead.estimatedValue?.toPlainString().orEmpty(),
        "message" to lead.message,
        "details" to lead.details,
    ) + CrmFields.formValues(context.fields, lead.customFields) + fileValues(context, lead)

}
