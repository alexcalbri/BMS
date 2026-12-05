package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiFieldValues
import com.ideasdeveloper.bms.ui.UiLabelColor
import com.ideasdeveloper.bms.ui.UiTone
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.api.CrmField
import com.ideasdeveloper.bms.modules.crm.api.CrmLeadFilter
import com.ideasdeveloper.bms.modules.crm.api.CrmStage
import com.ideasdeveloper.bms.modules.crm.api.CrmUser
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.modules.crm.api.StageKind
import com.ideasdeveloper.bms.modules.crm.api.StageTone

data class CrmInterest(val id: UUID, val name: String, val position: Int)

data class CrmActivity(
    val kind: String,
    val body: String,
    val fromStage: String?,
    val toStage: String?,
    val author: String,
    val createdAt: Instant,
    // Id of the history entry (a note's mentions hang from it); null when built without the database.
    val id: UUID? = null,
    // User who wrote the entry; null for imports and the system. Only notes with an author are staff-written (I18N.md §8).
    val userId: UUID? = null,
)

/**
 * "Sin calificar" over crm_leads "l": a lead has nobody assigned and, when interests are on, no interest
 * either. It leaves as soon as it has at least one assigned user or an interest.
 */
fun unqualifiedSql(interestsEnabled: Boolean): String =
    if (interestsEnabled) "(l.interest_id IS NULL AND ${CrmAssignees.NoneSql})" else CrmAssignees.NoneSql

/** Same rule as [unqualifiedSql] without the database, for tests and for rows already loaded. */
fun isUnqualified(interestId: UUID?, ownerUserIds: Collection<UUID>, interestsEnabled: Boolean): Boolean =
    ownerUserIds.isEmpty() && (!interestsEnabled || interestId == null)

/** SQL condition over crm_leads "l" for the archived state of [filter]; null when archived and open leads both show. */
fun archivedSql(filter: CrmLeadFilter): String? = when {
    filter.archived -> "l.archived_at IS NOT NULL"
    filter.includeArchived -> null
    else -> "l.archived_at IS NULL"
}

data class CrmLeadInput(
    val name: String,
    val email: String,
    val phone: String,
    val stageId: UUID,
    val interestId: UUID?,
    // The users the lead ends up with, or null to leave its assigned users alone (no permission to assign, nothing sent).
    val ownerUserIds: List<UUID>?,
    val source: String,
    val language: String,
    val message: String,
    val details: String,
    val targetStart: LocalDate?,
    val targetEnd: LocalDate?,
    val estimatedValue: BigDecimal?,
    val followUpOn: LocalDate?,
    // Custom fields sent in the form: new value, or null to clear it. Keys not sent stay as they are.
    val custom: Map<String, JsonElement?> = emptyMap(),
    // Files kept in each files field sent in the form (see CrmFields.parseFiles).
    val files: Map<String, List<UUID>> = emptyMap(),
    // The manual form's "usar un correo generico": the lead is created with the next generic address when the email is empty (CrmGenericEmail).
    val genericEmail: Boolean = false,
)

data class CrmStageInput(val name: String, val kind: StageKind, val tone: StageTone, val position: Int, val color: String? = null)

// The color of a stage in the Leads table: the one the company chose (12 names of the app palette) or, automatic, the one of its tone.
object CrmStageColors {
    val Automatic = msg("Automatico")

    private val labels = linkedMapOf(
        UiLabelColor.Gray to msg("Gris"), UiLabelColor.Blue to msg("Azul"), UiLabelColor.Navy to msg("Azul marino"), UiLabelColor.Purple to msg("Morado"),
        UiLabelColor.Pink to msg("Rosa"), UiLabelColor.Red to msg("Rojo"), UiLabelColor.Orange to msg("Naranja"), UiLabelColor.Yellow to msg("Amarillo"),
        UiLabelColor.Lime to msg("Lima"), UiLabelColor.Green to msg("Verde"), UiLabelColor.Teal to msg("Verde azulado"), UiLabelColor.Brown to msg("Cafe"),
    )

    /** Options of the selector: Automatic first, then the 12 names (in the order of the palette). */
    val options: List<String> = listOf(Automatic) + labels.values

    fun label(color: String?): String = labels[color] ?: Automatic

    /** The color to draw for [stage]. */
    fun of(stage: CrmStage?): String = stage?.color?.takeIf { it in labels } ?: UiLabelColor.ofTone(stage?.tone?.id)

    /** The id of a chosen option: null for Automatic or nothing sent; an unknown name is rejected. */
    fun parse(label: String?): String? {
        val text = label.orEmpty().trim()
        if (text.isEmpty() || text == Automatic) return null
        return labels.entries.firstOrNull { it.value == text }?.key
            ?: throw CrmValidationException(tr("Ese color no esta entre los de la lista."))
    }
}

object CrmForms {
    val NoInterest = msg("Sin interes (recepcion)")
    val Unassigned = msg("Sin asignar")
    private const val MaxText = 5000

    /**
     * Reads the lead form. Dropdowns send the visible names, which are mapped back to ids; with
     * interests off the interest is always empty.
     */
    fun parseLead(
        rawValues: Map<String, String>,
        stages: List<CrmStage>,
        interests: List<CrmInterest>,
        interestsEnabled: Boolean,
        users: List<CrmUser>,
        fields: List<CrmField> = emptyList(),
        // Custom values the lead already has (editing), see CrmFields.parseValues.
        stored: JsonObject = JsonObject(emptyMap()),
        // The date fields that are the check-in and check-out (Configuracion > Integraciones); none: no dates.
        stay: CrmStayMapping = CrmStayMapping.None,
        // The manual new-lead form: the email is required unless "usar un correo generico" is marked (a lead edited later may have none).
        requireEmail: Boolean = false,
    ): CrmLeadInput {
        // The old names targetStart and targetEnd (agents) are moved to the mapped fields.
        val mapping = CrmStay.effective(stay, fields)
        val values = CrmStay.withAliases(rawValues, mapping)
        fun text(key: String, max: Int, label: String): String {
            val value = values[key].orEmpty().trim()
            if (value.length > max) throw CrmValidationException(key, tr("{0} admite hasta {1} caracteres.", label, max))
            return value
        }
        val name = text("name", 200, tr("El nombre"))
        if (name.isEmpty()) throw CrmValidationException("name", tr("Escribe el nombre del lead."))
        // The phone is optional (chats and calls often bring only one); a typed email must be valid. The manual form asks for the email
        // (requireEmail) unless the user chose a generic one.
        val email = text("email", 254, tr("El correo"))
        val genericEmail = values["genericEmail"] == "true"
        if (email.isNotEmpty() && !email.matches(Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$"))) throw CrmValidationException("email", tr("Escribe un correo valido o dejalo vacio."))
        if (requireEmail && email.isEmpty() && !genericEmail) throw CrmValidationException("email", tr("Escribe el correo o marca «usar uno generico»."))
        val phone = text("phone", 40, tr("El telefono"))
        val stageName = values["stage"].orEmpty()
        val stage = stages.firstOrNull { it.name == stageName } ?: stages.firstOrNull()
            ?: throw CrmValidationException("stage", tr("Crea al menos una etapa en Configuracion."))
        val interestName = values["interest"].orEmpty()
        val interest = if (!interestsEnabled || interestName.isBlank() || interestName == NoInterest) null else {
            interests.firstOrNull { it.name == interestName } ?: throw CrmValidationException("interest", tr("Ese interes ya no existe."))
        }
        // "owner" is a multiple dropdown (a JSON array of names); an old client sends one plain name.
        val owners = UiFieldValues.options(values["owner"].orEmpty()).filter { it.isNotBlank() && it != Unassigned }.distinct().map { ownerName ->
            users.firstOrNull { it.name == ownerName } ?: throw CrmValidationException("owner", tr("Ese usuario ya no puede tener leads."))
        }
        val custom = CrmFields.parseValues(values, fields, stored)
        // The internal copy of the dates comes from the mapped fields; the end cannot be before the start.
        val (targetStart, targetEnd) = CrmStay.datesAfterSave(mapping, fields, stored, custom)
        return CrmLeadInput(
            name = name,
            email = email,
            phone = phone,
            stageId = stage.id,
            interestId = interest?.id,
            ownerUserIds = owners.map { it.id },
            source = text("source", 120, tr("El origen")),
            language = text("language", 40, tr("El idioma")),
            message = text("message", MaxText, tr("El mensaje")),
            details = text("details", MaxText, tr("Los detalles")),
            targetStart = targetStart,
            targetEnd = targetEnd,
            estimatedValue = money(values["estimatedValue"]),
            followUpOn = date(values["followUpOn"], "followUpOn", tr("La fecha de seguimiento")),
            custom = custom,
            files = CrmFields.parseFiles(values, fields),
            genericEmail = genericEmail,
        )
    }

    fun parseStage(values: Map<String, String>): CrmStageInput {
        val name = values["name"].orEmpty().trim()
        if (name.isEmpty() || name.length > 60) throw CrmValidationException(tr("El nombre de la etapa debe tener entre 1 y 60 caracteres."))
        val kind = StageKind.fromLabel(values["kind"].orEmpty()) ?: StageKind.Open
        val tone = StageTone.fromLabel(values["tone"].orEmpty()) ?: StageTone.Neutral
        val position = values["position"].orEmpty().trim().ifEmpty { "0" }.toIntOrNull()?.takeIf { it in 0..999 }
            ?: throw CrmValidationException(tr("La posicion debe ser un numero entre 0 y 999."))
        return CrmStageInput(name, kind, tone, position, CrmStageColors.parse(values["color"]))
    }

    fun parseInterestName(values: Map<String, String>): String {
        val name = values["name"].orEmpty().trim()
        if (name.isEmpty() || name.length > 60) throw CrmValidationException(tr("El nombre del interes debe tener entre 1 y 60 caracteres."))
        return name
    }

    /** Names or emails the note form's "Mencionar a" field (a multiple dropdown) sent; an old client may send one plain name. */
    fun mentionNames(values: Map<String, String>): List<String> =
        UiFieldValues.options(values["mentions"].orEmpty()).map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }

    fun note(values: Map<String, String>): String {
        val body = values["note"].orEmpty().trim()
        if (body.isEmpty()) throw CrmValidationException(tr("Escribe la nota."))
        if (body.length > MaxText) throw CrmValidationException(tr("La nota admite hasta {0} caracteres.", MaxText))
        return body
    }

    private fun date(raw: String?, key: String, label: String): LocalDate? {
        val value = raw.orEmpty().trim()
        if (value.isEmpty()) return null
        return try {
            LocalDate.parse(value)
        } catch (failure: DateTimeParseException) {
            throw CrmValidationException(key, tr("{0} debe tener el formato AAAA-MM-DD.", label))
        }
    }

    private fun money(raw: String?): BigDecimal? {
        val value = raw.orEmpty().trim().replace(",", "")
        if (value.isEmpty()) return null
        val amount = value.toBigDecimalOrNull()?.takeIf { it.signum() >= 0 && it.scale() <= 2 && it < BigDecimal("1000000000000") }
            ?: throw CrmValidationException("estimatedValue", tr("El valor estimado debe ser un numero positivo con hasta 2 decimales."))
        return amount
    }
}

// Stage sets a company can start from (only while it has no leads).
object CrmTemplates {
    data class Template(val id: String, val label: String, val stages: List<CrmStageInput>)

    private fun stage(name: String, kind: StageKind, tone: StageTone, position: Int) = CrmStageInput(name, kind, tone, position)

    val all = listOf(
        Template(
            "general", msg("General"),
            listOf(
                stage("Nuevo", StageKind.Open, StageTone.Info, 0),
                stage("Contactado", StageKind.Open, StageTone.Warning, 1),
                stage(tr("En seguimiento"), StageKind.Open, StageTone.Danger, 2),
                stage("Ganado", StageKind.Won, StageTone.Success, 3),
                stage("Perdido", StageKind.Lost, StageTone.Neutral, 4),
            ),
        ),
        // Tourism / hospitality: the flow used to answer and book surf, yoga or event inquiries.
        Template(
            "turismo", msg("Turismo y hospedaje"),
            listOf(
                stage("Nuevo", StageKind.Open, StageTone.Info, 0),
                stage("Respondido", StageKind.Open, StageTone.Warning, 1),
                stage(tr("En comunicacion"), StageKind.Open, StageTone.Danger, 2),
                stage("Reservado", StageKind.Won, StageTone.Success, 3),
                stage("Frio", StageKind.Lost, StageTone.Neutral, 4),
                stage(tr("Huesped anterior"), StageKind.Won, StageTone.Success, 5),
            ),
        ),
        Template(
            "inmobiliaria", msg("Bienes raices"),
            listOf(
                stage("Nuevo", StageKind.Open, StageTone.Info, 0),
                stage("Contactado", StageKind.Open, StageTone.Warning, 1),
                stage("Visita", StageKind.Open, StageTone.Danger, 2),
                stage("Oferta", StageKind.Open, StageTone.Warning, 3),
                stage("Cerrado", StageKind.Won, StageTone.Success, 4),
                stage("Perdido", StageKind.Lost, StageTone.Neutral, 5),
            ),
        ),
    )

    fun find(id: String): Template? = all.firstOrNull { it.id == id }
}

// Follow-up badge of an open lead: overdue, today or upcoming.
fun followUpState(followUpOn: LocalDate?, today: LocalDate): Pair<String, String>? = when {
    followUpOn == null -> null
    followUpOn.isBefore(today) -> tr("Seguimiento vencido {0}", followUpOn) to UiTone.Danger
    followUpOn == today -> tr("Seguimiento hoy") to UiTone.Warning
    else -> tr("Seguimiento {0}", followUpOn) to UiTone.Info
}

/** What restoring an archived lead does; decided without the database so it can be tested. */
enum class CrmRestoreCheck { Restore, NoPermission, AlreadyOpen }

/**
 * [canManage]: `crm.leads.manage`. Whether the lead is inside the user's scope is checked before (visibleLead).
 * A lead that is already open is left alone (restoring twice changes nothing).
 */
fun restoreCheck(archived: Boolean, canManage: Boolean): CrmRestoreCheck = when {
    !canManage -> CrmRestoreCheck.NoPermission
    !archived -> CrmRestoreCheck.AlreadyOpen
    else -> CrmRestoreCheck.Restore
}
