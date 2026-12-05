package com.ideasdeveloper.bms.modules.crm.api

import com.ideasdeveloper.bms.modules.crm.leads.CrmLeadQueries.where
import com.ideasdeveloper.bms.modules.crm.screens.CrmButtons
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.ui.UiTone
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import com.ideasdeveloper.bms.modules.crm.CrmAssignees
import com.ideasdeveloper.bms.modules.crm.CrmExit
import com.ideasdeveloper.bms.modules.crm.CrmMentions

/**
 * A value of a form that cannot be saved. [field] is the key of the form field the message is about (the automatic save shows it under that
 * field); null when it is about the form as a whole.
 */
class CrmValidationException(message: String) : Exception(message) {
    var field: String? = null

    constructor(field: String, message: String) : this(message) {
        this.field = field
    }
}

enum class StageKind(val id: String, val label: String) {
    Open("open", msg("Abierta")),
    Won("won", msg("Ganada")),
    Lost("lost", msg("Perdida"));

    companion object {
        fun fromId(id: String): StageKind = entries.firstOrNull { it.id == id } ?: Open
        fun fromLabel(label: String): StageKind? = entries.firstOrNull { it.label == label }
    }
}

// Stage colors are tones: the app paints them with the user's theme.
enum class StageTone(val id: String, val label: String) {
    Info(UiTone.Info, msg("Azul")),
    Warning(UiTone.Warning, msg("Amarillo")),
    Danger(UiTone.Danger, msg("Rojo")),
    Success(UiTone.Success, msg("Verde")),
    Neutral(UiTone.Neutral, msg("Gris"));

    companion object {
        fun fromId(id: String): StageTone = entries.firstOrNull { it.id == id } ?: Neutral
        fun fromLabel(label: String): StageTone? = entries.firstOrNull { it.label == label }
    }
}

// color: name of the palette of the app (UiLabelColor) the company chose for the stage in the Leads table; null = automatic (the one of the tone).
data class CrmStage @JvmOverloads constructor(val id: UUID, val name: String, val kind: StageKind, val tone: StageTone, val position: Int, val color: String? = null)

// A user that can be assigned to leads: active, business owner or holder of a CRM permission. [email] is the profile email.
data class CrmUser(val id: UUID, val name: String, val email: String = "")

data class CrmLead(
    val id: UUID,
    val customerId: UUID,
    val name: String,
    val email: String,
    val phone: String,
    val stageId: UUID,
    val interestId: UUID?,
    // Users assigned to the lead (crm_lead_owners): all equal, none is the main one.
    val ownerUserIds: List<UUID>,
    val source: String,
    val language: String,
    val message: String,
    val details: String,
    val targetStart: LocalDate?,
    val targetEnd: LocalDate?,
    val estimatedValue: BigDecimal?,
    val followUpOn: LocalDate?,
    val stageChangedAt: Instant,
    val closedAt: Instant?,
    val createdAt: Instant,
    // Responsible user proposed by the source (e.g. a listing's agent), waiting for approval.
    val suggestedOwnerUserId: UUID? = null,
    // Why the lead needs a person to check it (e.g. its phone belongs to another customer); "" when not.
    val reviewReason: String = "",
    // Set when the stay ended (reservations check-out): the lead leaves the pipeline and lists.
    val archivedAt: Instant? = null,
    // Set when the lead was restored from the archive: the exit automation leaves it alone until its end date or stage changes.
    val restoredAt: Instant? = null,
    // Values of the custom fields by key (see CrmFields).
    val customFields: JsonObject = JsonObject(emptyMap()),
    // Owned by Clientes; CRM only displays the customer's code.
    val customerCode: String = "",
    // Key the lead was imported (or sent to an external service) with, e.g. "<source>:123"; null when it has none.
    val importKey: String? = null,
)

/**
 * Which leads a user sees. With interests off everybody with the CRM sees every lead. With
 * interests on, a user sees the leads of the interests assigned to them, the leads they are one of the
 * assigned users of (even outside their interests) and, with the reception permission, the leads nobody
 * has categorized yet; "see all" sees everything.
 */
data class CrmScope(
    val userId: UUID?,
    val seesAll: Boolean,
    val reception: Boolean,
    val interestsEnabled: Boolean,
    val interests: Set<UUID>,
) {
    fun canSee(interestId: UUID?, ownerUserIds: Collection<UUID>): Boolean = when {
        !interestsEnabled || seesAll -> true
        userId != null && userId in ownerUserIds -> true
        interestId == null -> reception
        else -> interestId in interests
    }

    /**
     * Whether the user may READ the lead (open it, read its notes and conversation) and ADD notes: the scope
     * of [canSee] or an active mention ([mentioned], see CrmMentions). Never use it to allow any other action:
     * moving, editing, assigning, archiving, deleting and bulk actions keep asking [canSee].
     */
    fun canRead(interestId: UUID?, ownerUserIds: Collection<UUID>, mentioned: Boolean, archived: Boolean = false): Boolean =
        canSee(interestId, ownerUserIds) || mentioned && userId != null && !archived

    // Whether the user may give leads any interest (otherwise only the ones assigned to them).
    fun canUseInterest(interestId: UUID?): Boolean =
        !interestsEnabled || seesAll || if (interestId == null) reception else interestId in interests

    /**
     * SQL condition over crm_leads aliased "l", equivalent to [canSee]; with [withMentions] it is [canRead]
     * (the leads the user was mentioned in are added). Parameters are UUIDs or a collection of UUIDs (bound as uuid[]).
     * Only the views that LIST leads to read pass [withMentions]; every condition used to write stays strict.
     */
    fun sqlCondition(withMentions: Boolean = false): Pair<String, List<Any>> {
        if (!interestsEnabled || seesAll) return "TRUE" to emptyList()
        val parts = mutableListOf<String>()
        val params = mutableListOf<Any>()
        if (userId != null) {
            parts += CrmAssignees.OfUserSql
            params += userId
            if (withMentions) {
                parts += CrmMentions.OfUserSql
                params += userId
            }
        }
        if (reception) parts += "l.interest_id IS NULL"
        if (interests.isNotEmpty()) {
            parts += "l.interest_id = ANY(?)"
            params.add(interests.sortedBy { it.toString() })
        }
        return (if (parts.isEmpty()) "FALSE" else parts.joinToString(" OR ", "(", ")")) to params
    }
}

// Filters of the pipeline and the lead list, on top of the user's scope.
data class CrmLeadFilter(
    val interestId: UUID? = null,
    // Only leads without interest (reception inbox).
    val withoutInterest: Boolean = false,
    // "Sin calificar": leads without assigned users and without interest (see [unqualifiedSql]).
    val unqualified: Boolean = false,
    // Leads where this user is one of the assigned ("Mis leads").
    val ownerUserId: UUID? = null,
    val unassigned: Boolean = false,
    val stageId: UUID? = null,
    val search: String = "",
    val openOnly: Boolean = false,
    // Only archived leads (the "Archivados" column of the pipeline).
    val archived: Boolean = false,
    // Archived leads mixed with the rest ("Mostrar archivados" in the list). Hidden unless asked for.
    val includeArchived: Boolean = false,
    // Also the leads the user was mentioned in (CrmScope.canRead). Only the lead views and the agent search turn it on.
    val withMentions: Boolean = false,
)

// Who performs a change. userId is null for server owners: they are not users of the company database.
// [activity] is the Core actor the company activity log stores ("Agente de <usuario>", "Automatizacion <nombre>", "<integracion>"...);
// [name] stays the author string of the lead history. Every real call site gives [activity]: the default only keeps
// old call sites compiling and stores "Sistema".
data class CrmActor(val userId: UUID?, val name: String, val activity: ActivityActor = ActivityActor.system())

/**
 * Something a lead is interested in or bought: a property of the website (source "wordpress"), a
 * room of a PMS ("cloudbeds") or an item typed by hand ("manual").
 */
data class CrmItem(
    val id: UUID,
    val leadId: UUID,
    val source: String,
    val externalId: String,
    val title: String,
    val subtitle: String,
    val url: String,
    val price: BigDecimal?,
    val status: String,
    val startsOn: LocalDate?,
    val endsOn: LocalDate?,
    // Source details, e.g. the room type and guests of a PMS room.
    val data: Map<String, String> = emptyMap(),
)

/** Types a custom lead field can have: the form field types of the app ([uiType]). */
enum class CrmFieldType(val id: String, val label: String) {
    Text("text", msg("Texto")),
    Textarea("textarea", msg("Texto largo")),
    Number("number", msg("Numero")),
    Email("email", msg("Correo")),
    Phone("phone", msg("Telefono")),
    Url("url", msg("Enlace")),
    Date("date", msg("Fecha")),
    Boolean("boolean", msg("Si / No")),
    Dropdown("dropdown", msg("Lista desplegable")),
    Files("files", msg("Archivos y carpetas")),
    // Not a value: a button of the lead detail that sends a template or runs manual automations (see CrmButtons).
    Button("button", msg("Boton"));

    val uiType get() = id

    companion object {
        fun byId(id: String) = entries.firstOrNull { it.id == id }
        fun byLabel(label: String) = entries.firstOrNull { it.label == label }
    }
}

data class CrmField(
    val id: UUID,
    val key: String,
    val label: String,
    val type: CrmFieldType,
    val options: List<String> = emptyList(),
    val multiple: kotlin.Boolean = false,
    val required: kotlin.Boolean = false,
    val position: Int = 0,
    // Section of the lead form the field shows in (crm_field_sections). Every field has one (V029); null only in a field that is not stored yet.
    val sectionId: UUID? = null,
    // Button fields: {"template": "<id>"} or {"automations": ["<id>", ...]}; {} for the rest.
    val config: JsonObject = JsonObject(emptyMap()),
) {
    // [label] and [options] are in Spanish, the base language of the app. What a person wrote or corrected in another
    // language is here, by language code (V028): "en" -> "Check-in"; for the options, by base option. They are read by the CRM when it loads the
    // fields; they are not part of the constructor so that the signatures extensions were compiled against do not change.
    var labelTranslations: Map<String, String> = emptyMap()
        internal set
    var optionTranslations: Map<String, Map<String, String>> = emptyMap()
        internal set

    // What may go to the external translator (V028): only the label and the options that the staff wrote in the field editor. What an import,
    // an extension or an agent created (a column heading, the values of the rows: names of customers) is NEVER sent. Not in the constructor either.
    var labelTranslatable: kotlin.Boolean = false
        internal set
    var translatableOptions: Set<String> = emptySet()
        internal set
}

// baseLanguage: language the text is written in; translate: translate it to the guest's language when sending (see CrmTemplateMailer).
data class CrmTemplate(val id: UUID, val name: String, val subject: String, val body: String, val baseLanguage: String = "es", val translate: Boolean = false)

// A rendered email: subject, HTML and the plain-text alternative.
data class CrmEmail(val subject: String, val html: String, val text: String)

/** A rendered template mail with the language it goes in and, when the translation failed, the note that says so (see CrmTemplateMailer). */
data class RenderedMail(val subject: String, val html: String, val text: String, val language: String, val translated: Boolean, val note: String?) {
    fun toEmail() = CrmEmail(subject, html, text)
}

/**
 * A contact or message arriving from a channel (form, email, WhatsApp, Messenger, Instagram,
 * a listing portal, import). [identity] is the id the channel uses for the person (PSID, IGSID...);
 * email and phone are identities of their own.
 */
data class CrmInbound(
    val channel: String,
    val name: String,
    val email: String = "",
    val phone: String = "",
    val identity: String? = null,
    val message: String = "",
    val subject: String = "",
    // Id of the message in the channel, so a retried delivery is not stored twice.
    val messageId: String? = null,
    // Origin shown on the lead, e.g. "WhatsApp" or "Formulario - Casa Las Colinas".
    val source: String = "",
    val interestName: String? = null,
    val suggestedOwnerUserId: UUID? = null,
    val language: String = "",
    val details: String = "",
    val sentAt: Instant? = null,
)

sealed interface CrmIntakeResult {
    data class Created(val leadId: UUID) : CrmIntakeResult
    data class Updated(val leadId: UUID) : CrmIntakeResult
    data object Duplicate : CrmIntakeResult
    data class Blocked(val reason: String) : CrmIntakeResult
    data class Ignored(val reason: String) : CrmIntakeResult
}

/**
 * Archive after check-out, per company. [timeZone] is an IANA zone; empty uses the server's, like
 * the daily digest (the project has no time zone per company).
 */
data class CrmExitAutomation(
    val enabled: Boolean = false,
    val hour: Int = CrmExit.DefaultHour,
    val timeZone: String = "",
    val stageIds: Set<UUID> = emptySet(),
)

data class CrmReservationResult(val reservationId: String, val status: String, val total: BigDecimal?, val unassigned: Int)

data class CrmReservation(
    val id: UUID,
    val leadId: UUID,
    val reservationId: String,
    val status: String,
    val startDate: LocalDate,
    val endDate: LocalDate,
    val total: BigDecimal?,
    val rooms: String,
    val guestEmail: String,
    val welcomeSent: Boolean,
)
