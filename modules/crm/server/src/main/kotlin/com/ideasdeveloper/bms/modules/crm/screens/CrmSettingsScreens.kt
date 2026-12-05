package com.ideasdeveloper.bms.modules.crm.screens

import com.ideasdeveloper.bms.modules.crm.CrmReservationNames
import com.ideasdeveloper.bms.modules.crm.CrmScreens.Context
import com.ideasdeveloper.bms.modules.crm.CrmScreens.StageTranslationPrefix
import com.ideasdeveloper.bms.modules.crm.CrmScreens.UiRoute
import com.ideasdeveloper.bms.server.i18n.I18n
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiButton
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiField
import com.ideasdeveloper.bms.ui.UiFieldCondition
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiRequest
import com.ideasdeveloper.bms.ui.UiRow
import com.ideasdeveloper.bms.ui.UiStatus
import com.ideasdeveloper.bms.ui.UiText
import com.ideasdeveloper.bms.ui.UiTone
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.screens.CrmAdminScreens
import com.ideasdeveloper.bms.modules.crm.automation.CrmAutomationStore
import com.ideasdeveloper.bms.modules.crm.screens.CrmButtons
import com.ideasdeveloper.bms.modules.crm.CrmFieldSections
import com.ideasdeveloper.bms.modules.crm.api.CrmFieldType
import com.ideasdeveloper.bms.modules.crm.CrmFields
import com.ideasdeveloper.bms.modules.crm.CrmMail
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.modules.crm.CrmStageColors
import com.ideasdeveloper.bms.modules.crm.CrmStay
import com.ideasdeveloper.bms.modules.crm.CrmTemplates
import com.ideasdeveloper.bms.modules.crm.mail.CrmTexts
import com.ideasdeveloper.bms.modules.crm.CrmTriggerType
import com.ideasdeveloper.bms.modules.crm.api.StageKind
import com.ideasdeveloper.bms.modules.crm.api.StageTone
/** Lo que antes eran miembros privados de [CrmScreens]: se movio sin cambiar su comportamiento (CRM_EXTENSION_API.md C1.4). */
internal object CrmSettingsScreens {
    private fun customFieldsCard(context: Context, params: Map<String, String>, submitted: Map<String, String>?): List<UiNode> {
        val templates = CrmMail.templates(context.tenant)
        val automations = CrmAutomationStore.all(context.tenant)
        val manual = automations.filter { it.trigger.type == CrmTriggerType.Manual }
        val editing = params["field"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }?.let { id -> context.fields.firstOrNull { it.id == id } }
        val editingSection = params["section"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }?.let { id -> context.sections.firstOrNull { it.id == id && !it.isSystem } }
        val mapped = CrmStay.effective(context.stay, context.fields)
        // The texts of the form are written in the language of who edits; the other languages of the company's form go in their own fields.
        val texts = context.fieldTexts
        val company = context.permissions.companyCode
        val language = I18n.language()
        val base = I18n.Source
        val otherLanguages = I18n.Languages.filter { it != language }
        val home = CrmFieldSections.home(context.sections)
        val rows = CrmFieldSections.ordered(context.fields, context.sections).map { field ->
            val detail = buildList {
                add(tr(field.type.label))
                add(texts.sectionOf(field))
                if (field.type == CrmFieldType.Dropdown) add(if (field.multiple) tr("varias opciones") else tr("una opcion"))
                if (field.type == CrmFieldType.Button) add(CrmButtons.describe(field.config, templates, automations))
                if (field.required) add(tr("obligatorio"))
                if (field.key == mapped.startKey) add(tr("ingreso de la estadia"))
                if (field.key == mapped.endKey) add(tr("salida de la estadia"))
            }.joinToString(", ")
            UiRow(
                listOfNotNull(
                    UiText(tr("{0}. {1} ({2})", field.position, texts.label(field), detail)),
                    UiButton(tr("Editar"), UiNavigate("settings", mapOf("field" to field.id.toString())), style = "secondary"),
                    UiButton(
                        tr("Eliminar"),
                        UiRequest(
                            UiRoute + "/settings", params = mapOf("op" to "fieldDelete", "id" to field.id.toString()),
                            confirm = if (CrmStay.isMapped(mapped, field.key)) {
                                tr("Se elimina el campo {0} y lo que tenga en todos los leads. Es una fecha de estadia: Cambiar el mapeo puede borrar las fechas de estadia que usan {1}, el hotspot y la salida automatica. Continuar?", texts.label(field), CrmReservationNames.system())
                            } else {
                                tr("Se elimina el campo {0} y lo que tenga en todos los leads. Continuar?", texts.label(field))
                            },
                        ),
                        style = "danger",
                    ),
                ),
            )
        }
        val section = if (editing == null) tr("Nuevo campo") else tr("Editar {0}", texts.label(editing))
        val dropdown = UiFieldCondition("type", listOf(CrmFieldType.Dropdown.label))
        val isButton = UiFieldCondition("type", listOf(CrmFieldType.Button.label))
        // The "Obligatorio" checkbox makes no sense in a button: shown for every other type.
        val notButton = UiFieldCondition("type", CrmFieldType.entries.filter { it != CrmFieldType.Button }.map { it.label })
        val formFields = listOf(
            UiField(
                "label", tr("Nombre"), required = true, section = section,
                help = if (language == base) "" else tr("Escribelo en tu idioma: se traduce solo al idioma base ({0}) si la empresa tiene un traductor configurado.", CrmTexts.languageName(base)),
            ),
        ) + otherLanguages.map { other ->
            UiField(
                CrmFields.labelKey(other),
                if (other == base) tr("Nombre en {0} (idioma base)", CrmTexts.languageName(other)) else tr("Nombre en {0} (opcional)", CrmTexts.languageName(other)),
                section = section,
                help = if (other == base) tr("Es el nombre que guardan los leads y las claves. Vacio: se traduce de lo que escribiste arriba.") else tr("Se muestra a quien usa la app en ese idioma. Vacio: se traduce solo, si la empresa tiene un traductor configurado."),
            )
        } + listOf(
            UiField(
                "type", tr("Tipo"), type = "dropdown", required = true, readOnly = editing != null, options = CrmFieldType.entries.map { it.label }, section = section,
                help = if (editing != null) tr("El tipo no cambia despues de crear el campo.") else "",
            ),
            UiField(
                "section", tr("Seccion de la ficha"), type = "dropdown", section = section,
                options = CrmFieldSections.sorted(context.sections).filter { s -> context.sections.any { it.id == s.id } }.map { it.name },
                optionLabels = CrmFieldSections.sorted(context.sections).filter { s -> context.sections.any { it.id == s.id } }.map { texts.section(it) },
                help = tr("Todo campo va en una seccion de la ficha. Si no eliges, va en {0}.", texts.section(home)),
            ),
            UiField(
                "options", tr("Opciones de la lista"), type = "textarea", required = true, section = section, visibleWhen = dropdown,
                help = tr("Una opcion por linea. Quitar una opcion no borra lo que ya tengan los leads, pero ya no se podra elegir."),
            ),
        ) + otherLanguages.map { other ->
            UiField(
                CrmFields.optionsKey(other),
                if (other == base) tr("Opciones en {0} (idioma base)", CrmTexts.languageName(other)) else tr("Opciones en {0} (opcional)", CrmTexts.languageName(other)),
                type = "textarea", section = section, visibleWhen = dropdown,
                help = tr("Una por linea, en el mismo orden que las de arriba; un renglon vacio deja esa opcion sin traduccion manual."),
            )
        } + listOf(
            UiField("multiple", tr("Permitir elegir varias opciones"), type = "boolean", section = section, visibleWhen = dropdown),
            UiField(
                "buttonAction", tr("Que hace el boton"), type = "dropdown", options = listOf(CrmButtons.ActionTemplate, CrmButtons.ActionAutomations), section = section, visibleWhen = isButton,
                help = tr("El boton aparece en la ficha del lead (no en el formulario), pide confirmacion y muestra el resultado."),
            ),
            UiField("buttonTemplate", tr("Plantilla"), type = "dropdown", options = templates.map { it.name }, section = section, visibleWhen = UiFieldCondition("buttonAction", listOf(CrmButtons.ActionTemplate))),
            UiField(
                "buttonAutomations", tr("Automatizaciones manuales"), type = "dropdown", multiple = true, options = manual.map { it.name }, section = section,
                visibleWhen = UiFieldCondition("buttonAction", listOf(CrmButtons.ActionAutomations)),
                help = tr("Se ejecutan en el orden elegido y se detienen en la primera que no termine. Se crean en Automatizaciones con el disparador Manual."),
            ),
            UiField("required", tr("Obligatorio"), type = "boolean", section = section, visibleWhen = notButton),
            UiField("position", tr("Posicion"), type = "number", help = tr("Orden dentro de su seccion en la ficha del lead."), section = section),
        )
        val values = editing?.let { field ->
            mapOf(
                "label" to texts.label(field), "type" to field.type.label, "options" to field.options.joinToString("\n") { texts.option(field, it) }, "section" to CrmFieldSections.title(field, context.sections),
                "multiple" to field.multiple.toString(), "required" to field.required.toString(), "position" to field.position.toString(),
            ) + otherLanguages.associate { other -> CrmFields.labelKey(other) to if (other == base) field.label else field.labelTranslations[other].orEmpty() } +
                otherLanguages.associate { other ->
                    CrmFields.optionsKey(other) to if (other == base) field.options.joinToString("\n") else field.options.map { field.optionTranslations[it]?.get(other).orEmpty() }.takeIf { lines -> lines.any { it.isNotBlank() } }?.joinToString("\n").orEmpty()
                } + CrmButtons.formValues(field.config, templates, manual)
        } ?: mapOf("type" to CrmFieldType.Text.label, "section" to home.name, "position" to ((context.fields.maxOfOrNull { it.position } ?: -1) + 1).toString())
        val saveParams = mapOf("op" to "fieldSave") + listOfNotNull(editing?.let { "id" to it.id.toString() })
        val fieldsCard = UiCard(
            listOf(UiText(tr("Campos propios de la empresa que aparecen en la ficha de cada lead, en la seccion que elijas (sin elegir: {0}). Las fechas de la estadia se eligen en Integraciones.", texts.section(home)))) +
                rows.ifEmpty { listOf(UiText(tr("Aun no hay campos personalizados."), tone = UiTone.Neutral)) } +
                listOfNotNull(UiButton(tr("Nuevo campo"), UiNavigate("settings"), style = "secondary").takeIf { editing != null }) +
                UiForm(
                    "customField", formFields,
                    values + submitted.orEmpty().filterKeys {
                        it in setOf("label", "type", "section", "options", "multiple", "required", "position", "buttonAction", "buttonTemplate", "buttonAutomations") ||
                            otherLanguages.any { other -> it == CrmFields.labelKey(other) || it == CrmFields.optionsKey(other) }
                    },
                    submit = UiButton(if (editing == null) tr("Agregar campo") else tr("Guardar campo"), UiRequest(UiRoute + "/settings", params = saveParams, formId = "customField")),
                    minFieldWidth = 220,
                ),
            title = tr("Campos personalizados"),
        )
        val ordered = CrmFieldSections.sorted(context.sections)
        val sectionRows = ordered.mapIndexed { index, item ->
            val move = { direction: String -> UiRequest(UiRoute + "/settings", params = mapOf("op" to "sectionMove", "id" to item.id.toString(), "dir" to direction)) }
            UiRow(
                listOfNotNull(
                    UiText(tr("{0}. {1}{2} ({3} campos propios)", index + 1, texts.section(item), if (item.isSystem) tr(" (fija)") else "", context.fields.count { CrmFieldSections.of(it, context.sections).id == item.id })),
                    // "Datos del cliente" is always first: it never moves and nothing goes before it.
                    UiButton(tr("Subir"), move("up"), style = "secondary").takeIf { index > 1 },
                    UiButton(tr("Bajar"), move("down"), style = "secondary").takeIf { index > 0 && index < ordered.lastIndex },
                    UiButton(tr("Renombrar"), UiNavigate("settings", mapOf("section" to item.id.toString())), style = "secondary").takeIf { !item.isSystem },
                    UiButton(
                        tr("Eliminar"),
                        UiRequest(
                            UiRoute + "/settings", params = mapOf("op" to "sectionDelete", "id" to item.id.toString()),
                            confirm = tr("Se elimina la seccion {0}; sus campos pasan a {1}, sin borrarlos. Continuar?", texts.section(item), texts.section(home)),
                        ),
                        style = "danger",
                    ).takeIf { !item.isSystem },
                ),
            )
        }
        val sectionTitle = if (editingSection == null) tr("Nueva seccion") else tr("Renombrar {0}", texts.section(editingSection))
        val sectionValues = editingSection?.let { item ->
            mapOf("sectionName" to texts.section(item)) +
                otherLanguages.associate { other -> CrmFieldSections.nameKey(other) to if (other == base) item.name else item.translations[other].orEmpty() }
        }.orEmpty()
        val sectionParams = mapOf("op" to "sectionSave") + listOfNotNull(editingSection?.let { "id" to it.id.toString() })
        val sectionsCard = UiCard(
            listOf(UiText(tr("La ficha del lead se arma con estas secciones, en este orden. Las fijas (Datos del cliente, Seguimiento, Mensaje y detalles, Documentos) no se borran ni se renombran; puedes poner campos propios en cualquiera de ellas o en las que crees. Datos del cliente siempre va primero. Los campos de una seccion que se elimina pasan a {0}.", texts.section(home)))) +
                sectionRows +
                listOfNotNull(UiButton(tr("Nueva seccion"), UiNavigate("settings"), style = "secondary").takeIf { editingSection != null }) +
                UiForm(
                    "fieldSection",
                    listOf(
                        UiField(
                            "sectionName", tr("Nombre"), required = true, section = sectionTitle,
                            help = if (language == base) "" else tr("Escribelo en tu idioma: se traduce solo al idioma base ({0}) si la empresa tiene un traductor configurado.", CrmTexts.languageName(base)),
                        ),
                    ) + otherLanguages.map { other ->
                        UiField(
                            CrmFieldSections.nameKey(other),
                            if (other == base) tr("Nombre en {0} (idioma base)", CrmTexts.languageName(other)) else tr("Nombre en {0} (opcional)", CrmTexts.languageName(other)),
                            section = sectionTitle,
                            help = if (other == base) tr("Es el nombre que guardan los campos. Vacio: se traduce de lo que escribiste arriba.") else tr("Se muestra a quien usa la app en ese idioma. Vacio: se traduce solo, si la empresa tiene un traductor configurado."),
                        )
                    },
                    sectionValues + submitted.orEmpty().filterKeys { it == "sectionName" || otherLanguages.any { other -> it == CrmFieldSections.nameKey(other) } },
                    submit = UiButton(if (editingSection == null) tr("Agregar seccion (al final)") else tr("Guardar nombre"), UiRequest(UiRoute + "/settings", params = sectionParams, formId = "fieldSection")),
                    minFieldWidth = 220,
                ),
            title = tr("Secciones de la ficha"),
        )
        return listOf(sectionsCard, fieldsCard)
    }
    internal fun settings(context: Context, params: Map<String, String>, submitted: Map<String, String>?): List<UiNode> {
        val editingStage = params["stage"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }?.let { context.stage(it) }
        val editingInterest = params["interest"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }?.let { id -> context.interests.firstOrNull { it.id == id } }
        val nodes = mutableListOf<UiNode>()

        nodes += UiCard(
            listOf(
                UiText(
                    tr("Activa los intereses si los leads se reparten por linea de negocio (surf, yoga, eventos...) o por tipo de propiedad. Cada usuario vera solo los leads de los intereses que le asignes; quien tenga \"Ver todos los leads\" ve todo y los leads sin interes esperan en Recepcion."),
                ),
                UiForm(
                    "interestsToggle",
                    listOf(UiField("enabled", tr("Clasificar leads por interes"), type = "boolean")),
                    mapOf("enabled" to context.interestsEnabled.toString()),
                    submit = UiButton(tr("Guardar"), UiRequest(UiRoute + "/settings", params = mapOf("op" to "interests"), formId = "interestsToggle"), style = "secondary"),
                ),
            ),
            title = tr("Intereses"),
        )

        if (context.interestsEnabled) {
            val rows = context.interests.map { interest ->
                UiRow(
                    listOf(
                        UiText(interest.name),
                        UiButton(tr("Renombrar"), UiNavigate("settings", mapOf("interest" to interest.id.toString())), style = "secondary"),
                        UiButton(
                            tr("Eliminar"),
                            UiRequest(UiRoute + "/settings", params = mapOf("op" to "interestDelete", "id" to interest.id.toString()), confirm = tr("Sus leads volveran a Recepcion. Continuar?")),
                            style = "danger",
                        ),
                    ),
                )
            }
            val interestParams = mapOf("op" to "interestSave") + listOfNotNull(editingInterest?.let { "id" to it.id.toString() })
            nodes += UiCard(
                rows.ifEmpty { listOf(UiText(tr("Aun no hay intereses."), tone = UiTone.Warning)) } + UiForm(
                    "interest",
                    listOf(UiField("name", if (editingInterest == null) tr("Nuevo interes") else tr("Nuevo nombre de {0}", editingInterest.name), required = true)),
                    mapOf("name" to (submitted?.get("name") ?: editingInterest?.name.orEmpty())),
                    submit = UiButton(if (editingInterest == null) tr("Agregar interes") else tr("Guardar nombre"), UiRequest(UiRoute + "/settings", params = interestParams, formId = "interest")),
                ),
                title = tr("Catalogo de intereses"),
            )

            if (context.interests.isNotEmpty()) {
                val assigned = CrmRepository.userInterests(context.tenant)
                val userForms = context.users.map { user ->
                    val formId = "user_${user.id}"
                    UiCard(
                        listOf(
                            UiForm(
                                formId,
                                context.interests.map { UiField(it.id.toString(), it.name, type = "boolean") },
                                context.interests.associate { it.id.toString() to (it.id in assigned[user.id].orEmpty()).toString() },
                                submit = UiButton(tr("Guardar"), UiRequest(UiRoute + "/settings", params = mapOf("op" to "userInterests", "user" to user.id.toString()), formId = formId), style = "secondary"),
                                minFieldWidth = 160,
                            ),
                        ),
                        title = user.name,
                    )
                }
                nodes += UiCard(
                    listOf(UiText(tr("Marca los intereses de cada usuario. Los usuarios con \"Ver todos los leads\" y el dueno de la empresa ven todo."))) +
                        userForms.ifEmpty { listOf(UiText(tr("Ningun usuario tiene permisos del CRM todavia."), tone = UiTone.Warning)) },
                    title = tr("Intereses por usuario"),
                    // One form per user: closed so the stages below stay at hand.
                    collapsible = true,
                    expanded = false,
                )
            }
        }

        nodes += customFieldsCard(context, params, submitted)
        nodes += CrmListColumns.card(context, submitted)
        nodes += CrmAdminScreens.digestCard(context)

        val stageRows = context.stages.map { stage ->
            UiRow(
                listOf(
                    UiStatus(tr("{0}. {1} ({2})", stage.position, stage.name, tr(stage.kind.label)), stage.tone.id),
                    UiButton(tr("Editar"), UiNavigate("settings", mapOf("stage" to stage.id.toString())), style = "secondary"),
                    UiButton(
                        tr("Eliminar"),
                        UiRequest(UiRoute + "/settings", params = mapOf("op" to "stageDelete", "id" to stage.id.toString()), confirm = tr("Eliminar la etapa {0}?", stage.name)),
                        style = "danger",
                    ),
                ),
            )
        }
        // The name of a stage is shown translated to who uses another language than the company's (I18N.md §8): the provider of the CRM
        // translates it unless a manual translation is written here, one per language.
        val translationLanguages = CrmTexts.otherLanguages(context.permissions.companyCode)
        val manualNames = editingStage?.let { stage -> translationLanguages.associateWith { CrmTexts.manual(context.tenant, listOf(stage.name), it)[stage.name].orEmpty() } }.orEmpty()
        val translationKeys = translationLanguages.map { "$StageTranslationPrefix$it" }
        val stageValues = editingStage?.let { mapOf("name" to it.name, "kind" to it.kind.label, "tone" to it.tone.label, "color" to CrmStageColors.label(it.color), "position" to it.position.toString()) + manualNames.mapKeys { "$StageTranslationPrefix${it.key}" } }
            ?: mapOf("kind" to StageKind.Open.label, "tone" to StageTone.Neutral.label, "color" to CrmStageColors.Automatic, "position" to ((context.stages.maxOfOrNull { it.position } ?: -1) + 1).toString())
        val stageParams = mapOf("op" to "stageSave") + listOfNotNull(editingStage?.let { "id" to it.id.toString() })
        nodes += UiCard(
            stageRows + UiForm(
                "stage",
                listOf(
                    UiField("name", tr("Nombre"), required = true, section = if (editingStage == null) tr("Nueva etapa") else tr("Editar {0}", editingStage.name)),
                    UiField("kind", tr("Tipo"), type = "dropdown", options = StageKind.entries.map { it.label }, help = tr("Ganada y Perdida cierran el lead."), section = if (editingStage == null) tr("Nueva etapa") else tr("Editar {0}", editingStage.name)),
                    UiField("tone", tr("Color"), type = "dropdown", options = StageTone.entries.map { it.label }, section = if (editingStage == null) tr("Nueva etapa") else tr("Editar {0}", editingStage.name)),
                    UiField(
                        "color", tr("Color en la lista"), type = "dropdown", options = CrmStageColors.options,
                        help = tr("Color de la etapa en la tabla de Leads. Automatico usa el color de arriba."),
                        section = if (editingStage == null) tr("Nueva etapa") else tr("Editar {0}", editingStage.name),
                    ),
                    UiField("position", tr("Posicion"), type = "number", help = tr("Orden en el pipeline, de izquierda a derecha."), section = if (editingStage == null) tr("Nueva etapa") else tr("Editar {0}", editingStage.name)),
                ) + translationLanguages.map { language ->
                    UiField(
                        "$StageTranslationPrefix$language", tr("Nombre en {0} (opcional)", CrmTexts.languageName(language)),
                        help = tr("Se muestra a quien usa la app en ese idioma. Vacio: se traduce solo, si la empresa tiene un traductor configurado."),
                        section = if (editingStage == null) tr("Nueva etapa") else tr("Editar {0}", editingStage.name),
                    )
                },
                stageValues + submitted.orEmpty().filterKeys { it in setOf("name", "kind", "tone", "position") + translationKeys },
                submit = UiButton(if (editingStage == null) tr("Agregar etapa") else tr("Guardar etapa"), UiRequest(UiRoute + "/settings", params = stageParams, formId = "stage")),
                minFieldWidth = 200,
            ),
            title = tr("Etapas del pipeline"),
        )

        if (CrmRepository.leadCount(context.tenant) == 0) {
            nodes += UiCard(
                listOf(
                    UiText(tr("Mientras no haya leads puedes reemplazar las etapas por una plantilla.")),
                    UiRow(
                        CrmTemplates.all.map { template ->
                            UiButton(
                                tr(template.label),
                                UiRequest(
                                    UiRoute + "/settings", params = mapOf("op" to "template", "template" to template.id),
                                    confirm = tr("Se reemplazan las etapas actuales por: {0}. Continuar?", template.stages.joinToString { it.name }),
                                ),
                                style = "secondary",
                            )
                        },
                    ),
                ),
                title = tr("Plantillas de etapas"),
            )
        }
        return nodes
    }
}
