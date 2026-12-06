package com.ideasdeveloper.bms.modules.crm.screens

import com.ideasdeveloper.bms.modules.crm.fields.CrmFieldTexts

import com.ideasdeveloper.bms.modules.crm.CrmScreens.Context
import com.ideasdeveloper.bms.modules.crm.CrmScreens.CustomerSuggestRoute
import com.ideasdeveloper.bms.modules.crm.CrmScreens.Delete
import com.ideasdeveloper.bms.modules.crm.CrmScreens.FilesRoute
import com.ideasdeveloper.bms.modules.crm.CrmScreens.Manage
import com.ideasdeveloper.bms.modules.crm.CrmScreens.MentionSuggestRoute
import com.ideasdeveloper.bms.modules.crm.CrmScreens.OwnersBeforeKey
import com.ideasdeveloper.bms.modules.crm.CrmScreens.Settings
import com.ideasdeveloper.bms.modules.crm.CrmScreens.UiRoute
import com.ideasdeveloper.bms.modules.crm.CrmScreens.leadValues
import com.ideasdeveloper.bms.modules.crm.CrmScreens.restoreRequest
import com.ideasdeveloper.bms.modules.crm.texts.CrmTextSpecs
import com.ideasdeveloper.bms.server.i18n.TextOriginal
import com.ideasdeveloper.bms.server.texts.RecordTextHelp
import com.ideasdeveloper.bms.server.texts.RecordTextShown
import com.ideasdeveloper.bms.server.texts.ShownField
import com.ideasdeveloper.bms.server.texts.ThreadShown
import com.ideasdeveloper.bms.server.texts.ShownKind
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiButton
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiField
import com.ideasdeveloper.bms.ui.UiFieldCondition
import com.ideasdeveloper.bms.ui.UiFieldValues
import com.ideasdeveloper.bms.ui.UiAutosave
import com.ideasdeveloper.bms.ui.UiAutosaveFallback
import com.ideasdeveloper.bms.ui.UiAutosaveMode
import com.ideasdeveloper.bms.server.ui.unlessObserving
import com.ideasdeveloper.bms.modules.crm.leads.CrmLeadAutosave
import com.ideasdeveloper.bms.modules.crm.people.CrmGenericEmail
import com.ideasdeveloper.bms.ui.UiFiles
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiOpenModule
import com.ideasdeveloper.bms.ui.UiRequest
import com.ideasdeveloper.bms.ui.UiRow
import com.ideasdeveloper.bms.ui.UiStatus
import com.ideasdeveloper.bms.ui.UiSuggest
import com.ideasdeveloper.bms.ui.UiText
import com.ideasdeveloper.bms.ui.UiTextStyle
import com.ideasdeveloper.bms.ui.UiTimeline
import com.ideasdeveloper.bms.ui.UiTimelineEntry
import com.ideasdeveloper.bms.ui.UiTone
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.CrmActivity
import com.ideasdeveloper.bms.modules.crm.screens.CrmAdminScreens
import com.ideasdeveloper.bms.modules.crm.CrmAttachments
import com.ideasdeveloper.bms.modules.crm.screens.CrmButtons
import com.ideasdeveloper.bms.modules.crm.CrmModuleExtensions
import com.ideasdeveloper.bms.modules.crm.providers.CrmProviderGuard
import com.ideasdeveloper.bms.server.i18n.localizedFor
import com.ideasdeveloper.bms.modules.crm.customers.CrmCustomerEvents
import com.ideasdeveloper.bms.modules.crm.api.CrmField
import com.ideasdeveloper.bms.modules.crm.CrmFieldSections
import com.ideasdeveloper.bms.modules.crm.api.CrmFieldType
import com.ideasdeveloper.bms.modules.crm.CrmFields
import com.ideasdeveloper.bms.modules.crm.CrmForms
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.CrmMentions
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.modules.crm.CrmScreenProviders
import com.ideasdeveloper.bms.modules.crm.api.CrmUser

/** Lo que antes eran miembros privados de [CrmScreens]: se movio sin cambiar su comportamiento (CRM_EXTENSION_API.md C1.4). */
internal object CrmLeadDetailScreens {
    private val timeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    private fun leadFields(
        context: Context,
        readOnly: Boolean,
        currentInterest: UUID?,
        // Assigned users without access to the CRM: listed as "(sin acceso)" so they can be unchecked, never offered to others.
        legacyOwners: List<CrmUser> = emptyList(),
        suggestCustomers: Boolean = false,
        showCustomerCode: Boolean = false,
        // The manual new-lead form: the email is required unless "usar uno generico" is checked.
        creating: Boolean = false,
        // The lead's email is a generic one ("correo por verificar"): no email is sent to it.
        genericEmail: Boolean = false,
        // Estado y original del texto libre ya traducido al espanol, por campo ("message", "details"); vacio en un alta.
        texts: Map<String, TextOriginal> = emptyMap(),
        // Lo que ve el lector de cada campo de texto libre: el original del cliente, su traduccion o el español guardado; vacio en un alta.
        shown: Map<String, ShownField> = emptyMap(),
    ): List<UiField> {
        val suggest = UiSuggest(CustomerSuggestRoute).takeIf { suggestCustomers }
        val customer = systemTitle(context, CrmFieldSections.Customer)
        val followup = systemTitle(context, CrmFieldSections.Followup)
        val message = systemTitle(context, CrmFieldSections.Message)
        // The built-in fields of each built-in section.
        val builtIn: Map<String, List<UiField>> = mapOf(
            CrmFieldSections.Customer to buildList {
                add(UiField("name", tr("Nombre"), required = true, readOnly = readOnly, section = customer, suggest = suggest))
                add(
                    UiField(
                        "email", tr("Correo"), type = "email", readOnly = readOnly, section = customer, suggest = suggest?.copy(minLength = 3),
                        required = creating,
                        visibleWhen = if (creating) UiFieldCondition("genericEmail", listOf("", "false")) else null,
                        help = when {
                            genericEmail -> tr("Correo por verificar: no se le envian correos.")
                            suggestCustomers -> tr("Si ya hay un cliente con este correo o telefono, el lead se le asigna.")
                            else -> ""
                        },
                    ),
                )
                if (creating) {
                    add(
                        UiField(
                            "genericEmail", tr("No tengo el correo: usar uno generico (queda «correo por verificar»)"), type = "boolean", section = customer,
                            visibleWhen = UiFieldCondition("email", listOf("")),
                        ),
                    )
                }
                add(UiField("phone", tr("Telefono"), type = "phone", readOnly = readOnly, section = customer, suggest = suggest?.copy(minLength = 3)))
                if (showCustomerCode) add(UiField("customerCode", tr("Codigo del cliente"), readOnly = true, section = customer))
                add(UiField("language", tr("Idioma"), readOnly = readOnly, section = customer))
            },
            CrmFieldSections.Followup to buildList {
                add(UiField("stage", tr("Etapa"), type = "dropdown", required = true, readOnly = readOnly, options = context.stages.map { it.name }, optionLabels = context.optionLabels(context.stages.map { it.name }), section = followup))
                if (context.interestsEnabled) {
                    val usable = context.usableInterests.map { it.name }
                    val current = currentInterest?.let { context.names.interest(it) }
                    val options = listOfNotNull(CrmForms.NoInterest.takeIf { context.scope.seesAll || context.scope.reception || currentInterest == null }) +
                        (usable + listOfNotNull(current)).distinct()
                    add(UiField("interest", tr("Interes"), type = "dropdown", readOnly = readOnly, options = options, section = followup))
                }
                add(
                    UiField(
                        "owner", tr("Asignado"), type = "dropdown", multiple = true, readOnly = readOnly || !context.canAssign,
                        options = (context.users + legacyOwners).map { it.name }, section = followup,
                        help = tr("Pueden ser varias personas; todas ven el lead y reciben sus seguimientos."),
                    ),
                )
                add(UiField("followUpOn", tr("Proximo seguimiento"), type = "date", readOnly = readOnly, section = followup))
                add(UiField("source", tr("Origen"), readOnly = readOnly, placeholder = tr("Sitio web, WhatsApp, referido..."), section = followup))
                add(UiField("estimatedValue", tr("Valor estimado"), type = "number", readOnly = readOnly, section = followup))
            },
            CrmFieldSections.Message to messageFields(readOnly, message, texts, shown),
            CrmFieldSections.Documents to listOf(
                UiField(
                    CrmFields.Documents, tr(CrmFields.DocumentsLabel), type = "files", readOnly = readOnly, files = Files, section = systemTitle(context, CrmFieldSections.Documents),
                    help = tr("Adjunta documentos o carpetas completas. Se guardan al guardar el lead."),
                ),
            ),
        )
        // Walk the sections in order: the built-in fields of a built-in section first, then the custom fields placed in it. Every field is in a
        // section; one whose section is gone (V029 prevents it) shows in the data of the lead.
        val sections = CrmFieldSections.sorted(context.sections)
        val home = CrmFieldSections.home(context.sections)
        val placed = sections.map { it.id }.toSet()
        return buildList {
            sections.forEach { section ->
                section.systemKey?.let { builtIn[it] }?.let { addAll(it) }
                context.fields.filter { (it.sectionId == section.id || section.id == home.id && it.sectionId !in placed) && it.type != CrmFieldType.Button }
                    .sortedWith(compareBy({ it.position }, { it.label.lowercase() }))
                    .forEach { field ->
                        val where = context.fieldTexts.section(section)
                        if (field.type == CrmFieldType.Textarea) {
                            // Free text: the reader sees what RecordTexts.shown says, with the saved Spanish or the original below (like the message).
                            val label = context.fieldTexts.label(field)
                            add(customField(context, field, readOnly, where, RecordTextHelp.helpFor(texts[field.key], shown[field.key])))
                            addAll(textBelow(field.key, tr("{0} (guardado en espanol)", label), tr("{0} (original)", label), where, texts, shown))
                        } else {
                            add(customField(context, field, readOnly, where))
                        }
                    }
            }
        }
    }
    // The message and the details: what the reader sees (the saved Spanish, the original of the client or its translation, RecordTexts.shown) with, below,
    // the read-only fields that say the rest (the saved Spanish, or the original of a text shown translated).
    private fun messageFields(readOnly: Boolean, section: String, texts: Map<String, TextOriginal>, shown: Map<String, ShownField>): List<UiField> =
        listOf(UiField("message", tr("Mensaje del lead"), type = "textarea", readOnly = readOnly, help = RecordTextHelp.helpFor(texts["message"], shown["message"]), section = section)) +
            textBelow("message", tr("Mensaje guardado (espanol)"), tr("Mensaje original"), section, texts, shown) +
            UiField(
                "details", tr("Detalles"), type = "textarea", readOnly = readOnly, section = section,
                help = RecordTextHelp.helpFor(
                    texts["details"], shown["details"],
                    tr("Cotizacion, personas y lo propio de esta oportunidad. Gustos y preferencias que valen siempre van en Notas del cliente."),
                ),
            ) +
            textBelow("details", tr("Detalles guardados (espanol)"), tr("Detalles originales"), section, texts, shown)
    // The read-only fields under a free text: the saved Spanish (when the field shows the original or its translation) and the original (when there is one to show).
    private fun textBelow(field: String, savedLabel: String, originalLabel: String, section: String, texts: Map<String, TextOriginal>, shown: Map<String, ShownField>): List<UiField> {
        val kind = shown[field]?.kind ?: ShownKind.Stored
        val original = RecordTextHelp.originalField(RecordTextHelp.originalKey(field), originalLabel, texts[field], section)
        // Pending shows the saved text as it is: the original (if there is one) is below, like for a stored one.
        return if (kind == ShownKind.Stored || kind == ShownKind.Pending) listOfNotNull(original)
        else listOfNotNull(RecordTextHelp.savedField(RecordTextHelp.savedKey(field), savedLabel, section), original.takeIf { kind == ShownKind.Translated })
    }
    // Valores de los campos de lectura de los textos libres: lo que ve el lector y, debajo, el español guardado o el original (solo los que se muestran).
    private fun textValues(lead: CrmLead, fields: List<String>, texts: Map<String, TextOriginal>, shown: Map<String, ShownField>): Map<String, String> = buildMap {
        fields.forEach { field ->
            val view = shown[field]
            if (view != null && (view.kind == ShownKind.Original || view.kind == ShownKind.Translated)) {
                put(field, view.text)
                put(RecordTextHelp.savedKey(field), CrmTextSpecs.stored(lead, field))
            }
            if (view == null || view.kind != ShownKind.Original) RecordTextHelp.originalValue(texts[field])?.let { put(RecordTextHelp.originalKey(field), it) }
        }
    }
    // Title of a built-in section as the viewer reads it (the catalog, unless the company translated it).
    private fun systemTitle(context: Context, key: String): String =
        context.fieldTexts.section(CrmFieldSections.sorted(context.sections).first { it.systemKey == key })
    // Sections of the lead form that start open: the ones used every time, and the custom fields when one is required.
    private fun openLeadSections(context: Context): List<String> =
        listOf(CrmFieldSections.Customer, CrmFieldSections.Followup).map { systemTitle(context, it) } +
            context.fields.filter { it.required }.map { context.fieldTexts.sectionOf(it) }.distinct()
    private val Files = UiFiles(upload = FilesRoute, download = FilesRoute, maxFileBytes = CrmAttachments.MaxFileBytes)
    // The name, the options and the section are what the viewer reads (see [CrmFieldTexts.Viewer]); the options keep their own labels so the
    // dictionary of the interface never touches the ones of the company.
    internal fun customField(context: Context, field: CrmField, readOnly: Boolean, section: String, help: String = "") = UiField(
        field.key,
        context.fieldTexts.label(field),
        type = field.type.uiType,
        required = field.required,
        readOnly = readOnly,
        help = help,
        options = field.options,
        optionLabels = context.fieldTexts.optionLabels(field),
        section = section,
        multiple = field.multiple,
        files = Files.takeIf { field.type == CrmFieldType.Files },
    )
    // Files of the lead for its files fields; fields without files get "".
    internal fun fileValues(context: Context, lead: CrmLead): Map<String, String> {
        val stored = CrmAttachments.forLead(context.tenant, lead.id)
        val keys = listOf(CrmFields.Documents) + context.fields.filter { it.type == CrmFieldType.Files }.map { it.key }
        return keys.associateWith { UiFieldValues.files(stored[it].orEmpty()) }
    }
    internal fun newLead(context: Context, submitted: Map<String, String>?): List<UiNode> {
        if (context.stages.isEmpty()) return listOf(UiText(tr("Crea al menos una etapa en Configuracion."), tone = UiTone.Warning))
        val defaults = mapOf(
            "stage" to context.stages.first().name,
            "interest" to if (context.interestsEnabled && !context.scope.seesAll && !context.scope.reception) context.usableInterests.firstOrNull()?.name.orEmpty() else CrmForms.NoInterest,
            "owner" to UiFieldValues.options(listOfNotNull(context.scope.userId?.let { id -> context.users.firstOrNull { it.id == id }?.name })),
            // Every custom field is sent even if left untouched, so required ones are checked.
        ) + context.fields.filter { it.type != CrmFieldType.Button }.associate { it.key to "" } + (CrmFields.Documents to "")
        return listOf(
            UiText(tr("El correo es obligatorio; si no lo tienes, usa uno generico. Mientras escribes se sugieren los clientes existentes; si ya hay uno con ese correo o telefono, el lead se le asigna en lugar de crear otro. El lead se crea solo al completar los datos requeridos.")),
            UiCard(
                listOf(
                    UiForm(
                        "lead", leadFields(context, readOnly = false, currentInterest = null, suggestCustomers = true, creating = true), defaults + submitted.orEmpty(),
                        submit = UiButton(tr("Crear lead"), UiRequest(UiRoute + "/new", params = mapOf("op" to "create"), formId = "lead")),
                        autosave = UiAutosave(
                            save = UiRequest(UiRoute + "/new", params = mapOf("op" to "create"), formId = "lead"),
                            mode = UiAutosaveMode.Create,
                            fallbacks = listOf(UiAutosaveFallback("email", tr("Usar correo generico"), mapOf("genericEmail" to "true"))),
                        ).unlessObserving(),
                        collapsibleSections = true,
                        openSections = openLeadSections(context),
                    ),
                ),
            ),
        )
    }
    internal fun leadDetail(context: Context, lead: CrmLead, submitted: Map<String, String>?): List<UiNode> {
        val stage = context.stage(lead.stageId)
        // Through a mention only (not in the user's scope) the lead is read-only: notes are the one thing they can add.
        val access = context.readAccess(lead)
        val canEdit = context.permissions.has(Manage) && access.canWrite
        val canNote = CrmMentions.canAddNote(access, context.permissions.has(Manage))
        val id = mapOf("id" to lead.id.toString())
        val header = UiRow(
            listOfNotNull(
                UiText(lead.name, UiTextStyle.Title),
                stage?.let { UiStatus(context.stageLabel(it.name), it.tone.id) },
                lead.archivedAt?.let { UiStatus(tr("Archivado"), UiTone.Neutral) },
                UiText(tr("Creado {0}", lead.createdAt.atZone(ZoneId.systemDefault()).toLocalDate()), UiTextStyle.Caption),
            ),
        )
        val actions = UiRow(
            listOfNotNull(
                // An archived lead does not move: it comes back first, to the stage it had.
                UiButton(tr("Restaurar"), restoreRequest(lead, null)).takeIf { lead.archivedAt != null && canEdit },
                UiButton(tr("Volver a Leads"), UiNavigate("leads"), style = "secondary"),
                UiButton(
                    tr("Eliminar lead"), UiRequest(UiRoute + "/lead", params = id + ("op" to "delete"), confirm = tr("Se elimina el lead y su actividad; el cliente queda en Clientes. Continuar?")),
                    style = "danger",
                ).takeIf { context.permissions.has(Delete) && access.canWrite },
            ),
        )
        val legacyOwners = CrmRepository.legacyUsers(context.tenant, context.users, lead.ownerUserIds)
        // Opening the lead queues what was never evaluated (a lead of before, an imported one) and says so in the help of the field; the reader sees the
        // original of the client in their language, else the saved Spanish translated to it from the cache of the lead (Core, masked).
        val view = CrmTextSpecs.view(context.tenant, context.permissions.companyCode, lead, context.fields, opening = true)
        val texts = view.entries
        val shown = view.shown
        val shownParams = RecordTextShown.params(shown)
        val form = UiCard(
            listOf(
                UiForm(
                    "lead",
                    leadFields(context, readOnly = !canEdit, currentInterest = lead.interestId, legacyOwners = legacyOwners, showCustomerCode = context.scope.seesAll, genericEmail = CrmGenericEmail.isGeneric(lead.email), texts = texts, shown = shown),
                    // The customer code (WiFi portal credential) is only for who sees every lead.
                    (leadValues(context, lead, legacyOwners) + textValues(lead, CrmTextSpecs.Fields + CrmTextSpecs.textareaKeys(context.fields), texts, shown)).let { if (context.scope.seesAll) it else it - "customerCode" } + submitted.orEmpty() +
                        (if (context.scope.seesAll) mapOf("customerCode" to lead.customerCode) else emptyMap()),
                    // owners0: the assigned users the form was drawn with; saving applies only the difference to them.
                    submit = if (canEdit) UiButton(tr("Guardar cambios"), UiRequest(UiRoute + "/lead", params = id + ("op" to "save") + (OwnersBeforeKey to lead.ownerUserIds.joinToString(",")) + shownParams, formId = "lead")) else null,
                    collapsibleSections = true,
                    openSections = openLeadSections(context),
                    autosave = if (canEdit) CrmLeadAutosave.config(lead, created = false, shownParams).unlessObserving() else null,
                ),
            ),
            title = tr("Datos del lead"),
        )
        // "Mencionar a" next to the note; the text also recognizes @Nombre and @correo, and the app suggests users while "@" is typed.
        val mentionOptions = context.mentionable.filter { it.id != context.scope.userId }.map { it.name }
        val note = UiCard(
            listOf(
                UiForm(
                    "note",
                    listOfNotNull(
                        UiField(
                            "note", tr("Nota del lead"), type = "textarea", required = true, placeholder = tr("Llamada, respuesta enviada, acuerdos... Escribe @ para mencionar a alguien."),
                            // The lead goes in the route: the app only adds q and field (and the form values).
                            suggest = UiSuggest(MentionSuggestRoute + "?lead=" + lead.id, minLength = 0, trigger = "@"),
                        ),
                        UiField(
                            "mentions", tr("Mencionar a"), type = "dropdown", multiple = true, options = mentionOptions,
                            help = tr("Pueden leer este lead y responder con notas, aunque no sea suyo. Reciben un aviso."),
                        ).takeIf { mentionOptions.isNotEmpty() },
                    ),
                    submit = UiButton(tr("Agregar nota"), UiRequest(UiRoute + "/lead", params = id + ("op" to "note"), formId = "note")),
                ),
            ),
            title = tr("Notas del lead"),
        )
        val mentions = mentionsCard(context, lead, id, CrmMentions.canRevoke(access, context.permissions.has(Manage)))
        // Tastes and preferences of the customer (Clientes), so whoever attends the lead does not ask them again.
        // Through a mention only the notes and the conversation show: no customer notes, items, reservations or suggestions.
        val customerNotes = CrmCustomerEvents.access?.takeIf { access.canWrite }?.customerNotes(context.tenant, lead.customerId)?.let { notes ->
            UiCard(
                listOf(
                    UiTimeline(
                        notes.map { note ->
                            UiTimelineEntry(
                                note.body,
                                caption = listOf(note.author, note.companyName, note.at.atZone(ZoneId.systemDefault()).toLocalDate().toString())
                                    .filter { it.isNotBlank() }.joinToString(" - "),
                            )
                        },
                        emptyText = tr("Sin notas del cliente. Anota en su ficha sus gustos y preferencias para no preguntarlos en cada lead."),
                    ),
                ),
                title = tr("Notas del cliente"),
                actions = listOf(UiButton(tr("Abrir ficha"), UiOpenModule("clientes", "customer", mapOf("id" to lead.customerId.toString())), style = "secondary")),
            )
        }
        val noteMentions = CrmMentions.byNote(context.tenant, lead.id)
        val activities = CrmRepository.activity(context.tenant, lead.id, 100)
        // Every note (the staff's and the imported ones) goes through the common mechanism of texts: what was never evaluated is queued with one statement and the
        // reader sees the original in their language or the saved Spanish; the cache is read in one batch, the provider is never called here.
        val notes = activities.filter { it.kind == "note" && it.id != null }
        val thread = CrmTextSpecs.thread(context.permissions.companyCode, context.tenant, CrmTextSpecs.Note, notes.associate { it.id!! to it.body }, notes.associate { it.id!! to it.entries })
        val timeline = UiCard(
            listOf(
                UiTimeline(
                    activities.map { activity ->
                        val mentioned = activity.id?.let { noteMentions[it] }.orEmpty().map { user -> CrmRepository.displayNames(context.tenant, context.names, listOf(user)) }
                        entry(activity, mentioned, thread)
                    },
                ),
            ),
            title = tr("Actividad"),
        )
        val review = lead.reviewReason.takeIf { it.isNotEmpty() && access.canWrite }?.let { reason ->
            UiCard(
                listOf(UiText(reason, tone = UiTone.Danger)),
                title = tr("Por revisar"),
                actions = listOfNotNull(UiButton(tr("Marcar revisado"), UiRequest(UiRoute + "/lead", params = id + ("op" to "reviewed")), style = "secondary").takeIf { canEdit }),
            )
        }
        val suggestion = lead.suggestedOwnerUserId?.takeIf { access.canWrite }?.let { suggested ->
            UiCard(
                listOf(UiText(tr("El origen del lead sugiere asignar a {0}. Al aprobar se anade a los asignados.", context.names.user(suggested)))),
                title = tr("Asignado sugerido"),
                actions = if (context.canAssign && access.canWrite) listOf(
                    UiButton(tr("Aprobar"), UiRequest(UiRoute + "/lead", params = id + ("op" to "approve"))),
                    UiButton(tr("Descartar"), UiRequest(UiRoute + "/lead", params = id + ("op" to "discard")), style = "secondary"),
                ) else emptyList(),
            )
        }
        val conversation = CrmAdminScreens.conversation(context, lead, canEdit, submitted)
        val items = leadBlock("items", context, lead, canEdit).takeIf { access.canWrite }
        val reservation = leadBlock("reservation", context, lead, canEdit).takeIf { access.canWrite }
        val buttons = buttonsCard(context, lead, canEdit)
        return listOfNotNull(header, actions, review, suggestion, customerNotes, form, buttons, items, reservation, conversation, mentions, note.takeIf { canNote }, timeline) +
            (if (access.canWrite) CrmScreenProviders.leadPanels(context, lead) else emptyList())
    }
    /** The block the extension that owns [slot] puts in the lead card ("items", "reservation"); none when nobody owns it or the provider fails. */
    private fun leadBlock(slot: String, context: Context, lead: CrmLead, canEdit: Boolean): UiNode? =
        CrmModuleExtensions.leadProviders().firstOrNull { CrmProviderGuard.call(it.extensionId, "leadBlockSlot", null) { it.leadBlockSlot } == slot }?.let { provider ->
            CrmProviderGuard.call(provider.extensionId, "leadBlock", null) { provider.leadBlock(context, lead, canEdit)?.let { localizedFor(provider, it) } }
        }

    /**
     * The button fields of the lead, grouped by the section they were placed in (the form has no buttons: they act, they hold no value).
     * Pressing one asks for confirmation and runs its template or manual automations; only who can edit the lead sees them.
     */
    private fun buttonsCard(context: Context, lead: CrmLead, canEdit: Boolean): UiNode? {
        if (!canEdit) return null
        val buttons = context.fields.filter { it.type == CrmFieldType.Button && !CrmButtons.read(it.config).isEmpty }
        if (buttons.isEmpty()) return null
        val ordered = CrmFieldSections.ordered(buttons, context.sections)
        val children = mutableListOf<UiNode>()
        ordered.groupBy { CrmFieldSections.of(it, context.sections).id }.forEach { (_, group) ->
            children += UiText(context.fieldTexts.sectionOf(group.first()), UiTextStyle.Caption)
            children += UiRow(
                group.map { field ->
                    UiButton(
                        context.fieldTexts.label(field),
                        UiRequest(UiRoute + "/lead", params = mapOf("id" to lead.id.toString(), "op" to "button", "field" to field.key), confirm = CrmButtons.confirmText(field, context.fieldTexts.label(field))),
                        style = "secondary",
                    )
                },
            )
        }
        return UiCard(children, title = tr("Acciones"))
    }
    /**
     * "Mencionados": who can read this lead because a note mentioned them, with "Quitar acceso" for whoever manages
     * the lead ([canRevoke]). Null when nobody is mentioned.
     */
    private fun mentionsCard(context: Context, lead: CrmLead, id: Map<String, String>, canRevoke: Boolean): UiNode? {
        val active = CrmMentions.active(context.tenant, lead.id)
        if (active.isEmpty()) return null
        return UiCard(
            listOf<UiNode>(
                UiText(tr("Pueden leer este lead y responder con notas mientras este abierto. No pueden moverlo, editarlo ni asignarlo."), UiTextStyle.Caption),
            ) + active.map { mention ->
                UiRow(
                    listOfNotNull(
                        UiText(CrmRepository.displayNames(context.tenant, context.names, listOf(mention.userId))),
                        UiText(listOf(mention.byName.takeIf { it.isNotBlank() }?.let { tr("por {0}", it) }.orEmpty(), time(mention.at)).filter { it.isNotBlank() }.joinToString(" - "), UiTextStyle.Caption),
                        UiButton(
                            tr("Quitar acceso"), UiRequest(UiRoute + "/lead", params = id + ("op" to "unmention") + ("user" to mention.userId.toString()), confirm = tr("Deja de poder leer este lead, salvo que lo mencionen de nuevo. Continuar?")),
                            style = "secondary",
                        ).takeIf { canRevoke },
                    ),
                )
            },
            title = tr("Mencionados ({0})", active.size),
        )
    }
    // [mentioned]: names of the users the note mentions; the entry is highlighted (the app has no inline styles) and says who.
    private fun entry(activity: CrmActivity, mentioned: List<String> = emptyList(), thread: ThreadShown? = null): UiTimelineEntry {
        val (title, tone) = when (activity.kind) {
            "created" -> tr("Lead creado") to UiTone.Info
            "note" -> if (mentioned.isEmpty()) tr("Nota del lead") to UiTone.Neutral else tr("Nota del lead - menciona a {0}", CrmMentions.label(mentioned)) to UiTone.Info
            "stage" -> tr("Cambio de etapa") to UiTone.Success
            "owner" -> tr("Asignados") to UiTone.Warning
            "interest" -> tr("Interes") to UiTone.Info
            "files" -> tr("Archivos") to UiTone.Info
            else -> tr("Actualizado") to UiTone.Neutral
        }
        val body = if (activity.kind == "stage" && activity.fromStage != null && activity.toStage != null) "${activity.fromStage} -> ${activity.toStage}"
        else if (activity.kind == "note") activity.id?.let { thread?.texts?.get(it) } ?: activity.body else activity.body
        val caption = listOf("${activity.author} - ${time(activity.createdAt)}", if (activity.kind == "note") thread?.caption(activity.id).orEmpty() else "").filter { it.isNotEmpty() }.joinToString(" ")
        return UiTimelineEntry(title, body, caption, tone)
    }
    private fun time(instant: Instant) = timeFormat.format(instant.atZone(ZoneId.systemDefault()))

    // ---- Settings ----
}
