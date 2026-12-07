package com.ideasdeveloper.bms.server.modules

import com.ideasdeveloper.bms.server.i18n.I18n
import com.ideasdeveloper.bms.server.i18n.trIn
import com.ideasdeveloper.bms.server.notifications.ModuleNotifier
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.math.BigDecimal
import java.sql.Connection
import java.time.LocalDate
import java.util.UUID

/**
 * A function a module offers to AI agents through the MCP endpoint (module "agentes").
 *
 * An agent acts as the user that connected it and never gets more than that user: the endpoint only
 * lists and runs a tool when the module is installed and enabled for the company and the user holds
 * [permission] at the moment of the call. Handlers must apply the same rules as the module's screens
 * (visibility scopes, ownership...) using [McpToolCall.permissions], exactly like a route would.
 */
class McpTool(
    // Unique within the module, [a-z][a-z0-9_]*; agents see it as "<moduleId>_<name>".
    val name: String,
    val title: String,
    // What the tool does and when to use it, written for the model.
    val description: String,
    val permission: String,
    val inputSchema: JsonObject = McpSchema.obj(),
    // Only reads data. Read-only agent tokens can use read-only tools only.
    val readOnly: Boolean = false,
    // Deletes or overwrites data that cannot be recovered.
    val destructive: Boolean = false,
    // Sends something out of the company (an email, a WhatsApp message, a request to another service...). The in-app
    // assistant's confirmation card says so (Core 0.14.0).
    val outbound: Boolean = false,
    /**
     * What the call would really do, resolved for a person to confirm it (Core 0.14.0): the record's name instead of its
     * id, the recipient's name and address, the final text of a message. Read only (it runs before the user decides,
     * with the same permissions); throw McpToolException when the arguments do not resolve. Null: the confirmation
     * shows the arguments only.
     */
    val preview: ((McpToolCall) -> List<McpPreviewRow>)? = null,
    // Runs on an IO thread with the company's tenant database; returns the result for the agent.
    val handler: (McpToolCall) -> JsonElement,
) {
    /**
     * Las etiquetas de los campos propios de la herramienta para la tarjeta de confirmación del asistente (Core 0.24.0); ver
     * [McpFieldLabels]. No viajan al modelo ni a los agentes MCP. Se fijan con [withFieldLabels].
     */
    var fieldLabels: McpFieldLabels = McpFieldLabels.None
        private set

    /**
     * Pone las etiquetas de campos de esta herramienta (nombre de la propiedad -> texto en español, idioma base) y la devuelve.
     * Se traducen con el catálogo del paquete que declaró la herramienta (el de su handler): escribe cada texto con `msg(...)` y añádelo a su en.json.
     */
    fun withFieldLabels(labels: Map<String, String>): McpTool = withFieldLabels(McpFieldLabels(I18n.namespaceOf(handler.javaClass), labels))

    /** Copia las etiquetas ya hechas (para quien envuelve una herramienta de otro paquete y debe conservarlas). */
    fun withFieldLabels(labels: McpFieldLabels): McpTool = apply { fieldLabels = labels }

    /**
     * Argumentos de primer nivel que el handler acepta a propósito sin anunciarlos en [inputSchema] (un alias heredado que ya no se
     * ofrece pero que un agente antiguo aún puede enviar; Core 0.24.0). No viajan al modelo ni a los agentes MCP. El asistente rechaza
     * antes de la tarjeta de confirmación cualquier otra clave fuera del esquema; estas se admiten y su fila lleva su nombre.
     * Se fijan con [withAcceptedArguments].
     */
    var acceptedArguments: Set<String> = emptySet()
        private set

    /** Añade alias heredados que el handler acepta sin anunciarlos (ver [acceptedArguments]) y devuelve la herramienta. */
    fun withAcceptedArguments(vararg names: String): McpTool = apply { acceptedArguments = acceptedArguments + names }

    /**
     * The constructor of Core < 0.14.0, kept so packages compiled before [outbound] and [preview] existed still link
     * (CRM_EXTENSION_API.md C0.1). Hidden from source: new code uses the primary constructor.
     */
    @Deprecated("Binary compatibility with packages built against Core < 0.14.0", level = DeprecationLevel.HIDDEN)
    constructor(
        name: String,
        title: String,
        description: String,
        permission: String,
        inputSchema: JsonObject = McpSchema.obj(),
        readOnly: Boolean = false,
        destructive: Boolean = false,
        handler: (McpToolCall) -> JsonElement,
    ) : this(name, title, description, permission, inputSchema, readOnly, destructive, false, null, handler)
}

/**
 * Las etiquetas de los campos de una herramienta, escritas por el paquete dueño: el nombre de una propiedad de primer nivel de su
 * esquema -> su texto en español. Sirven solo para la fila de la tarjeta de confirmación del asistente (la etiqueta del esquema
 * `title` manda; después estas; después las genéricas del Core). El Core no nombra campos que pertenecen a un módulo o a una
 * extensión: los pone aquí el paquete. [namespace] es el catálogo con que se traduce cada texto.
 */
class McpFieldLabels(val namespace: String, labels: Map<String, String>) {
    private val byKey: Map<String, String> = labels.mapKeys { (key, _) -> normalize(key) }

    /** El texto base (en español) de [key], o null si el paquete no lo etiqueta. */
    fun base(key: String): String? = byKey[normalize(key)]

    /** La etiqueta de [key] en el idioma de la petición actual, o null si el paquete no lo etiqueta. */
    fun label(key: String): String? = base(key)?.let { trIn(namespace, it) }

    companion object {
        // Antes de [None]: el companion se inicializa en orden.
        private val separators = Regex("[_\\-.\\s]+")

        val None = McpFieldLabels(I18n.CoreNamespace, emptyMap())

        /** Clave común de `due_date`, `dueDate` y `due-date`. */
        fun normalize(key: String): String = key.replace(separators, "").lowercase()
    }
}

/** One line of a tool's [McpTool.preview]: a label for people and the resolved value, both shown in full. */
data class McpPreviewRow(val label: String, val value: String)

/**
 * What the registry checks before offering a module's tool, so a mistake in one module never breaks
 * the endpoint for the rest: a valid name, a qualified name MCP clients accept (Claude allows up to
 * 64 characters) and a permission the module itself declares, so the business owner can grant it.
 */
object McpToolRules {
    const val MaxQualifiedNameLength = 64
    private val namePattern = Regex("^[a-z][a-z0-9_]*$")

    fun problem(definition: ModuleDefinition, tool: McpTool): String? = when {
        !namePattern.matches(tool.name) -> "el nombre debe cumplir [a-z][a-z0-9_]*"
        "${definition.id}_${tool.name}".length > MaxQualifiedNameLength -> "'${definition.id}_${tool.name}' pasa de $MaxQualifiedNameLength caracteres"
        definition.permissions.none { it.id == tool.permission } -> "el permiso '${tool.permission}' no esta declarado en el modulo"
        else -> null
    }
}

/**
 * A module's own MCP: everything it tells AI agents about itself. The "agentes" module is only the
 * bridge between these and the model; it knows nothing about any module, so a module update that
 * changes its MCP reaches agents without updating anything else.
 */
class ModuleMcp(
    // Guidance for the model, written by the module: what the module is for, how its tools fit
    // together and the rules to follow. Agents receive it only while they can use some tool of it.
    val instructions: String,
    val tools: List<McpTool>,
)

// Module id of the server's own MCP (companies and modules), offered to server owners only; no module may use it.
const val ServerMcpModuleId = "servidor"

// The MCP of an installed module, as the registry exposes it, with the tools that passed McpToolRules.
class RegisteredModuleMcp(
    val moduleId: String,
    val moduleName: String,
    val instructions: String,
    val tools: List<RegisteredMcpTool>,
    /**
     * Names (without the module prefix) of the tools only the in-app assistant gets, never an MCP agent (Core 0.28.2): the
     * server's sensitive person tools (administrators, passwords, packages, Core update, assistant and translator settings,
     * quotas), behind the assistant's card. [forAgents] leaves them out, with [agentInstructions] instead of [instructions].
     */
    val assistantOnlyTools: Set<String> = emptySet(),
    val agentInstructions: String = instructions,
) {
    // The constructor installed packages link against (frozen, CRM_EXTENSION_API.md 2.5).
    constructor(moduleId: String, moduleName: String, instructions: String, tools: List<RegisteredMcpTool>) :
        this(moduleId, moduleName, instructions, tools, emptySet(), instructions)

    /** Names (without the module prefix) of the tools only MCP agents get ([ServerModule.mcpAgentOnlyTools]); set by the registry. */
    var agentOnlyTools: Set<String> = emptySet()
        internal set

    /** What MCP agents get of this module: every tool but [assistantOnlyTools]. */
    fun forAgents(): RegisteredModuleMcp = if (assistantOnlyTools.isEmpty()) this else
        RegisteredModuleMcp(moduleId, moduleName, agentInstructions, tools.filter { it.tool.name !in assistantOnlyTools }).also { it.agentOnlyTools = agentOnlyTools }
}

// A tool of an installed module, as the registry exposes it to the MCP endpoint.
class RegisteredMcpTool(val moduleId: String, val moduleName: String, val tool: McpTool) {
    val qualifiedName: String get() = "${moduleId}_${tool.name}"
}

/** One call of a tool: the agent's arguments, the user's permissions in the module and the tenant. */
class McpToolCall(
    val arguments: JsonObject,
    val permissions: ModulePermissions,
    val tenant: Connection,
    val access: ModuleAccessService,
    // Name of the agent token, to tell in activity logs that an agent did the change.
    val agentName: String,
    // Module that owns the tool.
    val moduleId: String,
) {
    // Creates notifications for users with this module as their origin.
    val notifier: ModuleNotifier get() = access.notificationsFor(moduleId)

    /**
     * Who acts, for the activity log: the user behind the agent, already shown as "Agente de <usuario>"
     * (with the switcher or owner-group origin when there is one). Same as `permissions.activityActor`.
     */
    val activityActor: com.ideasdeveloper.bms.server.activity.ActivityActor get() = permissions.activityActor

    private fun primitive(key: String): String? = (arguments[key] as? JsonPrimitive)?.contentOrNull?.trim()

    fun string(key: String, maxLength: Int = 2_000): String = primitive(key).orEmpty().take(maxLength)

    fun requiredString(key: String, maxLength: Int = 2_000): String =
        string(key, maxLength).ifEmpty { throw McpToolException("El argumento '$key' es obligatorio.") }

    // Whether the agent sent the argument (to tell "leave as is" from "clear").
    fun has(key: String): Boolean = arguments.containsKey(key)

    fun int(key: String, default: Int, range: IntRange): Int {
        val value = primitive(key)?.takeIf { it.isNotEmpty() } ?: return default
        val number = value.toIntOrNull() ?: throw McpToolException("El argumento '$key' debe ser un numero entero.")
        return number.coerceIn(range)
    }

    fun boolean(key: String, default: Boolean = false): Boolean =
        (arguments[key] as? JsonPrimitive)?.let { it.booleanOrNull ?: it.contentOrNull?.toBooleanStrictOrNull() } ?: default

    fun uuid(key: String): UUID? = primitive(key)?.takeIf { it.isNotEmpty() }?.let {
        runCatching { UUID.fromString(it) }.getOrNull() ?: throw McpToolException("El argumento '$key' debe ser un id valido.")
    }

    fun requiredUuid(key: String): UUID = uuid(key) ?: throw McpToolException("El argumento '$key' es obligatorio.")

    fun date(key: String): LocalDate? = primitive(key)?.takeIf { it.isNotEmpty() }?.let {
        runCatching { LocalDate.parse(it) }.getOrNull() ?: throw McpToolException("El argumento '$key' debe ser una fecha AAAA-MM-DD.")
    }

    fun decimal(key: String): BigDecimal? = primitive(key)?.takeIf { it.isNotEmpty() }?.let {
        it.toBigDecimalOrNull() ?: throw McpToolException("El argumento '$key' debe ser un numero.")
    }
}

// An error the agent can fix (bad argument, record not found...). Its message is returned to the agent.
class McpToolException(message: String) : Exception(message)

/** Builders for the JSON Schema of tool arguments. */
object McpSchema {
    fun obj(properties: Map<String, JsonObject> = emptyMap(), required: List<String> = emptyList()): JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", JsonObject(properties))
        if (required.isNotEmpty()) put("required", JsonArray(required.map(::JsonPrimitive)))
        put("additionalProperties", false)
    }

    fun string(description: String, enum: List<String> = emptyList(), format: String? = null): JsonObject = buildJsonObject {
        put("type", "string")
        put("description", description)
        if (enum.isNotEmpty()) put("enum", JsonArray(enum.map(::JsonPrimitive)))
        format?.let { put("format", it) }
    }

    fun integer(description: String, minimum: Int? = null, maximum: Int? = null): JsonObject = buildJsonObject {
        put("type", "integer")
        put("description", description)
        minimum?.let { put("minimum", it) }
        maximum?.let { put("maximum", it) }
    }

    fun number(description: String): JsonObject = buildJsonObject {
        put("type", "number")
        put("description", description)
    }

    fun boolean(description: String): JsonObject = buildJsonObject {
        put("type", "boolean")
        put("description", description)
    }

    fun date(description: String): JsonObject = string("$description Formato AAAA-MM-DD.", format = "date")

    fun uuid(description: String): JsonObject = string(description, format = "uuid")
}
