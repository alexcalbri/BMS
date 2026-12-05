package com.ideasdeveloper.bms.modules.clientes

import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.activity.ActivityChanges
import com.ideasdeveloper.bms.server.i18n.I18n
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.Serializable
import java.sql.Connection
import java.util.UUID

/** An error of the custom fields or their sections that the routes answer as [status] with [code] and the message already in the language of the request. */
class ClientesFieldException(val status: HttpStatusCode, val code: String, message: String) : Exception(message)

/**
 * A section of the custom fields of Clientes (table customer_field_sections). The system section has a [systemKey] ("customer", "Datos del
 * cliente"): it is always first, cannot be renamed or deleted and is where the fields without section and the fields of a deleted section go.
 * [name] is in Spanish, the base language; [translations] is what was written in other languages.
 */
data class ClientesFieldSection(
    val id: UUID,
    val name: String,
    val position: Int = 0,
    val systemKey: String? = null,
    val translations: Map<String, String> = emptyMap(),
) {
    val isSystem get() = systemKey != null
}

/** What a section is saved as: [translations] null keeps the ones it has; [untranslated] says the name could not be translated to the base language. */
data class ClientesFieldSectionInput(val name: String, val translations: Map<String, String>? = null, val untranslated: Boolean = false)

@Serializable
data class SaveCustomerFieldSectionRequest(val name: String, val nameTranslations: Map<String, String>? = null)

@Serializable
data class MoveCustomerFieldSectionRequest(val direction: String)

/**
 * [name] is in the language of who reads (the manual translation, else the automatic one, else the base text); [baseName] and [translations]
 * are for the editor. [notice] is filled after a save when the name could not be translated to the base language.
 */
@Serializable
data class CustomerFieldSectionResponse(
    val id: String,
    val name: String,
    val baseName: String = "",
    val translations: Map<String, String> = emptyMap(),
    val position: Int = 0,
    val system: Boolean = false,
    val fieldCount: Int = 0,
    val notice: String = "",
)

@Serializable
data class CustomerFieldSectionsResponse(val sections: List<CustomerFieldSectionResponse>)

/**
 * Sections of the custom fields: "Datos del cliente" (system) and the ones the company creates. Every field is in one (V014); there is no
 * section "Campos personalizados". Every section can be reordered except "Datos del cliente", which is always first.
 */
object ClientesFieldSections {
    private const val MaxCustomSections = 30
    const val MaxName = 60
    const val Customer = "customer"
    // msg: the catalog needs the literal (it is shown through tr(name) for the system section).
    val CustomerName = msg("Datos del cliente")

    // Names a custom section cannot take.
    private val reserved = listOf(CustomerName)

    private val labels = mapOf("name" to "Nombre", "translations" to "Traducciones")

    fun all(tenant: Connection): List<ClientesFieldSection> = tenant.prepareStatement(
        "SELECT id, name, position, system_key, name_translations::text FROM customer_field_sections ORDER BY position, created_at"
    ).use { query ->
        query.executeQuery().use { rows ->
            sorted(buildList {
                while (rows.next()) add(ClientesFieldSection(rows.getObject(1, UUID::class.java), rows.getString(2), rows.getInt(3), rows.getString(4), ClientesFields.parseTexts(rows.getString(5))))
            })
        }
    }

    /** The system section: where a field goes when it has no section and where the fields of a deleted section go. */
    fun home(sections: List<ClientesFieldSection>): ClientesFieldSection = sections.first { it.systemKey == Customer }

    /** "Datos del cliente" first whatever its position says, then the rest by position. */
    fun sorted(sections: List<ClientesFieldSection>): List<ClientesFieldSection> =
        sections.sortedWith(compareBy<ClientesFieldSection> { it.systemKey != Customer }.thenBy { it.position }.thenBy { it.name.lowercase() })

    fun find(tenant: Connection, id: UUID): ClientesFieldSection? = all(tenant).firstOrNull { it.id == id }

    /** How many active fields each section holds. */
    fun counts(tenant: Connection): Map<UUID, Int> = tenant.prepareStatement(
        "SELECT section_id, count(*) FROM customer_field_definitions WHERE is_active GROUP BY section_id"
    ).use { query -> query.executeQuery().use { rows -> buildMap { while (rows.next()) put(rows.getObject(1, UUID::class.java), rows.getInt(2)) } } }

    /**
     * Reads the name written for a section (custom sections only). With [env] the name is what the person wrote in their language and is
     * translated to the base language (see [ClientesFieldTexts.resolve]); without it, the name is the base name.
     */
    fun parse(request: SaveCustomerFieldSectionRequest, existing: List<ClientesFieldSection>, id: UUID?, env: ClientesFieldTexts.Env? = null): ClientesFieldSectionInput {
        val written = request.name.trim()
        if (written.isEmpty()) throw ClientesFieldException(HttpStatusCode.BadRequest, "SECTION_NAME_REQUIRED", tr("Escribe el nombre de la seccion."))
        val tooLong = ClientesFieldException(HttpStatusCode.BadRequest, "SECTION_NAME_TOO_LONG", tr("El nombre admite hasta {0} caracteres.", MaxName))
        if (written.length > MaxName) throw tooLong
        // A translation of the name has the limit of the base name: refused, never cut (with or without translator).
        if (request.nameTranslations.orEmpty().filterKeys { it in I18n.Languages }.values.any { it.trim().length > MaxName }) throw tooLong
        val current = id?.let { wanted -> existing.firstOrNull { it.id == wanted } }
        val resolved = env?.let { texts ->
            val others = request.nameTranslations.orEmpty().filterKeys { it in I18n.Languages && it != texts.language }
            if (others.values.any { it.trim().length > MaxName }) throw tooLong
            val shown = current?.let { texts.auto(listOf(it.name)).singleOrNull() ?: it.name }
            ClientesFieldTexts.resolve(written, others, texts, current?.let { ClientesFieldTexts.Existing(it.name, it.translations, shown ?: it.name) }, MaxName)
        }
        val name = resolved?.base ?: written
        if (reserved.any { it.equals(name, ignoreCase = true) }) {
            throw ClientesFieldException(HttpStatusCode.Conflict, "SECTION_DUPLICATE", tr("{0} ya es una seccion de los campos: elige otro nombre.", name))
        }
        if (existing.any { it.name.equals(name, ignoreCase = true) && it.id != id }) {
            throw ClientesFieldException(HttpStatusCode.Conflict, "SECTION_DUPLICATE", tr("Ya existe la seccion {0}.", name))
        }
        val plain = request.nameTranslations?.filterKeys { it in I18n.Languages && it != I18n.Source }?.mapValues { it.value.trim() }?.filterValues { it.isNotEmpty() }
        return ClientesFieldSectionInput(name, resolved?.translations ?: plain, resolved?.untranslated == true)
    }

    /** Creates ([id] null, at the end) or renames a custom section; logs it. */
    fun save(tenant: Connection, id: UUID?, input: ClientesFieldSectionInput, existing: List<ClientesFieldSection>, actor: ActivityActor): ClientesFieldSection = ClientesLog.atomically(tenant) {
        val before = id?.let { wanted -> existing.firstOrNull { it.id == wanted } }
        val saved = write(tenant, id, input, existing)
        val summary = if (before == null) "Creo la seccion de campos ${saved.name} de clientes." else "Modifico la seccion de campos ${saved.name} de clientes."
        val changes = if (before == null) ActivityChanges.created(values(saved), labels) else ActivityChanges.diff(values(before), values(saved), labels)
        if (before == null || changes.isNotEmpty()) {
            ClientesLog.record(tenant, actor, ClientesLog.Section, saved.id, saved.name, if (before == null) ActivityActions.Created else ActivityActions.Updated, summary, changes)
        }
        saved
    }

    private fun values(section: ClientesFieldSection) = mapOf(
        "name" to section.name,
        "translations" to section.translations.entries.joinToString("; ") { "${it.key}: ${it.value}" }.ifEmpty { null },
    )

    private fun write(tenant: Connection, id: UUID?, input: ClientesFieldSectionInput, existing: List<ClientesFieldSection>): ClientesFieldSection {
        if (id == null) {
            if (existing.count { !it.isSystem } >= MaxCustomSections) {
                throw ClientesFieldException(HttpStatusCode.Conflict, "SECTION_LIMIT", tr("Se admiten hasta {0} secciones propias.", MaxCustomSections))
            }
            val section = ClientesFieldSection(UUID.randomUUID(), input.name, (existing.maxOfOrNull { it.position } ?: -1) + 1, translations = input.translations.orEmpty())
            tenant.prepareStatement("INSERT INTO customer_field_sections (id, name, position, name_translations) VALUES (?, ?, ?, CAST(? AS jsonb))").use { insert ->
                insert.setObject(1, section.id)
                insert.setString(2, section.name)
                insert.setInt(3, section.position)
                insert.setString(4, ClientesFields.textsJson(section.translations))
                insert.executeUpdate()
            }
            return section
        }
        val current = existing.firstOrNull { it.id == id } ?: throw ClientesFieldException(HttpStatusCode.NotFound, "SECTION_NOT_FOUND", tr("Esa seccion ya no existe."))
        if (current.isSystem) throw ClientesFieldException(HttpStatusCode.Conflict, "SECTION_FIXED", tr("{0} es una seccion fija: no se renombra.", tr(current.name)))
        val translations = input.translations ?: current.translations
        tenant.prepareStatement("UPDATE customer_field_sections SET name = ?, name_translations = CAST(? AS jsonb) WHERE id = ?").use { update ->
            update.setString(1, input.name)
            update.setString(2, ClientesFields.textsJson(translations))
            update.setObject(3, id)
            update.executeUpdate()
        }
        return current.copy(name = input.name, translations = translations)
    }

    /**
     * Deletes a custom section; its fields move to "Datos del cliente" (the database moves them: trigger of V014). The system section cannot be
     * deleted. False when the section does not exist.
     */
    fun delete(tenant: Connection, id: UUID, actor: ActivityActor): Boolean = ClientesLog.atomically(tenant) {
        val section = find(tenant, id) ?: return@atomically false
        if (section.isSystem) throw ClientesFieldException(HttpStatusCode.Conflict, "SECTION_FIXED", tr("{0} es una seccion fija: no se elimina.", tr(section.name)))
        val moved = counts(tenant)[id] ?: 0
        val removed = tenant.prepareStatement("DELETE FROM customer_field_sections WHERE id = ? AND system_key IS NULL").use { it.setObject(1, id); it.executeUpdate() == 1 }
        if (removed) {
            ClientesLog.record(
                tenant, actor, ClientesLog.Section, section.id, section.name, ActivityActions.Deleted,
                "Borro la seccion de campos ${section.name} de clientes ($moved campos pasan a $CustomerName).", ActivityChanges.deleted(values(section), labels),
            )
        }
        removed
    }

    /**
     * The sections after moving [id] one place up or down, or null when it cannot move: "Datos del cliente" never moves, nothing goes before it,
     * and the first or last section has nowhere to go. Positions are renumbered 0..n-1 in the new order.
     */
    fun reorder(sections: List<ClientesFieldSection>, id: UUID, up: Boolean): List<ClientesFieldSection>? {
        val order = sorted(sections)
        val index = order.indexOfFirst { it.id == id }
        if (index <= 0 || order[index].systemKey == Customer) return null
        val target = if (up) index - 1 else index + 1
        if (target < 1 || target > order.lastIndex) return null
        val moved = order.toMutableList().also { it[index] = order[target]; it[target] = order[index] }
        return moved.mapIndexed { position, section -> section.copy(position = position) }
    }

    /** Moves a section and writes the new positions (only the ones that changed). False when it cannot move. */
    fun move(tenant: Connection, sections: List<ClientesFieldSection>, id: UUID, up: Boolean, actor: ActivityActor): Boolean {
        val moved = reorder(sections, id, up) ?: return false
        val before = sections.associate { it.id to it.position }
        ClientesLog.atomically(tenant) {
            tenant.prepareStatement("UPDATE customer_field_sections SET position = ? WHERE id = ?").use { update ->
                moved.filter { before[it.id] != it.position }.forEach {
                    update.setInt(1, it.position)
                    update.setObject(2, it.id)
                    update.addBatch()
                }
                update.executeBatch()
            }
            val name = sections.firstOrNull { it.id == id }?.name.orEmpty()
            ClientesLog.record(
                tenant, actor, ClientesLog.Section, id, name, ActivityActions.Updated, "Movio la seccion de campos $name ${if (up) "hacia arriba" else "hacia abajo"}.",
                listOf(ActivityChange("order", "Orden", sorted(sections).joinToString(", ") { it.name }, moved.joinToString(", ") { it.name })),
            )
        }
        return true
    }
}
