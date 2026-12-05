package com.ideasdeveloper.bms.modules.crm.mcp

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
import com.ideasdeveloper.bms.server.modules.McpToolCall
import com.ideasdeveloper.bms.server.modules.McpToolException
import com.ideasdeveloper.bms.server.outbound.OutboundOrigin
import com.ideasdeveloper.bms.ui.UiFieldValues
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import com.ideasdeveloper.bms.modules.crm.CrmAssignees
import com.ideasdeveloper.bms.modules.crm.api.CrmFieldType
import com.ideasdeveloper.bms.modules.crm.CrmForms
import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.CrmLeadInput
import com.ideasdeveloper.bms.modules.crm.CrmMentions
import com.ideasdeveloper.bms.modules.crm.people.CrmNotify
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.modules.crm.automation.CrmPreflight
import com.ideasdeveloper.bms.modules.crm.CrmRestoreCheck
import com.ideasdeveloper.bms.modules.crm.CrmScreens
import com.ideasdeveloper.bms.modules.crm.api.CrmStage
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.modules.crm.api.StageKind
import com.ideasdeveloper.bms.modules.crm.restoreCheck
import kotlinx.serialization.json.contentOrNull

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
