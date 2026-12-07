package com.ideasdeveloper.bms.server.assistant

import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.admins.ServerToolPolicies
import com.ideasdeveloper.bms.server.admins.ServerActorKind
import com.ideasdeveloper.bms.server.admins.ServerActorLookup
import com.ideasdeveloper.bms.server.admins.ServerPermission
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.modules.McpFieldLabels
import com.ideasdeveloper.bms.server.modules.McpToolCall
import com.ideasdeveloper.bms.server.modules.McpToolException
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.RegisteredMcpTool
import com.ideasdeveloper.bms.server.modules.RegisteredModuleMcp
import com.ideasdeveloper.bms.server.modules.ServerMcpModuleId
import com.ideasdeveloper.bms.server.modules.UserModuleAccess
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.util.UUID

/** A module tool as the assistant offers it: the module's own definition, nothing added. */
class AssistantTool(
    val name: String,
    val moduleId: String,
    val moduleName: String,
    val title: String,
    val description: String,
    val inputSchema: JsonObject,
    val readOnly: Boolean,
    val destructive: Boolean,
    // Sends something out of the company (McpTool.outbound).
    val outbound: Boolean = false,
    // Las etiquetas de campos que aporta el paquete dueño; solo para la tarjeta, nunca van al modelo.
    val fieldLabels: McpFieldLabels = McpFieldLabels.None,
    // Alias heredados que el handler acepta sin anunciarlos (McpTool.acceptedArguments); nunca van al modelo.
    val acceptedArguments: Set<String> = emptySet(),
) {
    val label: String get() = "$moduleName: $title"
}

/** What the module resolved for the confirmation card ([McpTool.preview]): rows, or why it could not. */
class AssistantPreview(val rows: JsonArray, val error: String? = null)

/** What running a tool gave: its output for the model, or an error message it can act on. */
class AssistantToolResult(val ok: Boolean, val text: String)

/**
 * The tools of one user in one company, read live (GLOBAL_AGENT.md, Contract, "How the assistant gets its tools").
 * Implementations must compute [tools] from the user's current permissions every time and refuse in [execute] any
 * name that is not in that list.
 */
interface AssistantToolbox {
    fun tools(): List<AssistantTool>

    /** Module name and the guidance it wrote, for the modules of [tools]. */
    fun instructions(): List<Pair<String, String>>

    fun execute(name: String, arguments: JsonObject): AssistantToolResult

    /** The tool's own preview of the call (read only, the user's permissions now); empty rows when it has none. */
    fun preview(name: String, arguments: JsonObject): AssistantPreview = AssistantPreview(JsonArray(emptyList()))

    /**
     * What this place adds to one call (a read that waits for a card, a call flagged outbound or destructive); [AssistantCallPolicy.None]
     * for the usual toolbox. The engine asks before it runs a read by itself.
     */
    fun policy(name: String, arguments: JsonObject): AssistantCallPolicy = AssistantCallPolicy.None

    /**
     * The other company the call [name] with [arguments] acts in (`acting_company`, Core 0.28.0), or null when it acts in the
     * place's own. The engine names it on the card and checks that the user named it in the conversation.
     */
    fun target(name: String, arguments: JsonObject): AssistantTarget? = null

    /** The companies the user reaches from this place (Core 0.28.2), so a company named ambiguously is not taken as named. */
    fun companies(): List<AssistantTarget> = emptyList()
}

object AssistantTools {
    const val MaxResultChars = 100_000

    val UnknownTool: String get() = "Herramienta desconocida o sin permiso."

    /**
     * Every registered tool the user may use now in its own company: module enabled there and the tool's permission
     * held (UserModuleAccess.permissions, the same rule as the MCP bridge). The server's own tools are never offered.
     * Sorted by name, so the request prefix stays byte-identical.
     */
    fun visible(modules: List<RegisteredModuleMcp>, user: UserModuleAccess): List<AssistantTool> =
        agentOnlyOf(modules).let { agentOnly -> registered(modules, user, includeServer = false).map { of(it, agentOnly) }.sortedBy { it.name } }

    /**
     * The registered tools [user] may use now. The server's own tools ("servidor_*") only with [includeServer], which only
     * the server workspace asks for, and then [UserModuleAccess.permissions] still gives them to a server owner alone.
     */
    fun registered(modules: List<RegisteredModuleMcp>, user: UserModuleAccess, includeServer: Boolean): List<RegisteredMcpTool> =
        modules.filter { includeServer || it.moduleId != ServerMcpModuleId }.flatMap { module -> module.tools.filter { it.tool.name !in module.agentOnlyTools } }
            .filter { registered -> user.permissions(registered.moduleId)?.has(registered.tool.permission) == true }
            .sortedBy { it.qualifiedName }

    fun of(registered: RegisteredMcpTool, agentOnly: Set<String> = emptySet()) = AssistantTool(
        name = registered.qualifiedName,
        moduleId = registered.moduleId,
        moduleName = registered.moduleName,
        title = registered.tool.title,
        description = forAssistant(registered.tool.description, agentOnly),
        inputSchema = registered.tool.inputSchema,
        readOnly = registered.tool.readOnly,
        destructive = registered.tool.destructive,
        outbound = registered.tool.outbound,
        fieldLabels = registered.tool.fieldLabels,
        acceptedArguments = registered.tool.acceptedArguments,
    )

    /** Names (without the module prefix) of the tools that only make sense for an MCP agent, as the installed modules declare them. */
    fun agentOnlyOf(modules: List<RegisteredModuleMcp>): Set<String> = modules.flatMapTo(mutableSetOf()) { it.agentOnlyTools }

    /**
     * A tool description or a module's guidance as the assistant gets it: the sentences about the tools in [agentOnly] (they
     * only make sense for an MCP agent) are left out; the MCP agents keep the module's own text.
     */
    fun forAssistant(text: String, agentOnly: Set<String> = emptySet()): String =
        if (agentOnly.none { text.contains(it, ignoreCase = true) }) text
        else text.split(Regex("(?<=\\.)\\s+")).filterNot { sentence -> agentOnly.any { sentence.contains(it, ignoreCase = true) } }.joinToString(" ")

    /** The tool output as tool_result text, cut to [MaxResultChars]. */
    fun resultText(result: JsonElement): String {
        val text = if (result is JsonPrimitive && result.isString) result.content else result.toString()
        return if (text.length <= MaxResultChars) text else text.take(MaxResultChars) + "\n[resultado recortado]"
    }

    /**
     * The top-level keys of [arguments] that [tool] does not take, checked before its confirmation card: keys outside
     * `inputSchema.properties` that are not one of its accepted legacy aliases ([AssistantTool.acceptedArguments]). A model
     * told to by injected text could otherwise send `a_mount` next to `amount` and show the user two rows that look the
     * same. `acting_company` is in the schema of the tools that take it (AssistantActingCompany.withArgument), so a tool that
     * does not take it (a server tool) refuses it here. A schema without `properties`, or open on purpose
     * (`additionalProperties` true or a schema), cannot tell: nothing is rejected there and the card alone makes rows
     * apart ([summary]).
     */
    fun unexpectedArguments(tool: AssistantTool, arguments: JsonObject): List<String> {
        val properties = tool.inputSchema["properties"] as? JsonObject ?: return emptyList()
        val additional = tool.inputSchema["additionalProperties"]
        if (additional is JsonObject || (additional as? JsonPrimitive)?.booleanOrNull == true) return emptyList()
        return arguments.keys.filter { key -> key !in properties && key !in tool.acceptedArguments }
    }

    /** The tool error for the model when [keys] are not arguments of the tool (nothing ran, no card was shown). */
    fun unexpectedArgumentsRefusal(keys: List<String>): String =
        tr("Argumentos no admitidos: {0}. Usa solo los argumentos del esquema de la herramienta.", keys.joinToString(", ") { visible(it.take(64)).first })

    /**
     * What the confirmation card shows: one row per argument, every argument and its whole value (never cut). A key of
     * the schema is labelled with its `title` if it has one, else the label its package gives it
     * ([McpTool.withFieldLabels]), else the generic one of the Core ([AssistantFieldLabels]), in the user's language, else
     * its name made readable; any other key (an accepted legacy alias, or a schema that does not list its keys) only with
     * its name made readable, never with a label looked up by a look-alike name. Two rows that would still share a label
     * add each its raw key in parentheses. Characters that can hide or reorder text (bidi controls, zero-width and other
     * format or control characters) are shown as [U+XXXX] and the row is flagged.
     */
    fun summary(tool: AssistantTool?, arguments: JsonObject): JsonArray {
        val properties = tool?.inputSchema?.get("properties") as? JsonObject
        val labels = arguments.keys.map { key ->
            val property = properties?.get(key) as? JsonObject
            if (property == null) humanize(key) else {
                val title = (property["title"] as? JsonPrimitive)?.contentOrNull
                title?.takeIf { it.isNotBlank() } ?: tool.fieldLabels.label(key) ?: AssistantFieldLabels.label(key) ?: humanize(key)
            }
        }
        val shared = labels.groupingBy { visible(it).first.trim().lowercase() }.eachCount()
        return JsonArray(
            arguments.entries.mapIndexed { index, (key, value) ->
                val shown = when (value) {
                    is JsonNull -> "-"
                    is JsonPrimitive -> value.content
                    else -> value.toString()
                }
                val label = labels[index]
                row(if ((shared[visible(label).first.trim().lowercase()] ?: 0) > 1) "$label ($key)" else label, shown)
            },
        )
    }

    private val camelCase = Regex("([a-z0-9])([A-Z])")
    private val separators = Regex("[_\\-.\\s]+")

    /** A readable label from a property name: `due_date` and `dueDate` become "due date". Always names the field. */
    fun humanize(key: String): String =
        key.replace(camelCase, "$1 $2").replace(separators, " ").trim().lowercase().ifEmpty { key }

    /** A card row with [visible] applied to both texts. */
    fun row(label: String, value: String): JsonObject {
        val (cleanLabel, labelHidden) = visible(label)
        val (cleanValue, valueHidden) = visible(value)
        return buildJsonObject {
            put("label", cleanLabel)
            put("value", cleanValue)
            if (labelHidden || valueHidden) put("hiddenCharacters", true)
        }
    }

    /**
     * [text] with every invisible, reordering or data-smuggling character written as [U+XXXX] (newlines and tabs kept);
     * true when any. The rule:
     *  - always: control and format characters (bidi, zero-width, tags), line and paragraph separators, unassigned and
     *    private-use code points, and the blank-looking fillers (Hangul fillers, Khmer inherent vowels, Mongolian free
     *    variation selectors, combining grapheme joiner, Braille blank);
     *  - variation selectors (U+FE00-FE0F, U+E0100-E01EF) only where they mean something: FE0E/FE0F right after one
     *    symbol, digit, # or * (emoji or keycap presentation), the others right after one Han ideograph. Anywhere else
     *    (after a letter, repeated, stacked) they are how bytes are hidden in plain-looking text, so they are shown;
     *  - combining marks (accents, vowel signs): readable inside ordinary text, up to 3 on one base character. A mark
     *    with no base (at the start, after a space or after another non-letter) or more than 3 stacked ones are shown.
     */
    fun visible(text: String): Pair<String, Boolean> {
        val codes = text.codePoints().toArray()
        val hidden = BooleanArray(codes.size)
        var index = 0
        while (index < codes.size) {
            val code = codes[index]
            if ((alwaysHidden(code) && !(code == 0x200D && joinsEmoji(codes, index))) || (isVariationSelector(code) && !legitimateSelector(codes, index))) hidden[index] = true
            index++
        }
        // Marks: a run of combining marks belongs to the character before it.
        index = 0
        while (index < codes.size) {
            if (!isMark(codes[index])) { index++; continue }
            var end = index
            while (end < codes.size && isMark(codes[end])) end++
            // A selector that passed above is not a stacked mark.
            val run = (index until end).filter { !isVariationSelector(codes[it]) && !hidden[it] }
            val base = if (index == 0) null else codes[index - 1]
            val baseless = base == null || Character.isWhitespace(base) || isMarkless(base)
            if (run.size > 3 || (baseless && run.isNotEmpty())) run.forEach { hidden[it] = true }
            index = end
        }
        val out = StringBuilder(text.length)
        var found = false
        codes.forEachIndexed { at, code ->
            if (hidden[at]) {
                found = true
                out.append("[U+").append(String.format("%04X", code)).append(']')
            } else {
                out.appendCodePoint(code)
            }
        }
        return out.toString() to found
    }

    private fun alwaysHidden(code: Int): Boolean {
        if (code == '\n'.code || code == '\t'.code) return false
        val type = Character.getType(code)
        return type == Character.FORMAT.toInt() || type == Character.CONTROL.toInt() ||
            type == Character.LINE_SEPARATOR.toInt() || type == Character.PARAGRAPH_SEPARATOR.toInt() ||
            type == Character.UNASSIGNED.toInt() || type == Character.PRIVATE_USE.toInt() ||
            code == 0x115F || code == 0x1160 || code == 0x3164 || code == 0xFFA0 || code == 0x17B4 || code == 0x17B5 ||
            code in 0x180B..0x180F || code == 0x034F || code == 0x2800
    }

    private fun isEmojiBase(code: Int) = code in 0x1F000..0x1FAFF || code in 0x2190..0x2BFF || code in 0x2600..0x27BF || code == 0x2764

    /** A zero-width joiner between two emoji (one family or profession emoji), possibly with a presentation selector. */
    private fun joinsEmoji(codes: IntArray, index: Int): Boolean {
        var before = index - 1
        if (before >= 0 && (codes[before] == 0xFE0F || codes[before] == 0xFE0E)) before--
        return before >= 0 && index + 1 < codes.size && isEmojiBase(codes[before]) && isEmojiBase(codes[index + 1])
    }

    private fun isVariationSelector(code: Int) = code in 0xFE00..0xFE0F || code in 0xE0100..0xE01EF

    private fun isMark(code: Int): Boolean {
        val type = Character.getType(code)
        return type == Character.NON_SPACING_MARK.toInt() || type == Character.ENCLOSING_MARK.toInt() || type == Character.COMBINING_SPACING_MARK.toInt()
    }

    // A character that cannot carry a mark: nothing before it, or something that is not a letter, digit, symbol or mark.
    private fun isMarkless(code: Int): Boolean {
        val type = Character.getType(code)
        return when (type.toByte()) {
            Character.CONTROL, Character.FORMAT, Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
            Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION, Character.END_PUNCTUATION,
            Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION, Character.OTHER_PUNCTUATION -> true
            else -> false
        }
    }

    /** A variation selector at [index] that has a base it belongs to and is the only one on it. */
    private fun legitimateSelector(codes: IntArray, index: Int): Boolean {
        if (index == 0) return false
        val base = codes[index - 1]
        if (isVariationSelector(base) || (index + 1 < codes.size && isVariationSelector(codes[index + 1]))) return false
        val code = codes[index]
        return if (code == 0xFE0E || code == 0xFE0F) {
            val type = Character.getType(base)
            base == '#'.code || base == '*'.code || Character.isDigit(base) ||
                type == Character.OTHER_SYMBOL.toInt() || type == Character.MATH_SYMBOL.toInt() || type == Character.CURRENCY_SYMBOL.toInt() ||
                isEmojiBase(base)
        } else {
            Character.UnicodeScript.of(base) == Character.UnicodeScript.HAN
        }
    }
}

/**
 * What a person may use now, read from the database on every call: the registered tools they are offered, the permissions
 * each one runs with and the guidance of the modules behind them. Never cached between calls.
 */
class AssistantGrants(
    val tools: List<RegisteredMcpTool>,
    val permissions: (RegisteredMcpTool) -> ModulePermissions?,
    val guidance: List<Pair<String, String>>,
)

/** Where a toolbox gets its [AssistantGrants] from: a company user, the server owner or an administrator in the workspace. */
fun interface AssistantGrantSource {
    /** The grants now on [tenant] (the connection of the place), or null when the person has no access any more. */
    fun grants(tenant: Connection): AssistantGrants?
}

/** Guidance of the modules that have a tool in [tools]; [compact] keeps only its start (modules reached in other companies). */
internal fun guidanceOf(modules: List<RegisteredModuleMcp>, tools: List<RegisteredMcpTool>, compact: Boolean = false): List<Pair<String, String>> {
    val usable = tools.map { it.moduleId }.toSet()
    val agentOnly = AssistantTools.agentOnlyOf(modules)
    return modules.filter { it.moduleId in usable && it.instructions.isNotBlank() }.sortedBy { it.moduleId }.map { module ->
        val text = AssistantTools.forAssistant(module.instructions, agentOnly)
        module.moduleName to if (compact) compactGuidance(text) else text
    }
}

/** At most [CompactGuidanceChars] of [text], cut after its last whole sentence (Core 0.28.2: the guidance of modules reached elsewhere). */
internal fun compactGuidance(text: String): String {
    if (text.length <= CompactGuidanceChars) return text
    val head = text.take(CompactGuidanceChars)
    val end = head.lastIndexOf(". ").takeIf { it > CompactGuidanceChars / 3 } ?: return head.trimEnd() + "..."
    return head.substring(0, end + 1)
}

internal const val CompactGuidanceChars = 600

/**
 * A user of a company: the tools of the modules enabled there that the user's permissions allow (the same rule as the MCP
 * bridge). The server's own tools are never part of it, whoever the user is: a business owner (also in a switcher session
 * opened by a server person) never gets a "servidor_*" tool.
 */
class CompanyGrants(private val access: ModuleAccessService, private val companyCode: String, private val userId: UUID) : AssistantGrantSource {
    override fun grants(tenant: Connection): AssistantGrants? {
        val user = access.userAccess(tenant, companyCode, userId, serverOwner = false) ?: return null
        val modules = access.assistantMcp()
        val tools = AssistantTools.registered(modules, user, includeServer = false)
        return AssistantGrants(tools, { registered -> user.permissions(registered.moduleId)?.takeIf { it.has(registered.tool.permission) } }, guidanceOf(modules, tools))
    }
}

/**
 * A server person in Server mode (Core 0.28.1, no company): only the server's own tools, never a module's (those go through
 * acting_company, AssistantReach). The owner gets every server tool; an administrator only the ones [ServerToolPolicies]
 * offers with their permissions now, and only while they hold server.assistant.use. Neither gets the tools of a power that is
 * not in [AssistantServerPowers.Enabled]. Read again on every call ([live]: an active owner, or an active administrator
 * without a pending password change); each tool checks the person and the company of the call again ([ServerToolGate]).
 */
class ServerPersonGrants(
    private val access: ModuleAccessService,
    private val userId: UUID,
    private val live: (UUID) -> ServerActorLookup,
    private val enabled: Set<AssistantServerPowers> = AssistantServerPowers.Enabled,
) : AssistantGrantSource {
    override fun grants(tenant: Connection): AssistantGrants? {
        val blocked = AssistantServerPowers.blocked(enabled)
        val modules = access.assistantMcp()
        val server = modules.filter { it.moduleId == ServerMcpModuleId }
        // An active server owner now (ModuleAccessService.serverLevelAccess reads it): every server tool.
        access.serverLevelAccess(userId)?.let { user ->
            val tools = AssistantTools.registered(server, user, includeServer = true).filter { it.qualifiedName !in blocked }
            return AssistantGrants(tools, { registered -> user.permissions(registered.moduleId)?.takeIf { it.has(registered.tool.permission) } }, guidanceOf(modules, tools))
        }
        val person = (live(userId) as? ServerActorLookup.Found)?.actor ?: return null
        if (person.kind != ServerActorKind.Admin || !person.has(ServerPermission.AssistantUse)) return null
        val tools = server.flatMap { module -> module.tools.filter { it.tool.name !in module.agentOnlyTools } }
            .filter { it.qualifiedName !in blocked && ServerToolPolicies.offers(person, it.qualifiedName) }
            .sortedBy { it.qualifiedName }
        val name = person.displayName?.takeIf { it.isNotBlank() } ?: person.login
        val permissions = ModulePermissions(
            com.ideasdeveloper.bms.server.platform.ServerWorkspace.Code, accessToken = "", businessOwner = false, granted = emptySet(), userId = userId,
            serverOwner = false, activityActor = ActivityActor.serverAdmin(userId, name),
        )
        val guidance = if (tools.isEmpty()) emptyList() else listOf(tr("Servidor") to AdminServerGuidance)
        return AssistantGrants(tools, { permissions }, guidance)
    }

    companion object {
        const val AdminServerGuidance =
            "Eres el asistente de un administrador del servidor: de las herramientas del servidor solo tienes las que sus permisos y su " +
                "alcance permiten ahora, y cada llamada se comprueba otra vez y queda registrada a su nombre. Lo demas lo hace el dueno del servidor."
    }
}

/**
 * A session a server person opened from the switcher (an administrator's, or the owner's) in a company: the business owner's
 * tools ([delegate]), but only while the person who opened it still may, read from the database on EVERY call (like
 * [ServerPersonGrants]): the owner is still an active owner, or the administrator is still active, still holds server.assistant.use,
 * the company is still in scope and [ModuleAccessService.openerMayEnter] (active, server.companies.enter, scope) still says yes.
 * The request that started the turn decided once; this is what stops a turn that is already running.
 */
class SwitcherGrants(
    private val delegate: AssistantGrantSource,
    private val access: ModuleAccessService,
    private val companyCode: String,
    private val opener: com.ideasdeveloper.bms.server.auth.application.SessionOpener,
    private val live: (UUID) -> ServerActorLookup,
) : AssistantGrantSource {
    override fun grants(tenant: Connection): AssistantGrants? {
        val person = (live(opener.userId) as? ServerActorLookup.Found)?.actor ?: return null
        val mayUse = person.isOwner || (person.has(ServerPermission.AssistantUse) && person.mayActOn(companyCode))
        if (!mayUse || !access.openerMayEnter(companyCode, opener)) return null
        return delegate.grants(tenant)
    }
}

/**
 * Where a toolbox opens its connections: [open] for a call (pooled), [openDedicated] for a confirmation preview (a connection
 * of its own, closed for good afterwards). A company's database, or the control database in Server mode.
 */
class AssistantConnections(val open: () -> Connection?, val openDedicated: () -> Connection?) {
    companion object {
        fun company(access: ModuleAccessService, companyCode: String) =
            AssistantConnections({ access.tenantConnectionForCompany(companyCode) }, { access.dedicatedTenantConnectionForCompany(companyCode) })

        fun control(access: ModuleAccessService) = AssistantConnections({ access.centralConnection() }, { access.dedicatedCentralConnection() })
    }
}

/**
 * The real toolbox: the module registry of [access] and the person's live grants ([grants], on the connection of the place
 * [companyCode], from [connections]). Each call opens its own connection; a tool runs with the same ModulePermissions a screen (or the
 * person's own MCP agent) gets, acting as "Asistente de <persona>" ([actor] is the session's actor, switcher-aware).
 * [executed] is told after a tool of the server ran (and changed something), for the server audit.
 *
 * [reach] (Core 0.28.0): the other companies the person reaches with the module tools, through `acting_company`
 * ([AssistantActingCompany]). [ownHasModules] is false in Server mode (the control database has no module): there every module
 * tool acts in a company named by `acting_company`, "servidor" included. [optedIn] says whether a company allows the assistant
 * (the server's allowance and its own switch); a company that does not is refused to a business owner and waits for a card,
 * flagged outbound, for a server person ([AssistantReach.serverPerson]).
 */
class ModuleAssistantToolbox(
    private val access: ModuleAccessService,
    private val companyCode: String,
    private val userId: UUID,
    private val grants: AssistantGrantSource = CompanyGrants(access, companyCode, userId),
    private val executed: (RegisteredMcpTool, JsonObject, Boolean) -> Unit = { _, _, _ -> },
    // The place's policy per call (tool name + arguments), see [AssistantCallPolicy]; none in a company.
    private val callPolicy: AssistantCallPolicyHook = AssistantCallPolicyHook.None,
    private val connections: AssistantConnections = AssistantConnections.company(access, companyCode),
    private val reach: AssistantReach = AssistantReach.None,
    private val ownHasModules: Boolean = true,
    private val optedIn: (String) -> Boolean = { false },
    // [optedIn] read on a connection of that company already open (no second one from its pool of 4).
    private val optedInOn: (String, Connection) -> Boolean = { code, _ -> optedIn(code) },
    // The version of the app of the request (X-App-Version): a server tool that installs a module checks it like its route.
    private val appVersion: String? = null,
    private val actor: () -> ActivityActor,
) : AssistantToolbox {
    private val log = LoggerFactory.getLogger(ModuleAssistantToolbox::class.java)

    private fun <T> tenant(block: (Connection) -> T): T? = connections.open()?.use(block)

    private fun isServerTool(name: String) = name.startsWith("${ServerMcpModuleId}_")

    // The module tools offered for other companies (never a server tool, never one only for agents).
    private fun reachTools(): List<RegisteredMcpTool> {
        val modules = reach.modules().takeIf { it.isNotEmpty() } ?: return emptyList()
        val registry = access.assistantMcp()
        return registry.filter { it.moduleId in modules && it.moduleId != ServerMcpModuleId }
            .flatMap { module -> module.tools.filter { it.tool.name !in module.agentOnlyTools } }
    }

    /** Whether a call naming [code] acts outside the place: another company, or any company of a module tool in Server mode. */
    private fun elsewhere(name: String, code: String): Boolean = code != companyCode || (!ownHasModules && !isServerTool(name))

    // The place's grants on its connection, released before the reach opens any other company (pools of 4 connections).
    override fun tools(): List<AssistantTool> {
        val own = tenant { connection -> grants.grants(connection)?.tools } ?: return emptyList()
        val agentOnly = AssistantTools.agentOnlyOf(access.assistantMcp())
        val reachable = reachTools().associateBy { it.qualifiedName }
        val description = actingDescription()
        val ownNames = own.mapTo(HashSet()) { it.qualifiedName }
        val offered = (own.associateBy { it.qualifiedName } + reachable.filterKeys { it !in ownNames }).values
        val tools = offered.map { registered ->
            val tool = AssistantTools.of(registered, agentOnly)
            if (registered.qualifiedName !in reachable) tool
            else AssistantTool(
                tool.name, tool.moduleId, tool.moduleName, tool.title, tool.description,
                AssistantActingCompany.withArgument(tool.inputSchema, description), tool.readOnly, tool.destructive,
                tool.outbound, tool.fieldLabels, tool.acceptedArguments,
            )
        }
        return (tools + listOfNotNull(listCompaniesTool())).sortedBy { it.name }
    }

    private fun actingDescription(): String = if (ownHasModules) {
        tr("Código de otra empresa donde actuar (asistente_list_companies), solo si el usuario la nombró. Si se omite, esta empresa.")
    } else {
        tr("Código de la empresa donde actuar (asistente_list_companies), solo si el usuario la nombró. Obligatorio.")
    }

    private fun listCompaniesTool(): AssistantTool? {
        // Only when there is somewhere else to act (a business owner in no group gets nothing new).
        if (reach === AssistantReach.None || reach.companies().none { it.code != companyCode || !ownHasModules }) return null
        return AssistantTool(
            name = ListCompanies, moduleId = ReachModuleId, moduleName = tr("Asistente"), title = tr("Empresas a tu alcance"),
            description = tr("Lista el código y el nombre de las otras empresas donde puedes actuar con acting_company."),
            inputSchema = buildJsonObject { put("type", "object"); put("properties", JsonObject(emptyMap())) },
            readOnly = true, destructive = false,
        )
    }

    // The guidance of the modules reached only in other companies too (Core 0.28.2), compact, after the place's own.
    override fun instructions(): List<Pair<String, String>> {
        val own = tenant { connection -> grants.grants(connection) } ?: return emptyList()
        val ownModules = own.tools.mapTo(HashSet()) { it.moduleId }
        val reached = guidanceOf(access.assistantMcp(), reachTools().filter { it.moduleId !in ownModules }, compact = true)
        return own.guidance + reached + listOfNotNull(reach.guidance()?.let { tr("Asistente") to it })
    }

    /** Fails closed: a policy that cannot be worked out makes the call wait for the card, flagged outbound. */
    override fun policy(name: String, arguments: JsonObject): AssistantCallPolicy = try {
        val place = callPolicy.evaluate(name, arguments)
        val target = target(name, arguments)
        if (target == null) place else {
            // The target company first on the card: it is part of the preview, so of the fingerprint the approval is checked against.
            val notOptedIn = reach.serverPerson && !optedIn(target.code)
            AssistantCallPolicy(
                confirm = place.confirm || notOptedIn,
                outbound = place.outbound || notOptedIn,
                destructive = place.destructive,
                rows = listOf(tr("Empresa destino") to target.label) +
                    (if (notOptedIn) listOf(tr("Qué pasa") to tr("El asistente no está activo en esa empresa; lo que lea o cambie se envía al proveedor de IA.")) else emptyList()) +
                    place.rows,
            )
        }
    } catch (failure: Exception) {
        log.error("Assistant policy of {} in company {} failed: {}", name, companyCode, failure.javaClass.name)
        AssistantCallPolicy(confirm = true, outbound = true)
    }

    override fun target(name: String, arguments: JsonObject): AssistantTarget? {
        if (name == ListCompanies || isServerTool(name)) return null
        val code = (AssistantActingCompany.of(arguments) as? AssistantActingCompany.Argument.Code)?.code ?: return null
        if (!elsewhere(name, code)) return null
        return AssistantTarget(code, reach.name(code))
    }

    override fun companies(): List<AssistantTarget> = reach.companies().map { AssistantTarget(it.code, it.name) }

    override fun execute(name: String, arguments: JsonObject): AssistantToolResult {
        if (name == ListCompanies) return listCompanies()
        val acting = AssistantActingCompany.of(arguments)
        // Asked for another company but not readable: refused, never run in the own company instead.
        if (acting is AssistantActingCompany.Argument.Malformed) return AssistantToolResult(false, AssistantActingCompany.malformed())
        if (acting is AssistantActingCompany.Argument.Code && isServerTool(name)) return AssistantToolResult(false, AssistantActingCompany.serverToolRefusal())
        val target = (acting as? AssistantActingCompany.Argument.Code)?.code?.takeIf { elsewhere(name, it) }
        val toolArguments = AssistantActingCompany.without(arguments)
        if (target != null) {
            // Read again now (a permission removed since the model saw the list stops the call here), on the place's connection,
            // released before the other company is opened (pools of 4 connections).
            val allowed = tenant { connection -> grants.grants(connection) != null } ?: return AssistantToolResult(false, "No se pudo abrir la empresa.")
            return if (allowed) elsewhereCall(name, target, toolArguments) else AssistantToolResult(false, AssistantTools.UnknownTool)
        }
        val result = tenant { connection ->
            // Read again now: a permission removed since the model saw the list stops the call here.
            val now = grants.grants(connection) ?: return@tenant AssistantToolResult(false, AssistantTools.UnknownTool)
            val registered = now.tools.firstOrNull { it.qualifiedName == name }
            val permissions = registered?.let(now.permissions)
            // Not here: answered once the place's connection is released (the reach may read the companies, Core 0.28.2).
            if (registered == null || permissions == null) return@tenant NotHere
            val call = McpToolCall(toolArguments, permissions.withActivityActor(actor().viaAssistant()), connection, access, ActivityActor.AssistantAgentName, registered.moduleId)
            val ran = if (registered.moduleId != ServerMcpModuleId) run(name, registered, call)
            else com.ideasdeveloper.bms.server.modules.install.ModuleInstallMcpTools.withAppVersion(appVersion) { run(name, registered, call) }
            if (registered.moduleId == ServerMcpModuleId && !registered.tool.readOnly) {
                runCatching { executed(registered, toolArguments, ran.ok) }.onFailure { log.error("Server audit of assistant tool {} failed: {}", name, it.javaClass.name) }
            }
            ran
        } ?: return AssistantToolResult(false, "No se pudo abrir la empresa.")
        if (result !== NotHere) return result
        return AssistantToolResult(false, if (reachTools().any { it.qualifiedName == name }) AssistantActingCompany.missing() else AssistantTools.UnknownTool)
    }

    private fun run(name: String, registered: RegisteredMcpTool, call: McpToolCall): AssistantToolResult = try {
        AssistantToolResult(true, AssistantTools.resultText(registered.tool.handler(call)))
    } catch (failure: McpToolException) {
        AssistantToolResult(false, failure.message.orEmpty())
    } catch (failure: Exception) {
        // Never the arguments or the message: they may carry customer data.
        log.error("Assistant tool {} failed in company {}: {}", name, companyCode, failure.javaClass.name)
        AssistantToolResult(false, "No se pudo completar la operación.")
    }

    /** What a call in company [target] may use now, checked again on its own connection, or why not. */
    private class Elsewhere(val registered: RegisteredMcpTool, val permissions: ModulePermissions, val actor: ActivityActor, val optedIn: Boolean)

    // [registered]: the tool among the reach's, looked up BEFORE the company was opened (the reach may read the companies: a
    // connection of the same pool borrowed inside another would exhaust it).
    private fun checkElsewhere(registered: RegisteredMcpTool?, target: String, opened: AssistantReachOpened): Pair<Elsewhere?, String?> {
        registered ?: return null to AssistantTools.UnknownTool
        // A company that does not allow the assistant: a business owner never acts there (a server person approved a card, and
        // the server audit says so). Its switch is read on the connection already open.
        val optedIn = optedInOn(target, opened.connection)
        if (!reach.serverPerson && !optedIn) return null to AssistantReach.OutOfGroup
        val permissions = opened.access.permissions(registered.moduleId)
            ?: return null to tr("{0} no está activo en la empresa {1}.", registered.moduleName, target)
        if (!permissions.has(registered.tool.permission)) return null to tr("No tienes permiso para esta herramienta en la empresa {0}.", target)
        return Elsewhere(registered, permissions, opened.actor(), optedIn) to null
    }

    private fun open(target: String): AssistantReachOpened? = try {
        reach.open(target)
    } catch (failure: Exception) {
        log.warn("Assistant of company {} could not open another company: {}", companyCode, failure.javaClass.name)
        null
    }

    private fun elsewhereCall(name: String, target: String, arguments: JsonObject): AssistantToolResult {
        val registered = reachTools().firstOrNull { it.qualifiedName == name }
        val opened = open(target) ?: return AssistantToolResult(false, reach.outOfReach(target))
        return opened.connection.use { connection ->
            val (checked, refusal) = checkElsewhere(registered, target, opened)
            if (checked == null) return@use AssistantToolResult(false, refusal.orEmpty())
            val call = McpToolCall(arguments, checked.permissions.withActivityActor(checked.actor), connection, access, ActivityActor.AssistantAgentName, checked.registered.moduleId)
            val result = run(name, checked.registered, call)
            // A server person's calls elsewhere: every write, and the reads once per company and conversation (Core 0.28.2).
            reach.audit?.let { audit ->
                runCatching {
                    if (checked.registered.tool.readOnly) audit.read(name, target, checked.optedIn) else audit.write(name, target, arguments, result.ok, checked.optedIn)
                }.onFailure { log.error("Server audit of assistant tool {} failed: {}", name, it.javaClass.name) }
            }
            result
        }
    }

    private fun listCompanies(): AssistantToolResult {
        if (reach === AssistantReach.None) return AssistantToolResult(false, AssistantTools.UnknownTool)
        // The person must still have the assistant here (the grants of the place, read now).
        tenant { connection -> grants.grants(connection) } ?: return AssistantToolResult(false, AssistantTools.UnknownTool)
        val companies = reach.companies().filter { it.code != companyCode || !ownHasModules }
        return AssistantToolResult(true, kotlinx.serialization.json.JsonArray(companies.map { company ->
            buildJsonObject { put("code", company.code); put("name", company.name) }
        }).toString())
    }

    /**
     * The tool's own preview, run before the user decided, so it can change nothing and reach nothing else (GLOBAL_AGENT.md,
     * Preview sandbox). It gets a connection of its own, NOT from the pool, closed for good afterwards, whose every
     * transaction is read only for its whole life (`SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY` before the first
     * transaction, plus `SET TRANSACTION READ ONLY`); the connection the module code sees refuses commit, autocommit and
     * read-only changes, close and unwrap; and the module service refuses to open any other connection meanwhile
     * ([ModuleAccessService.withoutNewConnections]). A preview makes no HTTP request of any kind either: that is the
     * module's rule (and its tests'), the JVM cannot enforce it here. A call in another company is checked again (the reach,
     * the company's switch, the permission there) and previewed on a dedicated connection of THAT company. The exception: the
     * previews of the server's own tools read the control database through their services (the person, a company, an
     * administrator, the last catalog read, the last Core version read), never a request nor a write (Core 0.28.2).
     */
    override fun preview(name: String, arguments: JsonObject): AssistantPreview {
        val none = JsonArray(emptyList())
        if (name == ListCompanies) return AssistantPreview(none)
        val acting = AssistantActingCompany.of(arguments)
        if (acting is AssistantActingCompany.Argument.Malformed) return AssistantPreview(none, AssistantActingCompany.malformed())
        if (acting is AssistantActingCompany.Argument.Code && isServerTool(name)) return AssistantPreview(none, AssistantActingCompany.serverToolRefusal())
        val target = (acting as? AssistantActingCompany.Argument.Code)?.code?.takeIf { elsewhere(name, it) }
        val toolArguments = AssistantActingCompany.without(arguments)
        // The rows the policy puts first (the target company, why a read waits), resolved before the sandbox: they may read the control database.
        val policyRows = policy(name, arguments).rows.map { (label, value) -> AssistantTools.row(label, value) }
        if (target != null) {
            // Checked on a pooled connection first (the reach), then previewed on a dedicated one of the same company.
            if (tenant { connection -> grants.grants(connection) } == null) return AssistantPreview(none)
            val registered = reachTools().firstOrNull { it.qualifiedName == name }
            val opened = open(target) ?: return AssistantPreview(none, reach.outOfReach(target))
            val checked = opened.connection.use {
                val (checked, refusal) = checkElsewhere(registered, target, opened)
                checked ?: return AssistantPreview(none, refusal)
            }
            val preview = checked.registered.tool.preview ?: return AssistantPreview(JsonArray(policyRows))
            val connection = access.dedicatedTenantConnectionForCompany(target) ?: return AssistantPreview(none, "No se pudo abrir la empresa.")
            return sandbox(name, connection, policyRows) { guarded ->
                preview(McpToolCall(toolArguments, checked.permissions.withActivityActor(checked.actor), guarded, access, ActivityActor.AssistantAgentName, checked.registered.moduleId))
            }
        }
        val connection = connections.openDedicated() ?: return AssistantPreview(none, "No se pudo abrir la empresa.")
        val now = try {
            grants.grants(connection)
        } catch (failure: Exception) {
            runCatching { connection.close() }
            log.error("Assistant preview {} failed in company {}: {}", name, companyCode, failure.javaClass.name)
            return AssistantPreview(none, "No se pudo preparar la vista previa.")
        }
        val registered = now?.tools?.firstOrNull { it.qualifiedName == name }
        val preview = registered?.tool?.preview
        val permissions = registered?.let(now.permissions)
        if (now == null || registered == null || preview == null || permissions == null) {
            runCatching { connection.close() }
            return AssistantPreview(if (registered == null || permissions == null) none else JsonArray(policyRows))
        }
        // Resolved before the sandbox closes: it may open a connection of its own.
        val activity = actor().viaAssistant()
        return sandbox(name, connection, policyRows) { guarded ->
            preview(McpToolCall(toolArguments, permissions.withActivityActor(activity), guarded, access, ActivityActor.AssistantAgentName, registered.moduleId))
        }
    }

    /** Runs [preview] on [connection] made read only for good, then rolls back and closes it. */
    private fun sandbox(name: String, connection: Connection, policyRows: List<JsonObject>, preview: (Connection) -> List<com.ideasdeveloper.bms.server.modules.McpPreviewRow>): AssistantPreview {
        try {
            connection.autoCommit = true
            connection.createStatement().use { it.execute("SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY") }
            connection.autoCommit = false
            connection.createStatement().use { it.execute("SET TRANSACTION READ ONLY") }
            val guarded = PreviewConnection.guard(connection)
            return AssistantPreview(JsonArray(policyRows + access.withoutNewConnections { preview(guarded) }.map { AssistantTools.row(it.label, it.value) }))
        } catch (failure: McpToolException) {
            return AssistantPreview(JsonArray(emptyList()), failure.message.orEmpty())
        } catch (failure: Exception) {
            log.error("Assistant preview {} failed in company {}: {}", name, companyCode, failure.javaClass.name)
            return AssistantPreview(JsonArray(emptyList()), "No se pudo preparar la vista previa.")
        } finally {
            runCatching { connection.rollback() }
            runCatching { connection.close() }
        }
    }

    companion object {
        /** The Core's own tool of the assistant (Core 0.28.0): the companies a person reaches with acting_company. */
        const val ListCompanies = "asistente_list_companies"
        const val ReachModuleId = "asistente"

        // The own place does not have the tool (execute answers it after releasing the connection).
        private val NotHere = AssistantToolResult(false, "")
    }
}

/** The connection a preview works on: reads and rollbacks only. */
internal object PreviewConnection {
    private val refused = setOf("commit", "setAutoCommit", "setReadOnly", "close", "abort", "unwrap", "setTransactionIsolation", "releaseSavepoint", "setHoldability")

    fun guard(real: Connection): Connection = java.lang.reflect.Proxy.newProxyInstance(
        Connection::class.java.classLoader, arrayOf(Connection::class.java),
    ) { _, method, arguments ->
        if (method.name in refused) throw java.sql.SQLException("Una vista previa solo puede leer: no confirma ni cambia la transaccion.")
        try {
            method.invoke(real, *(arguments ?: emptyArray()))
        } catch (failure: java.lang.reflect.InvocationTargetException) {
            throw failure.targetException
        }
    } as Connection
}
