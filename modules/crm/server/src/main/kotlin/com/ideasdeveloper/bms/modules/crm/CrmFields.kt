package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.modules.crm.fields.CrmFieldTexts
import com.ideasdeveloper.bms.modules.crm.fields.withAutoTranslation
import com.ideasdeveloper.bms.modules.crm.fields.withTranslations

import com.ideasdeveloper.bms.server.i18n.I18n
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiFieldValues
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.sql.Connection
import java.text.Normalizer
import java.time.LocalDate
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.screens.CrmButtons
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmField
import com.ideasdeveloper.bms.modules.crm.api.CrmFieldType
import com.ideasdeveloper.bms.modules.crm.api.CrmTemplate
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException

data class CrmFieldInput(
    val label: String,
    val type: CrmFieldType,
    val options: List<String>,
    val multiple: kotlin.Boolean,
    val required: kotlin.Boolean,
    val position: Int,
    val sectionId: UUID? = null,
    val config: JsonObject = JsonObject(emptyMap()),
    // What was written in other languages (V028), by language code; [label] and [options] are in Spanish, the base language. Null: keep the
    // ones the field has (a field made by an import or an extension says nothing about them).
    val labelTranslations: Map<String, String>? = null,
    val optionTranslations: Map<String, Map<String, String>>? = null,
    // The text written in another language could not be translated to the base language: it was saved as it is and the person is told.
    val untranslated: kotlin.Boolean = false,
    // The label and the options were written by the staff in the field editor (the form of Configuracion): only then may they go to the external
    // translator. False for an import, an extension or an agent (a column heading, the values of the rows): their texts are never sent (V028).
    val writtenByStaff: kotlin.Boolean = false,
)

object CrmFields {
    // Built-in attachments field of every lead.
    const val Documents = "documents"
    val DocumentsLabel = msg("Documentos")
    // The group "Campos personalizados" that held the fields without section no longer exists (V029): such a field was passed to the section with the data of the lead.
    // The name is still understood where a person or an agent writes it as the section of a field.
    private const val LegacySectionName = "Campos personalizados"
    private const val MaxFields = 60
    private const val MaxOptions = 100

    // ---- Definitions ----

    fun all(tenant: Connection): List<CrmField> = tenant.prepareStatement(
        "SELECT id, field_key, label, field_type, options::text, multiple, required, position, section_id, config::text, label_translations::text, options_translations::text, label_translatable, options_translatable::text FROM crm_field_definitions ORDER BY position, created_at"
    ).use { query ->
        query.executeQuery().use { rows ->
            buildList {
                while (rows.next()) {
                    val type = CrmFieldType.byId(rows.getString(4)) ?: continue
                    add(
                        CrmField(
                            rows.getObject(1, UUID::class.java), rows.getString(2), rows.getString(3), type,
                            Json.parseToJsonElement(rows.getString(5)).jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull },
                            rows.getBoolean(6), rows.getBoolean(7), rows.getInt(8), rows.getObject(9, UUID::class.java),
                            parseStored(rows.getString(10)),
                        ).withTranslations(parseTexts(rows.getString(11)), parseOptionTexts(rows.getString(12)))
                            .withAutoTranslation(rows.getBoolean(13), parseOptionList(rows.getString(14)))
                    )
                }
            }
        }
    }

    private val FieldLabels = linkedMapOf(
        "label" to "Nombre", "type" to "Tipo", "options" to "Opciones", "multiple" to "Varias opciones", "required" to "Obligatorio", "position" to "Posicion",
        "section" to "Seccion", "config" to "Accion del boton", "translations" to "Traducciones",
    )

    private fun fieldValues(field: CrmField, sections: Map<UUID, String>) = mapOf(
        "label" to field.label, "type" to field.type.label, "options" to field.options, "multiple" to field.multiple, "required" to field.required,
        "position" to field.position, "section" to field.sectionId?.let { sections[it] },
        "config" to field.config.takeIf { it.isNotEmpty() }?.toString(),
        "translations" to (field.labelTranslations.entries.map { "${it.key}: ${it.value}" } +
            field.optionTranslations.flatMap { (option, texts) -> texts.map { "$option (${it.key}): ${it.value}" } }).joinToString("; ").ifEmpty { null },
    )

    // ---- Texts in other languages (V028) ----

    /** {"en": "Check-in"} as stored; anything else (a corrupt value) reads as no translations. */
    fun parseTexts(text: String?): Map<String, String> = runCatching {
        Json.parseToJsonElement(text.orEmpty()).jsonObject.mapNotNull { (language, value) -> value.jsonPrimitive.contentOrNull?.takeIf { it.isNotBlank() }?.let { language to it } }.toMap()
    }.getOrDefault(emptyMap())

    /** {"Alta": {"en": "Created"}} as stored. */
    fun parseOptionTexts(text: String?): Map<String, Map<String, String>> = runCatching {
        Json.parseToJsonElement(text.orEmpty()).jsonObject.mapValues { (_, texts) -> parseTexts(texts.toString()) }.filterValues { it.isNotEmpty() }
    }.getOrDefault(emptyMap())

    /** ["Alta", "Baja"] as stored in options_translatable; anything else (a corrupt value) reads as none. */
    fun parseOptionList(text: String?): Set<String> = runCatching {
        Json.parseToJsonElement(text.orEmpty()).jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()
    }.getOrDefault(emptySet())

    fun textsJson(texts: Map<String, String>): String = JsonObject(texts.filterValues { it.isNotBlank() }.mapValues { JsonPrimitive(it.value) }).toString()

    private fun optionTextsJson(texts: Map<String, Map<String, String>>): String =
        JsonObject(texts.mapValues { (_, byLanguage) -> JsonObject(byLanguage.filterValues { it.isNotBlank() }.mapValues { JsonPrimitive(it.value) }) }.filterValues { it.isNotEmpty() }).toString()

    private fun sectionNames(tenant: Connection): Map<UUID, String> =
        tenant.prepareStatement("SELECT id, name FROM crm_field_sections").use { query ->
            query.executeQuery().use { rows -> buildMap { while (rows.next()) put(rows.getObject(1, UUID::class.java), rows.getString(2)) } }
        }

    /** Creates ([id] null) or edits a field. The type of an existing field never changes. */
    fun save(tenant: Connection, id: UUID?, input: CrmFieldInput, existing: List<CrmField>, actor: com.ideasdeveloper.bms.server.activity.ActivityActor): CrmField = CrmAudit.atomically(tenant) {
        val saved = write(tenant, id, input, existing)
        val sections = sectionNames(tenant)
        CrmAudit.saved(
            tenant, actor, "field", saved.id.toString(), saved.label, "el campo personalizado",
            id?.let { existing.firstOrNull { field -> field.id == it } }?.let { fieldValues(it, sections) }, fieldValues(saved, sections), FieldLabels,
        )
        saved
    }

    private fun write(tenant: Connection, id: UUID?, input: CrmFieldInput, existing: List<CrmField>): CrmField {
        if (existing.any { it.label.equals(input.label, ignoreCase = true) && it.id != id }) throw CrmValidationException(tr("Ya existe el campo {0}.", input.label))
        val options = JsonArray(input.options.map { JsonPrimitive(it) }).toString()
        // Every field is in a section: without one it goes to the section with the data of the lead.
        val sectionId = input.sectionId ?: CrmFieldSections.homeId(tenant)
        if (id == null) {
            if (existing.size >= MaxFields) throw CrmValidationException(tr("El CRM admite hasta {0} campos personalizados.", MaxFields))
            val field = CrmField(UUID.randomUUID(), uniqueKey(input.label, existing.map { it.key }.toSet()), input.label, input.type, input.options, input.multiple, input.required, input.position, sectionId, input.config)
                .withTranslations(input.labelTranslations.orEmpty().filterValues { it.isNotBlank() }, input.optionTranslations.orEmpty().filterKeys { it in input.options })
                .withAutoTranslation(input.writtenByStaff, if (input.writtenByStaff) input.options.toSet() else emptySet())
            tenant.prepareStatement(
                "INSERT INTO crm_field_definitions (id, field_key, label, field_type, options, multiple, required, position, section_id, config, label_translations, options_translations, label_translatable, options_translatable) VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb), ?, CAST(? AS jsonb))"
            ).use { insert ->
                insert.setObject(1, field.id)
                insert.setString(2, field.key)
                insert.setString(3, field.label)
                insert.setString(4, field.type.id)
                insert.setString(5, options)
                insert.setBoolean(6, field.multiple)
                insert.setBoolean(7, field.required)
                insert.setInt(8, field.position)
                insert.setObject(9, field.sectionId)
                insert.setString(10, field.config.toString())
                insert.setString(11, textsJson(field.labelTranslations))
                insert.setString(12, optionTextsJson(field.optionTranslations))
                insert.setBoolean(13, field.labelTranslatable)
                insert.setString(14, JsonArray(field.translatableOptions.map { JsonPrimitive(it) }).toString())
                insert.executeUpdate()
            }
            return field
        }
        val current = existing.firstOrNull { it.id == id } ?: throw CrmValidationException(tr("Ese campo ya no existe."))
        val labelTexts = (input.labelTranslations ?: current.labelTranslations).filterValues { it.isNotBlank() }
        // The translations of an option that is no longer in the list go with it.
        val optionTexts = (input.optionTranslations ?: current.optionTranslations).filterKeys { it in input.options }
        // Only what the staff wrote in the editor may go to the translator: the label when they changed it, and each option that is new to the
        // field (an option that was already there keeps what it was; one added by an import, an extension or an agent is never translatable).
        val labelTranslatable = if (input.label != current.label) input.writtenByStaff else current.labelTranslatable
        val translatableOptions = input.options.filter { it in current.translatableOptions || (input.writtenByStaff && it !in current.options) }.toSet()
        tenant.prepareStatement(
            "UPDATE crm_field_definitions SET label = ?, options = CAST(? AS jsonb), multiple = ?, required = ?, position = ?, section_id = ?, config = CAST(? AS jsonb), " +
                "label_translations = CAST(? AS jsonb), options_translations = CAST(? AS jsonb), label_translatable = ?, options_translatable = CAST(? AS jsonb) WHERE id = ?"
        ).use { update ->
            update.setString(1, input.label)
            update.setString(2, options)
            update.setBoolean(3, input.multiple)
            update.setBoolean(4, input.required)
            update.setInt(5, input.position)
            update.setObject(6, sectionId)
            update.setString(7, if (current.type == CrmFieldType.Button) input.config.toString() else current.config.toString())
            update.setString(8, textsJson(labelTexts))
            update.setString(9, optionTextsJson(optionTexts))
            update.setBoolean(10, labelTranslatable)
            update.setString(11, JsonArray(translatableOptions.map { JsonPrimitive(it) }).toString())
            update.setObject(12, id)
            update.executeUpdate()
        }
        return current.copy(
            label = input.label, options = input.options, multiple = input.multiple, required = input.required, position = input.position, sectionId = sectionId,
            config = if (current.type == CrmFieldType.Button) input.config else current.config,
        ).withTranslations(labelTexts, optionTexts).withAutoTranslation(labelTranslatable, translatableOptions)
    }

    /** Deletes the field with its values in every lead (and its files). Returns how many leads lost their stay dates. */
    fun delete(tenant: Connection, field: CrmField, actor: com.ideasdeveloper.bms.server.activity.ActivityActor): Int {
        val autoCommit = tenant.autoCommit
        tenant.autoCommit = false
        try {
            val lost = remove(tenant, field, actor)
            tenant.commit()
            return lost
        } catch (failure: Exception) {
            tenant.rollback()
            throw failure
        } finally {
            tenant.autoCommit = autoCommit
        }
    }

    /** [delete] without managing the transaction: for callers that already run inside a transaction. */
    fun remove(tenant: Connection, field: CrmField, actor: com.ideasdeveloper.bms.server.activity.ActivityActor): Int {
        // The row goes first: the values of the field disappear from every lead.
        CrmAudit.removed(tenant, actor, "field", field.id.toString(), field.label, "el campo personalizado", fieldValues(field, sectionNames(tenant)), FieldLabels)
        // A write of the system over every lead: never queued for translation (the trigger skips a removed key anyway; this skips even its work per row).
        com.ideasdeveloper.bms.server.texts.RecordTexts.systemWriting(tenant) {
            tenant.prepareStatement("UPDATE crm_leads SET custom_fields = custom_fields - ? WHERE jsonb_exists(custom_fields, ?)").use { update ->
                update.setString(1, field.key)
                update.setString(2, field.key)
                update.executeUpdate()
            }
        }
        // The stored files are deleted afterwards by the attachments job.
        CrmAttachments.deleteField(tenant, field.key)
        tenant.prepareStatement("DELETE FROM crm_field_definitions WHERE id = ?").use { it.setObject(1, field.id); it.executeUpdate() }
        // A date field that was the check-in or check-out leaves the mapping and the internal copy of the dates.
        return CrmStay.fieldRemoved(tenant, field.key)
    }

    // "Fecha de firma" -> cf_fecha_de_firma (cf_fecha_de_firma_2 when taken).
    fun uniqueKey(label: String, taken: Set<String>): String {
        val slug = Normalizer.normalize(label.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(48)
            .ifEmpty { "campo" }
        val base = "cf_$slug"
        return generateSequence(1) { it + 1 }.map { if (it == 1) base else "${base}_$it" }.first { it !in taken }
    }

    /** Key of the form field with the name of a field in [language] ("label" is the one in the language of who writes). */
    fun labelKey(language: String) = "label_$language"

    /** Key of the form field with the options of a list in [language] ("options" is the one in the language of who writes). */
    fun optionsKey(language: String) = "options_$language"

    /**
     * Reads the field form of Configuracion. [editing] keeps its type. With [env] the name and the options are what the person wrote in their
     * language: they are translated to the base language, which is what is saved, and what they wrote is kept as their language's translation
     * (see [CrmFieldTexts.resolve]); without it they are taken as base texts (imports, tests).
     */
    fun parseDefinition(
        values: Map<String, String>,
        editing: CrmField?,
        sections: List<CrmFieldSection> = emptyList(),
        // Button fields: the templates and the manual automations a button can run.
        templates: List<CrmTemplate> = emptyList(),
        manualAutomations: List<CrmAutomation> = emptyList(),
        env: CrmFieldTexts.Env? = null,
    ): CrmFieldInput {
        // The name and the options are translated in ONE call (and one total time), not one call per text: see CrmFieldTexts.prefetched.
        val ready = env?.let { base -> CrmFieldTexts.prefetched(base) { planned -> parseDefinitionWith(values, editing, sections, templates, manualAutomations, planned) } }
        return parseDefinitionWith(values, editing, sections, templates, manualAutomations, ready)
    }

    private fun parseDefinitionWith(
        values: Map<String, String>,
        editing: CrmField?,
        sections: List<CrmFieldSection>,
        templates: List<CrmTemplate>,
        manualAutomations: List<CrmAutomation>,
        env: CrmFieldTexts.Env?,
    ): CrmFieldInput {
        val written = values["label"].orEmpty().trim()
        if (written.isEmpty()) throw CrmValidationException(tr("Escribe el nombre del campo."))
        if (written.length > 80) throw CrmValidationException(tr("El nombre admite hasta 80 caracteres."))
        val type = editing?.type ?: CrmFieldType.byLabel(values["type"].orEmpty()) ?: throw CrmValidationException(tr("Elige el tipo del campo."))
        // The other languages of the form: the text of each one, only when the form carries it.
        fun otherTexts(key: (String) -> String, language: String?) =
            I18n.Languages.filter { it != language }.mapNotNull { other -> values[key(other)]?.let { other to it } }.toMap()
        // Limits of the list BEFORE anything is translated: the provider is never asked for a name or a list that will be refused.
        if (env != null && type == CrmFieldType.Dropdown) {
            val lines = values["options"].orEmpty().lines().map { it.trim() }
            if (lines.any { it.length > 120 }) throw CrmValidationException(tr("Cada opcion admite hasta 120 caracteres."))
            if (lines.count { it.isNotEmpty() } > MaxOptions) throw CrmValidationException(tr("La lista admite hasta {0} opciones.", MaxOptions))
        }
        // What the editor sees of the field in the language of the person: ONE query to the translation cache, and only for the texts the staff
        // wrote in the editor (what an import created is never sent to the provider, here either).
        val seenInAuto by lazy {
            val field = checkNotNull(editing)
            val sendable = (listOf(field.label).filter { field.labelTranslatable } + field.options.filter { it in field.translatableOptions }).distinct()
            val answers = (if (sendable.isEmpty()) sendable else env!!.auto(sendable)).takeIf { it.size == sendable.size } ?: sendable
            val byText = sendable.zip(answers).toMap()
            (listOf(field.label) + field.options).mapIndexed { index, text ->
                if (index == 0 && !field.labelTranslatable || index > 0 && text !in field.translatableOptions) text else byText[text] ?: text
            }
        }
        val label = env?.let { texts ->
            val others = otherTexts(::labelKey, texts.language)
            if (others.values.any { it.trim().length > 80 }) throw CrmValidationException(tr("El nombre admite hasta 80 caracteres."))
            val shown = editing?.let { field -> if (texts.writesInBase) field.label else field.labelTranslations[texts.language] ?: seenInAuto.first() }
            CrmFieldTexts.resolve(written, others, texts, editing?.let { CrmFieldTexts.Existing(it.label, it.labelTranslations, shown ?: it.label) }, 80)
        }
        var optionTexts: Map<String, Map<String, String>>? = null
        var untranslated = label?.untranslated == true
        val optionLines = values["options"].orEmpty().lines().map { it.trim() }
        val options = if (type == CrmFieldType.Dropdown) {
            if (env == null) {
                optionLines.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
            } else {
                val others = otherTexts(::optionsKey, env.language).mapValues { (_, text) -> text.lines().map { it.trim() } }
                // The lines of the other languages have the limits of the base ones: refused, never cut.
                others.values.forEach { translated ->
                    if (translated.any { it.length > 120 }) throw CrmValidationException(tr("Cada opcion admite hasta 120 caracteres."))
                    if (translated.count { it.isNotEmpty() } > MaxOptions) throw CrmValidationException(tr("La lista admite hasta {0} opciones.", MaxOptions))
                }
                val current = editing?.takeIf { it.type == CrmFieldType.Dropdown }?.let { field ->
                    val auto = if (env.writesInBase) field.options else seenInAuto.drop(1)
                    CrmFieldTexts.ExistingOptions(
                        field.options, field.optionTranslations,
                        field.options.mapIndexed { index, option -> if (env.writesInBase) option else field.optionTranslations[option]?.get(env.language) ?: auto[index] },
                    )
                }
                val resolved = CrmFieldTexts.resolveOptions(optionLines, others, env, current, 120)
                optionTexts = resolved.translations
                untranslated = untranslated || resolved.untranslated
                resolved.options
            }
        } else emptyList()
        if (type == CrmFieldType.Dropdown && options.isEmpty()) throw CrmValidationException(tr("Escribe las opciones de la lista, una por linea."))
        if (options.size > MaxOptions) throw CrmValidationException(tr("La lista admite hasta {0} opciones.", MaxOptions))
        options.firstOrNull { it.length > 120 }?.let { throw CrmValidationException(tr("Cada opcion admite hasta 120 caracteres.")) }
        val position = values["position"].orEmpty().trim().ifEmpty { "0" }.toIntOrNull()?.takeIf { it in 0..999 }
            ?: throw CrmValidationException(tr("La posicion debe ser un numero de 0 a 999."))
        // "section" is the name of a section (the base one, or any translation of it). Empty or the old "Campos personalizados": the section with the
        // data of the lead, which is where the field is saved when no section is given. A form without the key keeps the section of the field.
        val sectionName = values["section"]?.trim()
        val section = when {
            sectionName == null && editing != null -> sections.firstOrNull { it.id == editing.sectionId }
            sectionName.isNullOrEmpty() || sectionName == LegacySectionName -> null
            else -> sections.firstOrNull { it.name == sectionName } ?: sections.firstOrNull { section -> sectionName in section.translations.values }
                ?: throw CrmValidationException(tr("Esa seccion ya no existe."))
        }
        return CrmFieldInput(
            label = label?.base ?: written,
            type = type,
            options = options,
            multiple = type == CrmFieldType.Dropdown && values["multiple"] == "true",
            required = type != CrmFieldType.Boolean && type != CrmFieldType.Button && values["required"] == "true",
            position = position,
            sectionId = section?.id,
            config = if (type == CrmFieldType.Button) CrmButtons.parseForm(values, templates, manualAutomations) else JsonObject(emptyMap()),
            labelTranslations = label?.translations,
            optionTranslations = optionTexts,
            untranslated = untranslated,
            writtenByStaff = true,
        )
    }

    // ---- Values of a lead ----

    /** Form value of each custom field (attachments excluded): multiple dropdowns as a JSON array. */
    fun formValues(fields: List<CrmField>, stored: JsonObject): Map<String, String> = fields.filter { it.type != CrmFieldType.Files && it.type != CrmFieldType.Button }.associate { field ->
        val value = stored[field.key]
        field.key to when {
            value == null -> ""
            value is JsonArray -> UiFieldValues.options(value.mapNotNull { it.jsonPrimitive.contentOrNull })
            else -> value.jsonPrimitive.contentOrNull.orEmpty()
        }
    }

    /**
     * Validates the custom fields sent in the form. Only the keys present in [values] change: the
     * result maps each of them to its new value or to null to clear it (agents send only what changes).
     */
    fun parseValues(values: Map<String, String>, fields: List<CrmField>, stored: JsonObject = JsonObject(emptyMap())): Map<String, JsonElement?> = buildMap {
        fields.filter { it.type != CrmFieldType.Files && it.type != CrmFieldType.Button && it.key in values }.forEach { field ->
            try {
                put(field.key, parseValue(field, values, stored))
            } catch (failure: CrmValidationException) {
                // The message is about this field: the automatic save shows it under it.
                if (failure.field == null) failure.field = field.key
                throw failure
            }
        }
    }

    private fun parseValue(field: CrmField, values: Map<String, String>, stored: JsonObject): JsonElement? {
        val raw = values[field.key].orEmpty().trim()
        val label = field.label
        val value: JsonElement? = when (field.type) {
            CrmFieldType.Boolean -> JsonPrimitive(raw == "true")
            CrmFieldType.Dropdown -> {
                val chosen = UiFieldValues.options(raw)
                // An option removed from the list stays valid in the leads that already had it.
                val kept = when (val previous = stored[field.key]) {
                    is JsonArray -> previous.mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()
                    is JsonPrimitive -> setOfNotNull(previous.contentOrNull)
                    else -> emptySet()
                }
                chosen.firstOrNull { it !in field.options && it !in kept }?.let { throw CrmValidationException(tr("{0}: la opcion {1} no existe.", label, it)) }
                if (!field.multiple && chosen.size > 1) throw CrmValidationException(tr("{0} admite una sola opcion.", label))
                when {
                    chosen.isEmpty() -> null
                    field.multiple -> JsonArray(chosen.map { JsonPrimitive(it) })
                    else -> JsonPrimitive(chosen.single())
                }
            }
            else -> raw.takeIf { it.isNotEmpty() }?.let { text -> JsonPrimitive(validText(field, text)) }
        }
        if (field.required && value == null) throw CrmValidationException(tr("Completa el campo {0}.", label))
        return value
    }

    private fun validText(field: CrmField, text: String): String {
        val label = field.label
        val max = if (field.type == CrmFieldType.Textarea) 5000 else 500
        if (text.length > max) throw CrmValidationException(tr("{0} admite hasta {1} caracteres.", label, max))
        when (field.type) {
            CrmFieldType.Number -> text.replace(',', '.').toBigDecimalOrNull()?.let { return it.stripTrailingZeros().toPlainString() }
                ?: throw CrmValidationException(tr("{0} debe ser un numero.", label))
            CrmFieldType.Email -> if (!text.matches(Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$"))) throw CrmValidationException(tr("{0}: escribe un correo valido.", label))
            CrmFieldType.Url -> if (!text.startsWith("https://") && !text.startsWith("http://")) throw CrmValidationException(tr("{0}: el enlace debe empezar con https://.", label))
            CrmFieldType.Date -> runCatching { LocalDate.parse(text) }.getOrElse { throw CrmValidationException(tr("{0}: usa el formato AAAA-MM-DD.", label)) }
            else -> Unit
        }
        return text
    }

    /** Ids of the files kept in each files field sent in the form (built-in documents included). */
    fun parseFiles(values: Map<String, String>, fields: List<CrmField>): Map<String, List<UUID>> {
        val keys = listOf(Documents to DocumentsLabel) + fields.filter { it.type == CrmFieldType.Files }.map { it.key to it.label }
        return keys.filter { (key, _) -> key in values }.associate { (key, label) ->
            val ids = UiFieldValues.files(values[key].orEmpty()).mapNotNull { runCatching { UUID.fromString(it.id) }.getOrNull() }.distinct()
            val required = fields.firstOrNull { it.key == key }?.required == true
            if (required && ids.isEmpty()) throw CrmValidationException(key, tr("Adjunta al menos un archivo en {0}.", label))
            key to ids
        }
    }

    /** Stored values after applying [changes] (null clears a key). */
    fun merge(stored: JsonObject, changes: Map<String, JsonElement?>): JsonObject =
        JsonObject((stored + changes).filterValues { it != null }.mapValues { it.value!! })

    fun display(value: JsonElement?): String = when (value) {
        null -> ""
        is JsonArray -> value.mapNotNull { it.jsonPrimitive.contentOrNull }.joinToString(", ")
        is JsonPrimitive -> value.booleanOrNull?.let { if (it) "Si" else "No" } ?: value.contentOrNull.orEmpty()
        else -> value.toString()
    }

    fun parseStored(text: String?): JsonObject = text?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() } ?: JsonObject(emptyMap())

    /** The custom fields that changed, as old → new for the activity log (values cut by Core). */
    fun activityChanges(fields: List<CrmField>, before: JsonObject, after: JsonObject): List<com.ideasdeveloper.bms.server.activity.ActivityChange> =
        fields.filter { it.type != CrmFieldType.Files && it.type != CrmFieldType.Button }.mapNotNull { field ->
            val old = display(before[field.key])
            val new = display(after[field.key])
            when {
                old == new -> null
                // Free text of the customer: only its length reaches the log, like the message and the details (it is translated by the job of the texts).
                field.type == CrmFieldType.Textarea -> com.ideasdeveloper.bms.modules.crm.leads.CrmAuditRules.textChange("custom.${field.key}", field.label, old, new)
                else -> com.ideasdeveloper.bms.server.activity.ActivityChange.of("custom.${field.key}", field.label, old.ifEmpty { null }, new.ifEmpty { null })
            }
        }

    /** "Campo: antes -> despues" for each custom field that changed. */
    fun changes(fields: List<CrmField>, before: JsonObject, after: JsonObject): List<String> = fields.filter { it.type != CrmFieldType.Files && it.type != CrmFieldType.Button }.mapNotNull { field ->
        val old = display(before[field.key])
        val new = display(after[field.key])
        // Long texts would flood the history (and are free text of the customer): only say they changed, like the message.
        if (old == new) null else if (field.type == CrmFieldType.Textarea) "${field.label} modificado" else "${field.label}: ${old.ifEmpty { "(vacio)" }} -> ${new.ifEmpty { "(vacio)" }}"
    }
}
