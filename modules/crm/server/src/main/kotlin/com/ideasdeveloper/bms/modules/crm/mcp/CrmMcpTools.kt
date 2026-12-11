// MCP tools of the CRM leads: read tools and the lead write tools (create, update, move, restore, note).

package com.ideasdeveloper.bms.modules.crm.mcp

import com.ideasdeveloper.bms.modules.crm.texts.CrmTextSpecs
import com.ideasdeveloper.bms.modules.crm.CrmReservationNames
import com.ideasdeveloper.bms.modules.crm.sendFrom
import com.ideasdeveloper.bms.server.outbound.OutboundOrigin
import com.ideasdeveloper.bms.server.modules.McpSchema
import com.ideasdeveloper.bms.server.modules.McpPreviewRow
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.McpToolCall
import com.ideasdeveloper.bms.server.modules.McpToolException
import com.ideasdeveloper.bms.server.modules.ModuleMcp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.mcp.CrmLeadWriteTools.create
import com.ideasdeveloper.bms.modules.crm.mcp.CrmLeadWriteTools.update
import com.ideasdeveloper.bms.modules.crm.mcp.CrmLeadWriteTools.move
import com.ideasdeveloper.bms.modules.crm.mcp.CrmLeadWriteTools.restore
import com.ideasdeveloper.bms.modules.crm.mcp.CrmLeadWriteTools.note
import kotlinx.serialization.json.contentOrNull
import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import com.ideasdeveloper.bms.modules.crm.CrmAssignees
import com.ideasdeveloper.bms.modules.crm.CrmAttachments
import com.ideasdeveloper.bms.modules.crm.api.CrmChannel
import com.ideasdeveloper.bms.modules.crm.api.CrmChannelContext
import com.ideasdeveloper.bms.modules.crm.api.CrmChannelException
import com.ideasdeveloper.bms.modules.crm.CrmChannels
import com.ideasdeveloper.bms.modules.crm.api.CrmEmail
import com.ideasdeveloper.bms.modules.crm.CrmFieldSections
import com.ideasdeveloper.bms.modules.crm.api.CrmFieldType
import com.ideasdeveloper.bms.modules.crm.CrmFields
import com.ideasdeveloper.bms.modules.crm.CrmForms
import com.ideasdeveloper.bms.modules.crm.CrmImportMcpTools
import com.ideasdeveloper.bms.modules.crm.CrmInbox
import com.ideasdeveloper.bms.modules.crm.CrmIntegrationMcpTools
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmLeadFilter
import com.ideasdeveloper.bms.modules.crm.CrmMail
import com.ideasdeveloper.bms.modules.crm.CrmMentions
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.modules.crm.CrmScreenProviders
import com.ideasdeveloper.bms.modules.crm.CrmScreens
import com.ideasdeveloper.bms.modules.crm.api.CrmStage
import com.ideasdeveloper.bms.modules.crm.CrmStay
import com.ideasdeveloper.bms.modules.crm.api.CrmUser
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.modules.crm.people.CrmNotify
import com.ideasdeveloper.bms.modules.crm.screens.CrmAdminScreens
import com.ideasdeveloper.bms.modules.crm.importing.CrmImportSources
import com.ideasdeveloper.bms.modules.crm.fields.answersTo
import com.ideasdeveloper.bms.modules.crm.mcp.CrmMcpTools.actor
import com.ideasdeveloper.bms.modules.crm.mcp.CrmMcpTools.context
import com.ideasdeveloper.bms.modules.crm.mcp.CrmMcpTools.json
import com.ideasdeveloper.bms.modules.crm.mcp.CrmMcpTools.lead
import com.ideasdeveloper.bms.modules.crm.mcp.CrmMcpTools.leadArguments
import com.ideasdeveloper.bms.modules.crm.mcp.CrmMcpTools.ownerArguments
import com.ideasdeveloper.bms.modules.crm.mcp.CrmMcpTools.ownersChange
import com.ideasdeveloper.bms.modules.crm.mcp.CrmMcpTools.readableLead
import com.ideasdeveloper.bms.modules.crm.mcp.CrmMcpTools.stage
import com.ideasdeveloper.bms.modules.crm.mcp.CrmMcpTools.visibleLead
import com.ideasdeveloper.bms.ui.UiFieldValues
import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.CrmLeadInput
import com.ideasdeveloper.bms.modules.crm.automation.CrmPreflight
import com.ideasdeveloper.bms.modules.crm.CrmRestoreCheck
import com.ideasdeveloper.bms.modules.crm.api.StageKind
import com.ideasdeveloper.bms.modules.crm.restoreCheck

// ── Read and routing tools ──

/**
 * Agent tools of the CRM. They load the same [CrmScreens.Context] as the screens, so an agent sees
 * only the leads of its user's scope (interests, ownership, reception, "see all") and follows the
 * same rules to create, edit, move and assign leads.
 */
object CrmMcpTools {
    // Assigned users (several, all equal). `owner` (heredado, un solo usuario) ya no se anuncia pero ownersRequest lo sigue aceptando.
    internal val ownerArguments = mapOf(
        "owners" to buildJsonObject {
            put("type", "array")
            put("description", "Nombres de los usuarios asignados; todos iguales.")
            put("items", buildJsonObject { put("type", "string") })
        },
        "ownersMode" to McpSchema.string("Sobre los actuales: replace (por defecto), add o remove.", listOf("replace", "add", "remove")),
    )

    /** What the agent asked to do with the assigned users: how and with whom. */
    class OwnersChange(val mode: CrmAssignees.Mode, val ids: List<UUID>)

    /**
     * The assigned users the call asks for, or null when it sends neither `owner` nor `owners`. Names are the ones of
     * list_pipeline (an email also works); an unknown one is an error. A blank `owner` with replace leaves nobody assigned.
     */
    internal fun ownersChange(call: McpToolCall, context: CrmScreens.Context, legacy: List<CrmUser> = emptyList(), blankNeedsPermission: Boolean = true): OwnersChange? =
        ownersRequest(call.arguments, context.canAssign, context.users, legacy, blankNeedsPermission)

    /** [ownersChange] over the raw arguments, with no database: the rules of owner / owners / ownersMode. */
    /** The single assigned user of older agents: no longer advertised in the schemas, still accepted (the assistant shows it by its name). */
    const val LegacyOwnerArgument = "owner"

    fun ownersRequest(arguments: JsonObject, canAssign: Boolean, users: List<CrmUser>, legacy: List<CrmUser> = emptyList(), blankNeedsPermission: Boolean = true): OwnersChange? {
        if ("owner" !in arguments && "owners" !in arguments) return null
        val modeText = (arguments["ownersMode"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim().lowercase()
        val mode = when (modeText) {
            "", "replace" -> CrmAssignees.Mode.Replace
            "add" -> CrmAssignees.Mode.Add
            "remove" -> CrmAssignees.Mode.Remove
            else -> throw McpToolException("'ownersMode' debe ser replace, add o remove (recibido '$modeText').")
        }
        val sent = when (val owners = arguments["owners"]) {
            is JsonArray -> owners.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.flatMap { CrmAssignees.parseList(it) }
            is JsonNull -> emptyList()
            is JsonPrimitive -> CrmAssignees.parseList(owners.content)
            else -> emptyList()
        }
        // `owner` takes several names too ("Ana, Beto"); "Sin asignar" is the explicit way to say nobody.
        val ownerText = (arguments[LegacyOwnerArgument] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull.orEmpty()
        val people = (sent + CrmAssignees.parseList(ownerText)).filter { it != CrmForms.Unassigned }.distinctBy { it.lowercase() }
        if (!canAssign) {
            // Creating a lead with a blank owner asks for nothing: it just starts assigned to the user like the form does.
            if (!blankNeedsPermission && people.isEmpty() && mode == CrmAssignees.Mode.Replace) return null
            throw McpToolException("El usuario no puede cambiar los asignados del lead.")
        }
        // Removing may name users that no longer have access (shown as "<usuario> (sin acceso)"): they can still be taken out.
        val matched = CrmAssignees.match(people, users + if (mode == CrmAssignees.Mode.Remove) legacy else emptyList())
        if (matched.unmatched.isNotEmpty()) {
            throw McpToolException("No son usuarios con acceso al CRM: ${matched.unmatched.joinToString()}. Usuarios: ${users.joinToString { it.name }}.")
        }
        if (mode != CrmAssignees.Mode.Replace && matched.ids.isEmpty()) throw McpToolException("Indica a quien anadir o quitar en 'owners'.")
        return OwnersChange(mode, matched.ids)
    }

    /** The bulk tool never empties the assigned users by omission: owners / owner must be sent (an empty owners list or "Sin asignar" empties them). */
    fun ownersRequiredForBulk(arguments: JsonObject, canAssign: Boolean, users: List<CrmUser>, legacy: List<CrmUser> = emptyList()): OwnersChange =
        ownersRequest(arguments, canAssign, users, legacy)
            ?: throw McpToolException("Indica owners (lista, vacia para dejar sin asignar) u owner; ownersMode: replace, add o remove.")

    internal val leadArguments = mapOf(
        "name" to McpSchema.string("Nombre de la persona."),
        "email" to McpSchema.string("Correo.", format = "email"),
        "phone" to McpSchema.string("Telefono con codigo de pais."),
        "stage" to McpSchema.string("Etapa del embudo."),
        "interest" to McpSchema.string("Interes, si la empresa los usa."),
        "source" to McpSchema.string("Origen, por ejemplo Web, WhatsApp o Referido."),
        "language" to McpSchema.string("Idioma."),
        "message" to McpSchema.string("Mensaje o consulta original."),
        "details" to McpSchema.string("Notas fijas del lead."),
        "targetStart" to McpSchema.date("Ingreso (check-in)."),
        "targetEnd" to McpSchema.date("Salida (check-out); igual o posterior al ingreso."),
        "estimatedValue" to McpSchema.number("Valor estimado."),
        "followUpOn" to McpSchema.date("Proximo seguimiento."),
        "customFields" to buildJsonObject {
            put("type", "object")
            put("description", "Por nombre o clave: texto, numero, fecha AAAA-MM-DD, true/false o arreglo de opciones. Archivos solo desde la app.")
        },
    ) + ownerArguments

    // What this module tells agents about itself (see ModuleMcp): leads, settings and integrations.
    val mcp: ModuleMcp
        get() = ModuleMcp(instructions(), tools + CrmSettingsMcpTools.tools + CrmAutomationMcpTools.tools + CrmIntegrationMcpTools.withProviders() + CrmImportMcpTools.tools + CrmImportSources.mcpTools + CrmScreenProviders.otherMcpTools)

    private fun instructions(): String =
        "El CRM sigue leads por un embudo de etapas; cerrar en etapa ganada o perdida termina el seguimiento. " +
            "Cada lead es un cliente de Clientes (el contacto se guarda alli). Con intereses activados, cada usuario ve solo los leads de sus intereses o los que tiene " +
            "asignados (varios asignados, todos iguales, sin responsable principal): veras exactamente lo que ve tu usuario. " +
            "Si mencionan a tu usuario en una nota, ves ese lead mientras este abierto, solo para leerlo y responder con notas (add_lead_note). " +
            "Etapas, intereses y usuarios se nombran como en list_pipeline. " +
            "Asignados: owners (nombres) con ownersMode replace, add o remove; cada usuario anadido recibe el aviso Te asignaron un lead. Un usuario sugerido, al aprobarlo, se anade a los asignados. " +
            "Menciones: mentions (nombres o correos) o @Nombre en el texto de la nota; cada mencionado recibe el aviso Te mencionaron en un lead (no quien se menciona a si mismo). " +
            "targetStart y targetEnd escriben en los campos de fecha elegidos como ingreso y salida (stayDates de list_pipeline; error si no hay); tambien valen en customFields. " +
            "Antes de enviar un mensaje a un lead, crear una reserva, cambiar configuracion o integraciones (afecta a toda la empresa), " +
            "delete_lead, bulk_update_leads, start_import, automatizaciones, inmobiliaria_update_property, inmobiliaria_create_deal, inmobiliaria_advance_deal o " +
            "close_property_sale (cerrar venta), muestra lo que vas a hacer y espera la confirmacion del usuario; no los encadenes sin que la pida. " +
            "Las credenciales de las integraciones y del correo (API keys, tokens, secretos, contrasenas) se configuran solo en la app; " +
            "nunca las pidas ni las recibas. Las integraciones con otros servicios y las fuentes externas de importacion son extensiones que cada empresa instala " +
            "y activa en Empresa > Extensiones: si una herramienta responde que la extension no esta activa, dile al usuario que la instale o la active alli. Las automatizaciones (list_automations) envian plantillas, cambian etapas o campos, avisan a usuarios y usan ${CrmReservationNames.systemSource()} " +
            "cuando se dispara su evento o su fecha; los campos de tipo Boton de la ficha (press_lead_button) y las automatizaciones manuales (run_automation) " +
            "se ejecutan solo a pedido del usuario y con su confirmacion."

    val tools: List<McpTool> get() = listOf(
        McpTool(
            name = "list_pipeline",
            title = "Etapas, intereses y usuarios asignables",
            description = "Devuelve etapas (en orden), intereses, usuarios asignables (owners), customFields y stayDates. Usalo antes de crear o mover leads.",
            permission = CrmScreens.View,
            readOnly = true,
        ) { call -> pipeline(call) },
        McpTool(
            name = "search_leads",
            title = "Buscar leads",
            description = "Busca leads por nombre, correo, telefono, origen o mensaje, con filtros por etapa y asignado. Los mas recientes primero. Incluye los de menciones (readOnly).",
            permission = CrmScreens.View,
            readOnly = true,
            inputSchema = McpSchema.obj(
                mapOf(
                    "query" to McpSchema.string("Texto a buscar."),
                    "stage" to McpSchema.string("Solo esta etapa."),
                    "mine" to McpSchema.boolean("Solo donde el usuario esta asignado."),
                    "openOnly" to McpSchema.boolean("Sin ganados ni perdidos."),
                    "limit" to McpSchema.integer("Maximo de resultados.", 1, 100),
                    "offset" to McpSchema.integer("Resultados a saltar.", 0),
                ),
            ),
        ) { call -> search(call) },
        McpTool(
            name = "get_lead",
            title = "Ver lead",
            description = "Lead con datos, owners, mentioned y actividad. readOnly=true si lo ve por mencion. Si se tradujo: messageOriginal/detailsOriginal y ...Language.",
            permission = CrmScreens.View,
            readOnly = true,
            inputSchema = McpSchema.obj(mapOf("id" to McpSchema.uuid("Id del lead.")), required = listOf("id")),
        ) { call -> lead(call) },
        McpTool(
            name = "list_follow_ups",
            title = "Seguimientos pendientes",
            description = "Leads abiertos con seguimiento hasta una fecha (incluye vencidos), el mas proximo primero.",
            permission = CrmScreens.View,
            readOnly = true,
            inputSchema = McpSchema.obj(
                mapOf(
                    "until" to McpSchema.date("Fecha limite; por defecto dentro de 7 dias."),
                    "mine" to McpSchema.boolean("Solo donde el usuario esta asignado."),
                ),
            ),
        ) { call -> followUps(call) },
        McpTool(
            name = "pipeline_summary",
            title = "Resumen del embudo",
            description = "Totales de leads visibles: abiertos, creados y ganados en el periodo, seguimientos vencidos y leads por etapa.",
            permission = CrmScreens.View,
            readOnly = true,
            inputSchema = McpSchema.obj(mapOf("days" to McpSchema.integer("Dias del periodo; por defecto 30.", 1, 365))),
        ) { call -> summary(call) },
        McpTool(
            name = "create_lead",
            title = "Crear lead",
            description = "Crea un lead. Usa el cliente con el mismo correo o telefono; si no hay, crea un prospecto en Clientes. Busca antes para no duplicar.",
            permission = CrmScreens.Manage,
            inputSchema = McpSchema.obj(leadArguments, required = listOf("name")),
        ) { call -> create(call) }.withAcceptedArguments(LegacyOwnerArgument),
        McpTool(
            name = "update_lead",
            title = "Editar lead",
            description = "Cambia solo lo enviado; texto vacio borra el dato.",
            permission = CrmScreens.Manage,
            inputSchema = McpSchema.obj(leadArguments + ("id" to McpSchema.uuid("Id del lead.")), required = listOf("id")),
        ) { call -> update(call) }.withAcceptedArguments(LegacyOwnerArgument),
        McpTool(
            name = "move_lead",
            title = "Mover lead de etapa",
            description = "Pasa un lead a otra etapa; una ganada o perdida lo cierra.",
            permission = CrmScreens.Manage,
            inputSchema = McpSchema.obj(
                mapOf("id" to McpSchema.uuid("Id del lead."), "stage" to McpSchema.string("Etapa destino.")),
                required = listOf("id", "stage"),
            ),
        ) { call -> move(call) },
        McpTool(
            name = "restore_lead",
            title = "Restaurar lead archivado",
            description = "Saca un lead del archivo y lo vuelve a la etapa que tenia; si ya estaba abierto no hace nada. " +
                "${CrmReservationNames.name() ?: "Las reservas"} y las importaciones no restauran leads por su cuenta.",
            permission = CrmScreens.Manage,
            inputSchema = McpSchema.obj(mapOf("id" to McpSchema.uuid("Id del lead.")), required = listOf("id")),
        ) { call -> restore(call) },
        McpTool(
            name = "add_lead_note",
            title = "Agregar nota a un lead",
            description = "Agrega una nota a un lead. mentions o @Nombre en el texto avisa a esos usuarios. Devuelve mentioned y notRecognized.",
            // View: a mentioned user without crm.leads.manage can answer; for leads inside the scope note() still asks for crm.leads.manage.
            permission = CrmScreens.View,
            inputSchema = McpSchema.obj(
                mapOf(
                    "id" to McpSchema.uuid("Id del lead."),
                    "note" to McpSchema.string("Texto de la nota."),
                    "mentions" to buildJsonObject {
                        put("type", "array")
                        put("description", "Usuarios a mencionar, ademas de los @ del texto.")
                        put("items", buildJsonObject { put("type", "string") })
                    },
                ),
                required = listOf("id", "note"),
            ),
        ) { call -> note(call) },
        McpTool(
            name = "get_lead_messages",
            title = "Mensajes de un lead",
            description = "Mensajes enviados y recibidos con un lead (correo, WhatsApp, Messenger, Instagram), del mas reciente al mas antiguo.",
            permission = CrmScreens.View,
            readOnly = true,
            inputSchema = McpSchema.obj(
                mapOf("id" to McpSchema.uuid("Id del lead."), "limit" to McpSchema.integer("Maximo de mensajes.", 1, 100)),
                required = listOf("id"),
            ),
        ) { call -> messages(call) },
        McpTool(
            name = "list_message_templates",
            title = "Plantillas y canales de mensajes",
            description = "Lista las plantillas de mensajes y los canales para escribir a leads.",
            permission = CrmScreens.View,
            readOnly = true,
        ) { call -> templates(call) },
        McpTool(
            name = "send_message",
            title = "Enviar mensaje a un lead",
            description = "Envia un mensaje a un lead por un canal, con texto propio o plantilla (sus marcadores se llenan con datos del lead). " +
                "Le llega de inmediato: muestra el mensaje y espera confirmacion.",
            permission = CrmScreens.Manage,
            preview = { call -> sendPreview(call) },
            // Sends something out of the company (the assistant's confirmation card says so).
            outbound = true,
            inputSchema = McpSchema.obj(
                mapOf(
                    "id" to McpSchema.uuid("Id del lead."),
                    "channel" to McpSchema.string("Id o nombre de list_message_templates, por ejemplo email o WhatsApp."),
                    "text" to McpSchema.string("Texto del mensaje; si se omite, la plantilla."),
                    "subject" to McpSchema.string("Asunto (correo); si se omite, el de la plantilla."),
                    "template" to McpSchema.string("Nombre de la plantilla."),
                ),
                required = listOf("id", "channel"),
            ),
        ) { call -> send(call) },
        McpTool(
            name = "mark_lead_reviewed",
            title = "Marcar lead como revisado",
            description = "Quita el aviso de revision de un lead (volvio a escribir o posible duplicado).",
            permission = CrmScreens.Manage,
            inputSchema = McpSchema.obj(mapOf("id" to McpSchema.uuid("Id del lead.")), required = listOf("id")),
        ) { call -> reviewed(call) },
        McpTool(
            name = "list_pending_assignments",
            title = "Asignaciones pendientes",
            description = "Leads con un usuario sugerido por aprobar o descartar.",
            permission = CrmScreens.Assign,
            readOnly = true,
            inputSchema = McpSchema.obj(mapOf("limit" to McpSchema.integer("Maximo de leads.", 1, 100))),
        ) { call -> pendingAssignments(call) },
        McpTool(
            name = "resolve_assignment",
            title = "Aprobar o descartar asignacion",
            description = "Aprueba (el sugerido se anade a los asignados) o descarta la sugerencia de asignado de un lead.",
            permission = CrmScreens.Assign,
            inputSchema = McpSchema.obj(
                mapOf("id" to McpSchema.uuid("Id del lead."), "approve" to McpSchema.boolean("true aprueba, false descarta.")),
                required = listOf("id", "approve"),
            ),
        ) { call -> resolveAssignment(call) },
        McpTool(
            name = "delete_lead",
            title = "Eliminar lead",
            description = "Elimina un lead con su actividad; el cliente queda en Clientes. No se puede deshacer: confirma con el usuario antes.",
            permission = CrmScreens.Delete,
            preview = { call -> leadPreview(call) },
            destructive = true,
            inputSchema = McpSchema.obj(mapOf("id" to McpSchema.uuid("Id del lead.")), required = listOf("id")),
        ) { call -> delete(call) },
    )

    internal fun context(call: McpToolCall) = CrmScreens.Context.load(call.tenant, call.permissions)

    // The user, marked as acting through an agent in the lead's activity.
    internal fun actor(call: McpToolCall): CrmActor {
        val actor = CrmRepository.actor(call.tenant, call.permissions, call.access.userIdentity(call.tenant, call.permissions))
        // The author string of the history names the agent; the activity log keeps the user with "Agente de <usuario>".
        return actor.copy(name = "${actor.name} (agente ${call.agentName})", activity = call.activityActor)
    }

    internal fun visibleLead(call: McpToolCall, context: CrmScreens.Context): CrmLead =
        CrmRepository.lead(call.tenant, call.requiredUuid("id"))?.takeIf { context.scope.canSee(it.interestId, it.ownerUserIds) }
            ?: throw McpToolException("Lead no encontrado o no visible para el usuario.")

    // Scope or an active mention: only to read a lead and add notes (get_lead, get_lead_messages, add_lead_note). Every other tool uses [visibleLead].
    internal fun readableLead(call: McpToolCall, context: CrmScreens.Context): CrmLead =
        CrmRepository.lead(call.tenant, call.requiredUuid("id"))?.takeIf { context.readAccess(it).canRead }
            ?: throw McpToolException("Lead no encontrado o no visible para el usuario.")

    internal fun stage(context: CrmScreens.Context, name: String): CrmStage =
        context.stages.firstOrNull { it.name.equals(name, ignoreCase = true) || it.id.toString() == name }
            ?: throw McpToolException("No existe la etapa '$name'. Etapas: ${context.stages.joinToString { it.name }}.")

    private fun pipeline(call: McpToolCall): JsonElement {
        val context = context(call)
        return buildJsonObject {
            putJsonArray("stages") {
                context.stages.forEach { stage ->
                    add(buildJsonObject {
                        put("id", stage.id.toString())
                        put("name", stage.name)
                        put("kind", stage.kind.id)
                    })
                }
            }
            put("interestsEnabled", context.interestsEnabled)
            if (context.interestsEnabled) {
                putJsonArray("interests") { context.usableInterests.forEach { add(JsonPrimitive(it.name)) } }
                put("canUseNoInterest", context.scope.seesAll || context.scope.reception)
            }
            putJsonArray("customFields") {
                context.fields.forEach { field ->
                    add(
                        buildJsonObject {
                            put("key", field.key)
                            put("name", field.label)
                            put("type", field.type.label)
                            if (field.type == CrmFieldType.Dropdown) {
                                putJsonArray("options") { field.options.forEach { add(JsonPrimitive(it)) } }
                                put("multiple", field.multiple)
                            }
                            put("required", field.required)
                            put("section", CrmFieldSections.title(field, context.sections))
                        },
                    )
                }
            }
            // Sections of the lead form in order; a custom field can be in any of them (fixed = built-in, cannot be deleted).
            putJsonArray("sections") {
                CrmFieldSections.sorted(context.sections).forEach { section ->
                    add(buildJsonObject { put("name", section.name); put("fixed", section.isSystem) })
                }
            }
            // The date fields that are the check-in and check-out: targetStart and targetEnd write in them.
            val stay = CrmStay.effective(context.stay, context.fields)
            put(
                "stayDates",
                buildJsonObject {
                    put("start", context.fields.firstOrNull { it.key == stay.startKey }?.label.orEmpty())
                    put("end", context.fields.firstOrNull { it.key == stay.endKey }?.label.orEmpty())
                },
            )
            put("canAssign", context.canAssign)
            putJsonArray("owners") { context.users.forEach { add(JsonPrimitive(it.name)) } }
        }
    }

    private fun filter(call: McpToolCall, context: CrmScreens.Context) = CrmLeadFilter(
        ownerUserId = if (call.boolean("mine")) context.scope.userId ?: throw McpToolException("El usuario no puede tener leads propios.") else null,
        stageId = call.string("stage", 60).takeIf { it.isNotEmpty() }?.let { stage(context, it).id },
        search = call.string("query", 100),
        openOnly = call.boolean("openOnly"),
        // The leads the user was mentioned in show too (read-only).
        withMentions = true,
    )

    private fun search(call: McpToolCall): JsonElement {
        val context = context(call)
        val filter = filter(call, context)
        val limit = call.int("limit", 20, 1..100)
        val offset = call.int("offset", 0, 0..100_000)
        val leads = CrmRepository.leads(call.tenant, context.scope, filter, limit, offset)
        return buildJsonObject {
            put("total", CrmRepository.count(call.tenant, context.scope, filter))
            putJsonArray("leads") { leads.forEach { add(json(it, context, brief = true, mentions = true)) } }
        }
    }

    internal fun lead(call: McpToolCall): JsonElement {
        val context = context(call)
        val lead = readableLead(call, context)
        val access = context.readAccess(lead)
        return JsonObject(json(lead, context, brief = false) + buildJsonObject {
            // Seen only because of a mention: the agent may read it and add notes, nothing else.
            if (!access.canWrite) put("readOnly", true)
            putJsonArray("mentioned") {
                CrmMentions.active(call.tenant, lead.id).forEach { mention ->
                    add(buildJsonObject {
                        put("name", CrmRepository.displayNames(call.tenant, context.names, listOf(mention.userId)))
                        if (mention.byName.isNotBlank()) put("by", mention.byName)
                        put("at", mention.at.toString())
                    })
                }
            }
            putJsonArray("activity") {
                val entries = CrmRepository.activity(call.tenant, lead.id, 30)
                // Reading the notes counts as opening them (what was never evaluated is queued, one statement).
                entries.filter { it.kind == "note" && it.id != null }.let { notes -> CrmTextSpecs.thread(call.permissions.companyCode, call.tenant, CrmTextSpecs.Note, notes.associate { it.id!! to it.body }, notes.associate { it.id!! to it.entries }) }
                entries.forEach { entry ->
                    add(buildJsonObject {
                        put("kind", entry.kind)
                        put("body", entry.body.take(2_000))
                        if (entry.kind == "note") CrmTextSpecs.agentBody(entry.entries).forEach { (key, value) -> put(key, value.take(2_000)) }
                        entry.fromStage?.let { put("fromStage", it) }
                        entry.toStage?.let { put("toStage", it) }
                        put("author", entry.author)
                        put("at", entry.createdAt.toString())
                    })
                }
            }
        })
    }

    private fun followUps(call: McpToolCall): JsonElement {
        val context = context(call)
        val until = call.date("until") ?: context.today.plusDays(7)
        val filter = CrmLeadFilter(ownerUserId = if (call.boolean("mine")) context.scope.userId else null)
        val leads = CrmRepository.followUps(call.tenant, context.scope, filter, until, 100)
        return buildJsonObject { putJsonArray("leads") { leads.forEach { add(json(it, context, brief = true)) } } }
    }

    private fun summary(call: McpToolCall): JsonElement {
        val context = context(call)
        val days = call.int("days", 30, 1..365)
        val totals = CrmRepository.summary(call.tenant, context.scope, context.today.minusDays(days.toLong()), context.today)
        val perStage = CrmRepository.board(call.tenant, context.scope, CrmLeadFilter(), 0).second
        return buildJsonObject {
            put("days", days)
            put("open", totals.open)
            put("createdInPeriod", totals.createdSince)
            put("wonInPeriod", totals.wonSince)
            put("overdueFollowUps", totals.overdue)
            putJsonArray("stages") {
                context.stages.forEach { stage ->
                    add(buildJsonObject {
                        put("name", stage.name)
                        put("kind", stage.kind.id)
                        put("leads", perStage[stage.id] ?: 0)
                    })
                }
            }
        }
    }

    // The agent's arguments over [base], as the lead form would send them.
    private fun messages(call: McpToolCall): JsonElement {
        val context = context(call)
        val lead = readableLead(call, context)
        return buildJsonObject {
            put("id", lead.id.toString())
            putJsonArray("messages") {
                val thread = CrmInbox.messages(call.tenant, lead.id, call.int("limit", 20, 1..100))
                val received = thread.filter { it.direction == "in" }
                CrmTextSpecs.thread(call.permissions.companyCode, call.tenant, CrmTextSpecs.Message, received.associate { it.id to it.body }, received.associate { it.id to it.entries })
                thread.forEach { message ->
                    add(buildJsonObject {
                        put("direction", if (message.direction == "out") "enviado" else "recibido")
                        put("channel", CrmChannels.find(message.channel)?.label ?: message.channel)
                        if (message.subject.isNotEmpty()) put("subject", message.subject)
                        put("body", message.body.take(5_000))
                        CrmTextSpecs.agentBody(message.entries).forEach { (key, value) -> put(key, value.take(5_000)) }
                        put("status", message.status)
                        if (message.error.isNotEmpty()) put("error", message.error)
                        put("author", message.author)
                        put("at", message.createdAt.toString())
                    })
                }
            }
        }
    }

    private fun templates(call: McpToolCall): JsonElement = buildJsonObject {
        putJsonArray("channels") {
            CrmChannels.all.forEach { channel ->
                add(buildJsonObject {
                    put("id", channel.id)
                    put("name", channel.label)
                })
            }
        }
        putJsonArray("templates") {
            CrmMail.templates(call.tenant).forEach { template ->
                add(buildJsonObject {
                    put("name", template.name)
                    put("subject", template.subject)
                    put("body", template.body.take(5_000))
                })
            }
        }
    }

    // Same composition and channel checks as the reply form of the lead, with the rules of an agent's message: what it types
    // goes out as plain text and a template is translated only from the translations already saved. The preview and the
    // send call the same code, and the preview makes no request of any kind (it runs before the user decided).
    private fun compose(call: McpToolCall, context: CrmScreens.Context, lead: CrmLead, notes: MutableList<String>): Triple<CrmChannel, CrmEmail, Map<String, String>> {
        val wanted = call.requiredString("channel", 40)
        val channel = CrmChannels.all.firstOrNull { it.id.equals(wanted, ignoreCase = true) || it.label.equals(wanted, ignoreCase = true) }
            ?: throw McpToolException("No existe el canal '$wanted'. Canales: ${CrmChannels.all.joinToString { it.label }}.")
        val values = mapOf(
            "channel" to channel.label,
            "template" to call.string("template", 200),
            "text" to call.string("text", 20_001),
            "subject" to call.string("subject", 500),
        )
        val (_, email) = try {
            CrmAdminScreens.composeReply(context, lead, values, notes, fromAgent = true)
        } catch (failure: CrmValidationException) {
            throw McpToolException(failure.message.orEmpty())
        }
        return Triple(channel, email, values)
    }

    // What the confirmation shows: who gets it, by which channel and address, and the final text (template filled in).
    private fun sendPreview(call: McpToolCall): List<McpPreviewRow> {
        val context = CrmScreens.Context.load(call.tenant, call.permissions, call.access.serverMail)
        val lead = visibleLead(call, context)
        val notes = mutableListOf<String>()
        val (channel, email, values) = compose(call, context, lead, notes)
        val templateHtml = values["text"].isNullOrBlank() && CrmMail.templates(call.tenant).firstOrNull { it.name == values["template"] }?.body?.let { Regex("<[a-zA-Z][^>]*>").containsMatchIn(it) } == true
        return listOfNotNull(
            McpPreviewRow("Destinatario (lead)", lead.name),
            McpPreviewRow("Canal", channel.label),
            McpPreviewRow("Se envia a", if (channel.id == "email") lead.email else lead.phone.ifBlank { lead.email }),
            email.subject.takeIf { it.isNotBlank() }?.let { McpPreviewRow("Asunto", it) },
            McpPreviewRow("Mensaje (completo)", email.text),
            McpPreviewRow("Formato", if (templateHtml) "Plantilla de la empresa con formato HTML: aqui se ve solo su texto" else "Texto sin formato: se envia tal cual, sin HTML"),
            notes.takeIf { it.isNotEmpty() }?.let { McpPreviewRow("Traduccion", it.joinToString("\n")) },
        )
    }

    private fun leadPreview(call: McpToolCall): List<McpPreviewRow> {
        val context = context(call)
        val lead = visibleLead(call, context)
        return listOf(
            McpPreviewRow("Lead que se elimina", lead.name),
            McpPreviewRow("Correo", lead.email.ifBlank { "-" }),
            McpPreviewRow("Telefono", lead.phone.ifBlank { "-" }),
            McpPreviewRow("Etapa", context.stage(lead.stageId)?.name ?: "-"),
        )
    }

    private fun send(call: McpToolCall): JsonElement {
        val context = CrmScreens.Context.load(call.tenant, call.permissions, call.access.serverMail)
        val lead = visibleLead(call, context)
        val (channel, email, values) = compose(call, context, lead, mutableListOf())
        val actor = actor(call)
        try {
            val externalId = channel.sendFrom(CrmChannelContext(call.tenant, call.access.serverMail), lead, email, actor)
            CrmInbox.addMessage(call.tenant, lead.id, "out", channel.id, email.subject, email.text, externalId, "sent", "", actor.userId, actor.name, actor.activity,
                template = values["template"]?.takeIf { it.isNotBlank() }, to = lead.email.takeIf { channel.id == "email" && it.isNotBlank() },
            )
        } catch (failure: CrmChannelException) {
            CrmInbox.addMessage(call.tenant, lead.id, "out", channel.id, email.subject, email.text, null, "failed", failure.message.orEmpty(), actor.userId, actor.name, actor.activity,
                template = values["template"]?.takeIf { it.isNotBlank() }, to = lead.email.takeIf { channel.id == "email" && it.isNotBlank() },
            )
            throw McpToolException("No se pudo enviar por ${channel.label}: ${failure.message.orEmpty()}")
        }
        return buildJsonObject {
            put("id", lead.id.toString())
            put("result", "Mensaje enviado por ${channel.label}.")
        }
    }

    private fun reviewed(call: McpToolCall): JsonElement {
        val context = context(call)
        val lead = visibleLead(call, context)
        if (lead.reviewReason.isEmpty()) throw McpToolException("Ese lead no tiene nada pendiente de revisar.")
        CrmRepository.clearReview(call.tenant, lead, actor(call))
        return buildJsonObject {
            put("id", lead.id.toString())
            put("result", "Lead marcado como revisado.")
        }
    }

    private fun pendingAssignments(call: McpToolCall): JsonElement {
        val context = context(call)
        return buildJsonObject {
            putJsonArray("leads") {
                CrmRepository.pendingSuggestions(call.tenant, context.scope, call.int("limit", 50, 1..100)).forEach { add(json(it, context, brief = true)) }
            }
        }
    }

    private fun resolveAssignment(call: McpToolCall): JsonElement {
        val context = context(call)
        if (!context.canAssign) throw McpToolException("El usuario no tiene permiso para asignar leads.")
        if (!call.has("approve")) throw McpToolException("El argumento 'approve' es obligatorio.")
        val lead = visibleLead(call, context)
        val suggested = lead.suggestedOwnerUserId ?: throw McpToolException("Ese lead no tiene una sugerencia de asignado pendiente.")
        val approve = call.boolean("approve")
        val resolved = CrmRepository.resolveSuggestion(call.tenant, lead, approve, context.names, actor(call), OutboundOrigin.Agent)
        CrmNotify.assigned(call.tenant, call.notifier, lead.id, listOfNotNull(resolved.added), context.scope.userId)
        return buildJsonObject {
            put("id", lead.id.toString())
            put(
                "result",
                when {
                    resolved.noAccess -> "El usuario sugerido ya no tiene acceso: se descarto la sugerencia y no se asigno a nadie."
                    approve -> "Asignado: ${context.names.user(suggested)} se anadio a los asignados del lead."
                    else -> "Sugerencia descartada."
                },
            )
        }
    }

    private fun delete(call: McpToolCall): JsonElement {
        val context = context(call)
        val lead = visibleLead(call, context)
        if (!CrmRepository.deleteLead(call.tenant, lead, actor(call), context.stage(lead.stageId)?.name)) throw McpToolException("Ese lead ya no existe.")
        return buildJsonObject {
            put("id", lead.id.toString())
            put("result", "Lead ${lead.name} eliminado; el cliente sigue en Clientes.")
        }
    }

    internal fun json(lead: CrmLead, context: CrmScreens.Context, brief: Boolean, mentions: Boolean = false): JsonObject = buildJsonObject {
        put("id", lead.id.toString())
        if (mentions) {
            // Read-only when the user reaches the lead only through a mention; mentioned = users with active access.
            put("readOnly", !context.readAccess(lead).canWrite)
            putJsonArray("mentioned") {
                CrmMentions.active(context.tenant, lead.id).forEach { add(JsonPrimitive(CrmRepository.displayNames(context.tenant, context.names, listOf(it.userId)))) }
            }
        }
        put("customerId", lead.customerId.toString())
        put("name", lead.name)
        put("email", lead.email)
        put("phone", lead.phone)
        val stage = context.stage(lead.stageId)
        put("stage", stage?.name.orEmpty())
        put("stageKind", stage?.kind?.id.orEmpty())
        if (context.interestsEnabled) put("interest", lead.interestId?.let { context.names.interest(it) } ?: CrmForms.NoInterest)
        // owners: every assigned user (all equal). owner: the same names joined by comma, kept for older agents.
        // Users without access appear as "<usuario> (sin acceso)": that name also works to remove them with ownersMode=remove.
        val ownerNames = lead.ownerUserIds.map { CrmRepository.displayNames(context.tenant, context.names, listOf(it)) }
        putJsonArray("owners") { ownerNames.forEach { add(JsonPrimitive(it)) } }
        put("owner", if (ownerNames.isEmpty()) CrmForms.Unassigned else ownerNames.joinToString(", "))
        put("source", lead.source)
        lead.followUpOn?.let { put("followUpOn", it.toString()) }
        lead.estimatedValue?.let { put("estimatedValue", it.toPlainString()) }
        put("createdAt", lead.createdAt.toString())
        lead.closedAt?.let { put("closedAt", it.toString()) }
        if (lead.reviewReason.isNotEmpty()) put("needsReview", lead.reviewReason)
        if (brief) {
            put("message", lead.message.take(300))
        } else {
            put("language", lead.language)
            put("message", lead.message)
            put("details", lead.details)
            // The original of the client (and its language) when the text was translated: the model answers in the language of the person.
            // Opening a lead through the assistant counts as opening it: what was never evaluated is queued (RecordTexts.opened).
            CrmTextSpecs.agentOriginals(CrmTextSpecs.opened(context.tenant, lead, context.fields)).forEach { (key, value) -> put(key, value) }
            lead.targetStart?.let { put("targetStart", it.toString()) }
            lead.targetEnd?.let { put("targetEnd", it.toString()) }
            lead.suggestedOwnerUserId?.let { put("suggestedOwner", context.names.user(it)) }
            val files = CrmAttachments.forLead(context.tenant, lead.id)
            if (context.fields.isNotEmpty()) {
                put(
                    "customFields",
                    buildJsonObject {
                        context.fields.forEach { field ->
                            if (field.type == CrmFieldType.Files) {
                                putJsonArray(field.label) { files[field.key].orEmpty().forEach { add(JsonPrimitive(listOf(it.path, it.name).filter { p -> p.isNotEmpty() }.joinToString("/"))) } }
                            } else {
                                lead.customFields[field.key]?.let { put(field.label, it) }
                            }
                        }
                    },
                )
            }
            putJsonArray("documents") {
                files[CrmFields.Documents].orEmpty().forEach { add(JsonPrimitive(listOf(it.path, it.name).filter { p -> p.isNotEmpty() }.joinToString("/"))) }
            }
        }
    }
}

// ── Lead write tools ──

/** Lo que antes eran miembros privados de [CrmMcpTools]: se movio sin cambiar su comportamiento (CRM_EXTENSION_API.md C1.4). */
internal object CrmLeadWriteTools {
    internal fun create(call: McpToolCall): JsonElement {
        val context = context(call)
        val values = (leadValues(call, emptyMap()) + customValues(call, context)).toMutableMap()
        values["stage"] = values["stage"]?.takeIf { it.isNotEmpty() }?.let { stage(context, it).name }
            ?: context.stages.firstOrNull { it.kind == StageKind.Open }?.name.orEmpty()
        // Like the form: users limited to their interests start with the first one.
        if (values["interest"].isNullOrEmpty() && context.interestsEnabled && !context.scope.seesAll && !context.scope.reception) {
            values["interest"] = context.usableInterests.firstOrNull()?.name.orEmpty()
        }
        // Throws when the user cannot assign; without owner/owners the lead starts assigned to the user (like the form).
        val change = ownersChange(call, context, blankNeedsPermission = false)
        val input = parse(values, context)
        if (!context.scope.canUseInterest(input.interestId)) throw McpToolException("El usuario no puede crear leads de ese interes.")
        // An agent that brings no email creates the lead with a generic one (CrmGenericEmail), like an integration.
        val owned = input.copy(
            genericEmail = true,
            ownerUserIds = if (change != null) CrmAssignees.combine(emptyList(), change.mode, change.ids)
            else listOfNotNull(context.scope.userId?.takeIf { id -> context.users.any { it.id == id } }),
        )
        val stage = context.stage(input.stageId)!!
        val id = CrmRepository.createLead(call.tenant, owned, stage, actor(call), fields = context.fields, scope = context.scope, origin = OutboundOrigin.Agent)
        CrmNotify.newLead(call.tenant, id)
        CrmNotify.assigned(call.tenant, call.notifier, id, owned.ownerUserIds.orEmpty(), context.scope.userId)
        return json(CrmRepository.lead(call.tenant, id)!!, context, brief = false)
    }
    internal fun update(call: McpToolCall): JsonElement {
        val context = context(call)
        val lead = visibleLead(call, context)
        val current = mapOf(
            "name" to lead.name,
            "email" to lead.email,
            "phone" to lead.phone,
            "stage" to (context.stage(lead.stageId)?.name.orEmpty()),
            "interest" to (lead.interestId?.let { context.names.interest(it) }.orEmpty()),
            "source" to lead.source,
            "language" to lead.language,
            "message" to lead.message,
            "details" to lead.details,
            "estimatedValue" to lead.estimatedValue?.toPlainString().orEmpty(),
            "followUpOn" to lead.followUpOn?.toString().orEmpty(),
        )
        // The assigned users only change when the agent sends owner/owners (throws when the user cannot assign).
        val change = ownersChange(call, context, CrmRepository.legacyUsers(call.tenant, context.users, lead.ownerUserIds))
        val values = (leadValues(call, current) + customValues(call, context)).toMutableMap()
        if (call.has("stage")) values["stage"] = stage(context, call.string("stage", 60)).name
        val parsed = parse(values, context, lead.customFields)
        // A new stage is applied afterwards like move_lead, which records the stage history.
        val input = parsed.copy(
            stageId = lead.stageId,
            // null (nothing sent): the assigned users are not touched at all.
            ownerUserIds = change?.let { CrmAssignees.combineKeepingInactive(lead.ownerUserIds, it.mode, it.ids, context.users.map { user -> user.id }) },
        )
        if (input.interestId != lead.interestId && !context.scope.canUseInterest(input.interestId)) throw McpToolException("El usuario no puede asignar ese interes.")
        // Checked before saving anything: an archived lead does not change stage.
        if (call.has("stage") && parsed.stageId != lead.stageId && lead.archivedAt != null) throw McpToolException("Restaura el lead antes de moverlo.")
        // A stage change that an automation of the new stage wants a person to confirm is refused before anything of this change is saved.
        if (call.has("stage") && parsed.stageId != lead.stageId && lead.archivedAt == null) {
            context.stage(parsed.stageId)?.let { target ->
                CrmPreflight.refusal(call.tenant, lead.copy(name = parsed.name, email = parsed.email, phone = parsed.phone), target, actor(call))
                    ?.let { throw McpToolException("No se guardo nada: la etapa no se cambio. $it Corrige el correo del lead y vuelve a intentarlo.") }
            }
        }
        val ownersChanged = CrmRepository.updateLead(call.tenant, lead, input, context.stages, context.names, actor(call), context.fields, origin = OutboundOrigin.Agent)
        // Only the users really added are told.
        CrmNotify.assigned(call.tenant, call.notifier, lead.id, ownersChanged.added, context.scope.userId)
        if (call.has("stage") && parsed.stageId != lead.stageId) {
            CrmRepository.lead(call.tenant, lead.id)?.let { moveChecked(call, context, it, context.stage(parsed.stageId)!!) }
        }
        val updated = CrmRepository.lead(call.tenant, lead.id)!!
        return if (context.scope.canSee(updated.interestId, updated.ownerUserIds)) {
            json(updated, context, brief = false)
        } else {
            buildJsonObject {
                put("id", lead.id.toString())
                put("result", "Cambios guardados. El lead paso a un interes que el usuario no ve.")
            }
        }
    }
    internal fun move(call: McpToolCall): JsonElement {
        val context = context(call)
        val lead = visibleLead(call, context)
        val target = stage(context, call.requiredString("stage", 60))
        moveChecked(call, context, lead, target)
        return json(CrmRepository.lead(call.tenant, lead.id)!!, context, brief = true)
    }
    // Same rule as dragging on the board: with rooms chosen in the reservations extension the lead is won by confirming the reservation.
    private fun moveChecked(call: McpToolCall, context: CrmScreens.Context, lead: CrmLead, stage: CrmStage) {
        val pendingRooms = CrmHost.chosenRooms(call.tenant, lead.id).isNotEmpty()
        val reserved = CrmHost.reservationsForLead(call.tenant, lead.id).any { it.status !in setOf("canceled", "no_show") }
        if (stage.kind == StageKind.Won && pendingRooms && !reserved) {
            throw McpToolException("${lead.name} tiene habitaciones asignadas: la reserva debe confirmarse desde su ficha en el CRM.")
        }
        try {
            CrmRepository.moveLead(call.tenant, lead, stage, context.stages, actor(call), OutboundOrigin.Agent)
        } catch (failure: CrmValidationException) {
            throw McpToolException(failure.message.orEmpty())
        }
    }
    internal fun restore(call: McpToolCall): JsonElement {
        val context = context(call)
        val lead = visibleLead(call, context)
        return when (restoreCheck(lead.archivedAt != null, call.permissions.has(CrmScreens.Manage))) {
            CrmRestoreCheck.Restore -> {
                if (!CrmRepository.restoreLead(call.tenant, lead.id, actor(call))) throw McpToolException("${lead.name} no esta archivado.")
                json(CrmRepository.lead(call.tenant, lead.id)!!, context, brief = true)
            }
            CrmRestoreCheck.AlreadyOpen -> throw McpToolException("${lead.name} no esta archivado.")
            CrmRestoreCheck.NoPermission -> throw McpToolException("El usuario no puede restaurar leads.")
        }
    }
    internal fun note(call: McpToolCall): JsonElement {
        val context = context(call)
        // The one write a mention allows: with the scope it needs crm.leads.manage (as before), through a mention it does not.
        val lead = readableLead(call, context)
        if (!CrmMentions.canAddNote(context.readAccess(lead), call.permissions.has(CrmScreens.Manage))) {
            throw McpToolException("El usuario no puede agregar notas a ese lead.")
        }
        val body = try {
            CrmForms.note(mapOf("note" to call.string("note", 10_000)))
        } catch (failure: CrmValidationException) {
            throw McpToolException(failure.message.orEmpty())
        }
        val chosen = mentionNames(call)
        val unmatched = CrmAssignees.match(chosen, context.mentionable).unmatched
        if (unmatched.isNotEmpty()) {
            throw McpToolException("No son usuarios con acceso al CRM: ${unmatched.joinToString()}. Usuarios: ${context.mentionable.joinToString { it.name }}.")
        }
        val actor = actor(call)
        val result = CrmMentions.addNote(call.tenant, lead.id, body, chosen, context.mentionable, actor, CrmMentions.canGrant(context.readAccess(lead)), OutboundOrigin.Agent)
        CrmNotify.mentioned(call.tenant, call.notifier, lead.id, body, actor, result.mentioned)
        return buildJsonObject {
            put("id", lead.id.toString())
            put("result", "Nota agregada.")
            putJsonArray("mentioned") { result.mentioned.forEach { add(JsonPrimitive(it.name)) } }
            if (!result.granted) put("mentionsIgnored", "Solo quien gestiona el lead da acceso al mencionar: las @ quedaron como texto.")
            if (result.unknown.isNotEmpty()) putJsonArray("notRecognized") { result.unknown.forEach { add(JsonPrimitive(it)) } }
        }
    }
    // `mentions` of add_lead_note: names or emails, as an array (a plain text with commas also works).
    private fun mentionNames(call: McpToolCall): List<String> = when (val sent = call.arguments["mentions"]) {
        is JsonArray -> sent.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.flatMap { CrmAssignees.parseList(it) }
        is JsonNull -> emptyList()
        is JsonPrimitive -> CrmAssignees.parseList(sent.content)
        else -> emptyList()
    }.distinctBy { it.lowercase() }
    private fun leadValues(call: McpToolCall, base: Map<String, String>): Map<String, String> =
        base + leadArguments.keys.filter { it != "customFields" && it !in ownerArguments && call.has(it) }.associateWith { call.string(it, 10_000) }
    // customFields of the call as form values, by field key.
    private fun customValues(call: McpToolCall, context: CrmScreens.Context): Map<String, String> {
        val sent = call.arguments["customFields"] as? JsonObject ?: return emptyMap()
        return sent.entries.associate { (name, value) ->
            val field = context.fields.firstOrNull { it.key == name || it.answersTo(name) }
                ?: throw McpToolException("No existe el campo personalizado $name (ver list_pipeline).")
            if (field.type == CrmFieldType.Files) throw McpToolException("Los archivos de ${field.label} se adjuntan desde la app.")
            if (field.type == CrmFieldType.Button) throw McpToolException("${field.label} es un boton, no guarda valores: usa press_lead_button.")
            field.key to when (value) {
                is JsonArray -> UiFieldValues.options(value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull })
                is JsonNull -> ""
                is JsonPrimitive -> value.content
                else -> throw McpToolException("Valor invalido para ${field.label}.")
            }
        }
    }
    private fun parse(values: Map<String, String>, context: CrmScreens.Context, stored: JsonObject = JsonObject(emptyMap())): CrmLeadInput = try {
        CrmForms.parseLead(values, context.stages, context.interests, context.interestsEnabled, context.users, context.fields, stored, context.stay)
    } catch (failure: CrmValidationException) {
        throw McpToolException(failure.message.orEmpty())
    }
}
