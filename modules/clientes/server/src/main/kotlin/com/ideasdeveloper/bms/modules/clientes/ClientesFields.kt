package com.ideasdeveloper.bms.modules.clientes

import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityChanges
import com.ideasdeveloper.bms.server.i18n.I18n
import com.ideasdeveloper.bms.server.i18n.tr
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.sql.Connection
import java.text.Normalizer
import java.util.UUID

/**
 * A custom field of the customers (customer_field_definitions). [label] and [options] are in the BASE language (Spanish); what people wrote in
 * other languages is in [labelTranslations] and [optionTranslations] (base option -> language -> text). [fieldKey] never changes.
 */
data class ClientesField(
    val id: UUID,
    val fieldKey: String,
    val label: String,
    val fieldType: String,
    val required: Boolean,
    val active: Boolean,
    val displayOrder: Int,
    val sectionId: UUID,
    val options: List<String> = emptyList(),
    val labelTranslations: Map<String, String> = emptyMap(),
    val optionTranslations: Map<String, Map<String, String>> = emptyMap(),
    // What may go to the external translator: only the label and the options that the staff wrote in the field editor. A field made by an
    // import, an extension or an agent keeps both out (a column heading, the values of the rows: names of customers); see ClientesFieldTexts.
    val labelTranslatable: Boolean = false,
    val translatableOptions: Set<String> = emptySet(),
)

/**
 * The custom fields of Clientes: reading (in base language or in the language of who reads), creating, editing and deleting, with the
 * base-language rule and the section of each field. The routes and the agent tools go through here.
 */
object ClientesFields {
    private const val MaxLabel = 120
    private const val MaxOption = 100
    private const val MaxOptions = 100
    private val listTypes = setOf("select", "multi_select")
    private val json = Json

    // ---- JSON columns ----

    fun parseTexts(text: String?): Map<String, String> = runCatching {
        (json.parseToJsonElement(text ?: "{}") as? JsonObject).orEmpty().mapNotNull { (key, value) -> (value as? JsonPrimitive)?.contentOrNull?.let { key to it } }.toMap()
    }.getOrDefault(emptyMap())

    fun textsJson(texts: Map<String, String>): String = JsonObject(texts.mapValues { JsonPrimitive(it.value) }).toString()

    private fun parseOptionTexts(text: String?): Map<String, Map<String, String>> = runCatching {
        (json.parseToJsonElement(text ?: "{}") as? JsonObject).orEmpty().mapNotNull { (option, value) ->
            (value as? JsonObject)?.let { texts -> option to texts.mapNotNull { (language, translated) -> (translated as? JsonPrimitive)?.contentOrNull?.let { language to it } }.toMap() }
        }.toMap()
    }.getOrDefault(emptyMap())

    private fun optionTextsJson(texts: Map<String, Map<String, String>>): String =
        JsonObject(texts.mapValues { (_, byLanguage) -> JsonObject(byLanguage.mapValues { JsonPrimitive(it.value) }) }).toString()

    private fun parseOptions(text: String?): List<String> = runCatching {
        (json.parseToJsonElement(text ?: "[]") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    }.getOrDefault(emptyList())

    private fun optionsJson(options: List<String>): String = JsonArray(options.map { JsonPrimitive(it) }).toString()

    // ---- Reading ----

    private const val Columns = "id, field_key, label, field_type, is_required, is_active, display_order, section_id, options::text, label_translations::text, options_translations::text, label_translatable, options_translatable::text"

    private fun row(rows: java.sql.ResultSet) = ClientesField(
        id = rows.getObject("id", UUID::class.java),
        fieldKey = rows.getString("field_key"),
        label = rows.getString("label"),
        fieldType = rows.getString("field_type"),
        required = rows.getBoolean("is_required"),
        active = rows.getBoolean("is_active"),
        displayOrder = rows.getInt("display_order"),
        sectionId = rows.getObject("section_id", UUID::class.java),
        options = parseOptions(rows.getString("options")),
        labelTranslations = parseTexts(rows.getString("label_translations")),
        optionTranslations = parseOptionTexts(rows.getString("options_translations")),
        labelTranslatable = rows.getBoolean("label_translatable"),
        translatableOptions = parseOptions(rows.getString("options_translatable")).toSet(),
    )

    /** The active fields in the order of the screens: section by section ("Datos del cliente" first), each by its order and key. */
    fun active(tenant: Connection, sections: List<ClientesFieldSection> = ClientesFieldSections.all(tenant)): List<ClientesField> {
        val fields = tenant.prepareStatement("SELECT $Columns FROM customer_field_definitions WHERE is_active = TRUE").use { query ->
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(row(rows)) } }
        }
        return ordered(fields, sections)
    }

    fun byId(tenant: Connection, id: UUID): ClientesField? = tenant.prepareStatement("SELECT $Columns FROM customer_field_definitions WHERE id = ?").use { query ->
        query.setObject(1, id)
        query.executeQuery().use { rows -> if (rows.next()) row(rows) else null }
    }

    fun ordered(fields: List<ClientesField>, sections: List<ClientesFieldSection>): List<ClientesField> {
        val rank = sections.withIndex().associate { (index, section) -> section.id to index }
        return fields.sortedWith(compareBy<ClientesField> { rank[it.sectionId] ?: 0 }.thenBy { it.displayOrder }.thenBy { it.fieldKey })
    }

    /** The field as the routes answer it: in the language of [viewer], or in the base language without one (logs, validation, agents). */
    fun response(field: ClientesField, sections: List<ClientesFieldSection>, viewer: ClientesFieldTexts.Viewer? = null, notice: String = ""): CustomerFieldResponse {
        val section = sections.firstOrNull { it.id == field.sectionId } ?: ClientesFieldSections.home(sections)
        return CustomerFieldResponse(
            id = field.id.toString(), fieldKey = field.fieldKey, label = viewer?.label(field) ?: field.label, fieldType = field.fieldType,
            required = field.required, active = field.active, displayOrder = field.displayOrder,
            options = field.options, optionLabels = viewer?.optionLabels(field) ?: field.options,
            sectionId = section.id.toString(), section = viewer?.section(section) ?: section.name,
            baseLabel = field.label, labelTranslations = field.labelTranslations, optionTranslations = field.optionTranslations, notice = notice,
        )
    }

    /** The active fields in base language, in order (what the logs, the validation and the agents use). */
    fun responses(tenant: Connection): List<CustomerFieldResponse> = ClientesFieldSections.all(tenant).let { sections -> active(tenant, sections).map { response(it, sections) } }

    /** The fields and sections for the person who asks: names in their language (translations, automatic ones included). */
    fun localized(env: ClientesFieldTexts.Env, tenant: Connection): CustomerFieldsResponse {
        val sections = ClientesFieldSections.all(tenant)
        val fields = active(tenant, sections)
        val viewer = ClientesFieldTexts.Viewer(fields, sections, env.language, env.base, env.auto)
        return CustomerFieldsResponse(fields.map { response(it, sections, viewer) }, sectionResponses(tenant, sections, viewer))
    }

    fun sectionResponses(tenant: Connection, sections: List<ClientesFieldSection>, viewer: ClientesFieldTexts.Viewer?, notice: Map<UUID, String> = emptyMap()): List<CustomerFieldSectionResponse> {
        val counts = ClientesFieldSections.counts(tenant)
        return sections.map { section ->
            CustomerFieldSectionResponse(
                section.id.toString(), viewer?.section(section) ?: section.name, section.name, section.translations, section.position,
                section.isSystem, counts[section.id] ?: 0, notice[section.id].orEmpty(),
            )
        }
    }

    // ---- Writing ----

    private val keyPattern = Regex("[a-z][a-z0-9_]{0,62}")

    fun validKey(key: String) = keyPattern.matches(key.trim())

    /** A key made from the base (Spanish) label: lowercase ASCII, "_" between words, at most 63 characters, not one of [taken]. */
    fun keyFor(label: String, taken: Set<String>): String {
        val ascii = Normalizer.normalize(label.trim().lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").replace(Regex("[^a-z0-9]+"), "_").trim('_')
        val start = if (ascii.firstOrNull()?.isLetter() == true) ascii else "campo_$ascii".trimEnd('_')
        val base = start.take(55).trim('_').ifEmpty { "campo" }
        var key = base
        var n = 2
        while (key in taken) key = "${base}_${n++}"
        return key
    }

    private fun labelTaken(tenant: Connection, label: String, except: UUID?): Boolean =
        tenant.prepareStatement("SELECT 1 FROM customer_field_definitions WHERE is_active AND lower(label) = lower(?) AND (CAST(? AS uuid) IS NULL OR id <> ?)").use { query ->
            query.setString(1, label)
            query.setObject(2, except)
            query.setObject(3, except)
            query.executeQuery().use { it.next() }
        }

    private fun sectionOf(tenant: Connection, requested: String?, sections: List<ClientesFieldSection>): UUID {
        if (requested.isNullOrBlank()) return ClientesFieldSections.home(sections).id
        val id = runCatching { UUID.fromString(requested.trim()) }.getOrNull()
        return sections.firstOrNull { it.id == id }?.id
            ?: throw ClientesFieldException(HttpStatusCode.BadRequest, "SECTION_NOT_FOUND", tr("Esa seccion ya no existe."))
    }

    private fun checkLabel(label: String) {
        if (label.isBlank()) throw ClientesFieldException(HttpStatusCode.BadRequest, "INVALID_FIELD", tr("El campo dinamico no es valido."))
        if (label.length > MaxLabel) throw ClientesFieldException(HttpStatusCode.BadRequest, "INVALID_FIELD", tr("El nombre admite hasta {0} caracteres.", MaxLabel))
    }

    // The translations of the name that a person writes have the same limit as the base name: a longer one is refused, never cut. Only the
    // languages of the app are read (at most I18n.Languages.size texts); any other key is ignored.
    private fun checkTranslations(texts: Map<String, String>) {
        if (texts.values.any { it.trim().length > MaxLabel }) throw ClientesFieldException(HttpStatusCode.BadRequest, "INVALID_FIELD", tr("El nombre admite hasta {0} caracteres.", MaxLabel))
    }

    private fun otherLanguages(texts: Map<String, String>?, env: ClientesFieldTexts.Env) =
        texts.orEmpty().filterKeys { it in I18n.Languages && it != env.language }.also(::checkTranslations)

    /**
     * Creates the field, or brings back the one deleted earlier with the same key (the key is unique). The label is what the person wrote in their
     * language ([env]): it is translated to Spanish and kept as the translation of their language. Without [env] the label is the base text.
     * Without a key, one is made from the base label. A field without section goes to "Datos del cliente".
     */
    fun create(tenant: Connection, request: CreateCustomerFieldRequest, requestEnv: ClientesFieldTexts.Env?, author: ClientesAuthor, writtenByStaff: Boolean = false): CustomerFieldResponse {
        // Only what the staff wrote in the field editor goes to the translator: an agent (the MCP tool) writes the texts as base text, untranslated.
        val env = requestEnv.takeIf { writtenByStaff }
        val type = request.fieldType.trim()
        val written = request.label.trim()
        // The texts are validated and translated BEFORE the transaction opens: the provider is never waited for with a row locked, and a failure
        // of the translator cannot abort the transaction (see ClientesFieldTexts.prefetched).
        val texts = env?.let { base ->
            ClientesFieldTexts.prefetched(base) { planned ->
                checkLabel(written)
                labelOf(request, written, planned)
                if (type in listTypes) writtenOptions(request.options, request.optionsByLanguage, planned, null)
            }
        }
        val (created, sections, untranslated) = ClientesLog.atomically(tenant) {
            val sections = ClientesFieldSections.all(tenant)
            if (type !in ClientesModule.fieldTypes) throw ClientesFieldException(HttpStatusCode.BadRequest, "INVALID_FIELD", tr("El campo dinamico no es valido."))
            checkLabel(written)
            val label = labelOf(request, written, texts)
            if (labelTaken(tenant, label.base, null)) {
                throw ClientesFieldException(HttpStatusCode.Conflict, "FIELD_LABEL_DUPLICATE", tr("Ya existe un campo con el nombre {0}.", label.base))
            }
            val taken = tenant.prepareStatement("SELECT field_key FROM customer_field_definitions").use { q -> q.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } } }
            val key = request.fieldKey.trim().ifEmpty { keyFor(label.base, taken) }
            if (!validKey(key)) throw ClientesFieldException(HttpStatusCode.BadRequest, "INVALID_FIELD", tr("El campo dinamico no es valido."))
            val options = if (type in listTypes) writtenOptions(request.options, request.optionsByLanguage, texts, null) else ClientesFieldTexts.WrittenOptions(emptyList(), emptyMap())
            val section = sectionOf(tenant, request.sectionId, sections)
            val fieldId = tenant.prepareStatement(
                """
                INSERT INTO customer_field_definitions (id, field_key, label, field_type, control_type, is_required, display_order, section_id, options, label_translations, options_translations, label_translatable, options_translatable)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb), ?, CAST(? AS jsonb))
                ON CONFLICT (field_key) DO UPDATE SET label = EXCLUDED.label, field_type = EXCLUDED.field_type,
                    control_type = EXCLUDED.control_type, is_required = EXCLUDED.is_required,
                    display_order = EXCLUDED.display_order, section_id = EXCLUDED.section_id, options = EXCLUDED.options,
                    label_translations = EXCLUDED.label_translations, options_translations = EXCLUDED.options_translations,
                    label_translatable = EXCLUDED.label_translatable, options_translatable = EXCLUDED.options_translatable, is_active = TRUE
                WHERE customer_field_definitions.is_active = FALSE
                RETURNING id
                """.trimIndent()
            ).use { insert ->
                insert.setObject(1, UUID.randomUUID())
                insert.setString(2, key)
                insert.setString(3, label.base)
                insert.setString(4, type)
                insert.setString(5, request.controlType.ifBlank { type })
                insert.setBoolean(6, request.required)
                insert.setInt(7, request.displayOrder.coerceAtLeast(0))
                insert.setObject(8, section)
                insert.setString(9, optionsJson(options.options))
                insert.setString(10, textsJson(label.translations))
                insert.setString(11, optionTextsJson(options.translations))
                insert.setBoolean(12, writtenByStaff)
                insert.setString(13, optionsJson(if (writtenByStaff) options.options else emptyList()))
                insert.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null }
            } ?: throw ClientesFieldException(HttpStatusCode.Conflict, "FIELD_DUPLICATE", tr("Ya existe un campo con la clave '{0}'.", key))
            val created = byId(tenant, fieldId)!!
            ClientesActivity.recordCompany(tenant, "field_created", ClientesServerModule.fieldCreatedBody(response(created, sections)), author)
            ClientesLog.record(
                tenant, author.actor, ClientesLog.Field, created.id, created.label, ActivityActions.SettingsChanged,
                "Creo el campo personalizado ${created.label} de clientes.", ActivityChanges.created(fieldValues(created, sections), ClientesLog.FieldLabels),
            )
            Triple(created, sections, label.untranslated || options.untranslated)
        }
        // The answer is built after the commit: what the person sees in their language may wait for the cache of translations.
        val shown = env?.let { ClientesFieldTexts.Viewer(listOf(created), sections, it.language, it.base, it.auto) }
        return response(created, sections, shown, notice = if (untranslated) ClientesFieldTexts.untranslatedNote() else "")
    }

    /** The label as it is saved: what the person wrote in their language translated to the base one, or the base text without [env]. */
    private fun labelOf(request: CreateCustomerFieldRequest, written: String, env: ClientesFieldTexts.Env?): ClientesFieldTexts.Written =
        env?.let { ClientesFieldTexts.resolve(written, otherLanguages(request.labelTranslations, it), it, null, MaxLabel) }
            ?: ClientesFieldTexts.Written(
                written,
                request.labelTranslations.orEmpty().filterKeys { it in I18n.Languages && it != I18n.Source }.also(::checkTranslations).filterValues { it.isNotBlank() },
            )

    private fun writtenOptions(options: List<String>, byLanguage: Map<String, List<String>>, env: ClientesFieldTexts.Env?, existing: ClientesFieldTexts.ExistingOptions?): ClientesFieldTexts.WrittenOptions {
        val lines = options.map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size > MaxOptions) throw ClientesFieldException(HttpStatusCode.BadRequest, "INVALID_FIELD", tr("Se admiten hasta {0} opciones.", MaxOptions))
        if (lines.any { it.length > MaxOption }) throw ClientesFieldException(HttpStatusCode.BadRequest, "INVALID_FIELD", tr("Cada opcion admite hasta {0} caracteres.", MaxOption))
        val others = byLanguage.filterKeys { it in I18n.Languages }
        // The lines of the other languages have the limits of the base ones: refused, never cut.
        others.values.forEach { translated ->
            val filled = translated.map { it.trim() }.filter { it.isNotEmpty() }
            if (filled.size > MaxOptions) throw ClientesFieldException(HttpStatusCode.BadRequest, "INVALID_FIELD", tr("Se admiten hasta {0} opciones.", MaxOptions))
            if (filled.any { it.length > MaxOption }) throw ClientesFieldException(HttpStatusCode.BadRequest, "INVALID_FIELD", tr("Cada opcion admite hasta {0} caracteres.", MaxOption))
        }
        return ClientesFieldTexts.resolveOptions(options, others, env ?: ClientesFieldTexts.Env(I18n.Source, I18n.Source, { texts, _, _ -> texts.map { null } }), existing, MaxOption)
    }

    /**
     * Changes what the request carries (null leaves it as it is): the name, the options of a list, whether it is required, its order and its
     * section. The key and the type never change. Null when the field does not exist or is deleted. Always the editor of a person (the routes):
     * the label it changes and the options new to the field are what may go to the translator ([ClientesField.labelTranslatable]).
     */
    fun update(tenant: Connection, id: UUID, request: UpdateCustomerFieldRequest, env: ClientesFieldTexts.Env, author: ClientesAuthor): CustomerFieldResponse? {
        // The texts are translated BEFORE the transaction opens (see create): the field is read once for that, and again under the lock.
        val before = byId(tenant, id)?.takeIf { it.active } ?: return null
        val sectionsBefore = ClientesFieldSections.all(tenant)
        val texts = ClientesFieldTexts.prefetched(env) { planned -> updatedTexts(request, before, sectionsBefore, planned) }
        val (saved, sections, untranslated) = ClientesLog.atomically(tenant) {
            val sections = ClientesFieldSections.all(tenant)
            val current = byId(tenant, id)?.takeIf { it.active } ?: return@atomically null
            val resolved = updatedTexts(request, current, sections, texts)
            if (request.label != null || request.labelTranslations != null) {
                if (labelTaken(tenant, resolved.label, id)) {
                    throw ClientesFieldException(HttpStatusCode.Conflict, "FIELD_LABEL_DUPLICATE", tr("Ya existe un campo con el nombre {0}.", resolved.label))
                }
            }
            // The editor wrote what it changed: the label when it is another, the options that are new. Nothing else becomes translatable (an
            // option that was already there keeps what it was, so saving a field made by an import does not send its values to the provider).
            val labelTranslatable = if (resolved.label != current.label) true else current.labelTranslatable
            val translatableOptions = resolved.options.filter { it in current.translatableOptions || it !in current.options }
            val section = request.sectionId?.let { sectionOf(tenant, it, sections) } ?: current.sectionId
            val required = request.required ?: current.required
            val order = request.displayOrder?.coerceAtLeast(0) ?: current.displayOrder
            tenant.prepareStatement(
                """
                UPDATE customer_field_definitions SET label = ?, label_translations = CAST(? AS jsonb), options = CAST(? AS jsonb), options_translations = CAST(? AS jsonb),
                    label_translatable = ?, options_translatable = CAST(? AS jsonb), section_id = ?, is_required = ?, display_order = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND is_active
                """.trimIndent()
            ).use { update ->
                update.setString(1, resolved.label)
                update.setString(2, textsJson(resolved.labelTranslations))
                update.setString(3, optionsJson(resolved.options))
                update.setString(4, optionTextsJson(resolved.optionTranslations))
                update.setBoolean(5, labelTranslatable)
                update.setString(6, optionsJson(translatableOptions))
                update.setObject(7, section)
                update.setBoolean(8, required)
                update.setInt(9, order)
                update.setObject(10, id)
                update.executeUpdate()
            }
            val saved = byId(tenant, id)!!
            val changes = ActivityChanges.diff(fieldValues(current, sections), fieldValues(saved, sections), ClientesLog.FieldLabels)
            if (changes.isNotEmpty()) {
                ClientesLog.record(
                    tenant, author.actor, ClientesLog.Field, saved.id, saved.label, ActivityActions.SettingsChanged,
                    "Modifico el campo personalizado ${saved.label} de clientes.", changes,
                )
            }
            Triple(saved, sections, resolved.untranslated)
        } ?: return null
        // The answer is built after the commit: what the person sees in their language may wait for the cache of translations.
        val shown = ClientesFieldTexts.Viewer(listOf(saved), sections, env.language, env.base, env.auto)
        return response(saved, sections, shown, notice = if (untranslated) ClientesFieldTexts.untranslatedNote() else "")
    }

    /** The texts of [current] after applying [request], with the translator of [env] (pure: nothing is written). */
    private class UpdatedTexts(
        val label: String, val labelTranslations: Map<String, String>, val options: List<String>, val optionTranslations: Map<String, Map<String, String>>, val untranslated: Boolean,
    )

    private fun updatedTexts(request: UpdateCustomerFieldRequest, current: ClientesField, sections: List<ClientesFieldSection>, env: ClientesFieldTexts.Env): UpdatedTexts {
        val viewer = ClientesFieldTexts.Viewer(listOf(current), sections, env.language, env.base, env.auto)
        var untranslated = false
        var label = current.label
        var labelTranslations = current.labelTranslations
        if (request.label != null || request.labelTranslations != null) {
            val written = (request.label ?: viewer.label(current)).trim()
            checkLabel(written)
            val resolved = ClientesFieldTexts.resolve(written, otherLanguages(request.labelTranslations, env), env, ClientesFieldTexts.Existing(current.label, current.labelTranslations, viewer.label(current)), MaxLabel)
            label = resolved.base
            labelTranslations = resolved.translations
            untranslated = resolved.untranslated
        }
        var options = current.options
        var optionTranslations = current.optionTranslations
        if (request.options != null && current.fieldType in listTypes) {
            val resolved = writtenOptions(request.options, request.optionsByLanguage, env, ClientesFieldTexts.ExistingOptions(current.options, current.optionTranslations, viewer.optionLabels(current)))
            options = resolved.options
            optionTranslations = resolved.translations
            untranslated = untranslated || resolved.untranslated
        }
        return UpdatedTexts(label, labelTranslations, options, optionTranslations, untranslated)
    }

    /** What the activity log keeps of a field: its definition (never values of customers). */
    fun fieldValues(field: ClientesField, sections: List<ClientesFieldSection>): Map<String, Any?> = ClientesLog.fieldValues(response(field, sections))
}
