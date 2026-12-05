package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.modules.crm.fields.CrmFieldTexts

import com.ideasdeveloper.bms.server.i18n.I18n
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import java.sql.Connection
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmField
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException

/**
 * A section of the lead form (table crm_field_sections). The built-in sections have a [systemKey] (V020) and a fixed name; the
 * ones the company creates have none.
 */
data class CrmFieldSection(
    val id: UUID,
    val name: String,
    val position: Int = 0,
    val systemKey: String? = null,
    // What was written or corrected in other languages, by code (V028); [name] is in Spanish, the base language.
    val translations: Map<String, String> = emptyMap(),
) {
    val isSystem get() = systemKey != null
}

/** [translations] null: keep the ones the section has (nothing was said about them); [untranslated]: the name could not be translated to the base language. */
data class CrmFieldSectionInput(val name: String, val translations: Map<String, String>? = null, val untranslated: Boolean = false)

/**
 * Sections of the lead form: the built-in ones (Datos del cliente, Seguimiento, Mensaje y detalles, Documentos) and the company's.
 * Any custom field can be placed in any of them and every field is in one (V029): a field never shows outside the sections. All sections
 * can be reordered except "Datos del cliente", which is always first and is where the fields of a deleted section go. Built-in sections
 * cannot be deleted or renamed.
 */
object CrmFieldSections {
    private const val MaxCustomSections = 30

    const val Customer = "customer"
    const val Followup = "followup"
    const val Message = "message"
    const val Documents = "documents"

    /** The built-in sections in their original order: key and fixed name. */
    val system = listOf(
        Customer to msg("Datos del cliente"),
        Followup to msg("Seguimiento"),
        Message to msg("Mensaje y detalles"),
        Documents to CrmFields.DocumentsLabel,
    )

    // Names a custom section cannot take: the built-in ones and the old name of the first.
    private val reserved = system.map { it.second } + listOf("Contacto")

    fun all(tenant: Connection): List<CrmFieldSection> = tenant.prepareStatement(
        "SELECT id, name, position, system_key, name_translations::text FROM crm_field_sections ORDER BY position, created_at"
    ).use { query ->
        query.executeQuery().use { rows ->
            buildList {
                while (rows.next()) add(CrmFieldSection(rows.getObject(1, UUID::class.java), rows.getString(2), rows.getInt(3), rows.getString(4), CrmFields.parseTexts(rows.getString(5))))
            }
        }
    }

    /** The section with the data of the lead ("Datos del cliente"): where a field goes when it has no section and where the fields of a deleted section go. */
    fun home(sections: List<CrmFieldSection>): CrmFieldSection = sorted(sections).first { it.systemKey == Customer }

    /** Id of the section with the data of the lead in the database (V020 creates it in every company). */
    fun homeId(tenant: Connection): UUID =
        tenant.prepareStatement("SELECT id FROM crm_field_sections WHERE system_key = ?").use { query ->
            query.setString(1, Customer)
            query.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else throw CrmValidationException(tr("Falta la seccion {0} de la ficha.", tr(system.first { it.first == Customer }.second))) }
        }

    /**
     * Every section in the order the form draws them: "Datos del cliente" first whatever its position says, then the rest by
     * position. A built-in section missing from [sections] (a database before V020) is added in its original place.
     */
    fun sorted(sections: List<CrmFieldSection>): List<CrmFieldSection> {
        val full = sections + system.withIndex().filter { (_, entry) -> sections.none { it.systemKey == entry.first } }.map { (index, entry) ->
            CrmFieldSection(UUID.nameUUIDFromBytes("crm-system-section:${entry.first}".toByteArray()), entry.second, index, entry.first)
        }
        return full.sortedWith(compareBy<CrmFieldSection> { it.systemKey != Customer }.thenBy { it.position }.thenBy { it.name.lowercase() })
    }

    /** Key of the form field with the name of a section in [language] ("sectionName" is the one in the language of who writes). */
    fun nameKey(language: String) = "sectionName_$language"

    /**
     * Reads the section form of Configuracion (custom sections only). With [env] the name is what the person wrote in their language and is
     * translated to the base language (see [CrmFieldTexts.resolve]); without it, the name is the base name.
     */
    fun parse(values: Map<String, String>, existing: List<CrmFieldSection>, id: UUID?, env: CrmFieldTexts.Env? = null): CrmFieldSectionInput {
        val written = values["sectionName"].orEmpty().trim()
        if (written.isEmpty()) throw CrmValidationException(tr("Escribe el nombre de la seccion."))
        if (written.length > 60) throw CrmValidationException(tr("El nombre admite hasta 60 caracteres."))
        val current = id?.let { wanted -> existing.firstOrNull { it.id == wanted } }
        val resolved = env?.let { texts ->
            val others = I18n.Languages.filter { it != texts.language }.mapNotNull { language -> values[nameKey(language)]?.let { language to it } }.toMap()
            if (others.values.any { it.trim().length > 60 }) throw CrmValidationException(tr("El nombre admite hasta 60 caracteres."))
            val shown = current?.let { texts.auto(listOf(it.name)).singleOrNull() ?: it.name }
            CrmFieldTexts.resolve(written, others, texts, current?.let { CrmFieldTexts.Existing(it.name, it.translations, shown ?: it.name) }, 60)
        }
        val name = resolved?.base ?: written
        if (reserved.any { it.equals(name, ignoreCase = true) }) throw CrmValidationException(tr("{0} ya es una seccion de la ficha del lead: elige otro nombre.", name))
        if (existing.any { it.name.equals(name, ignoreCase = true) && it.id != id }) throw CrmValidationException(tr("Ya existe la seccion {0}.", name))
        return CrmFieldSectionInput(name, resolved?.translations, resolved?.untranslated == true)
    }

    /** Creates ([id] null, at the end) or renames a custom section. Built-in sections keep their name. */
    fun save(tenant: Connection, id: UUID?, input: CrmFieldSectionInput, existing: List<CrmFieldSection>, actor: com.ideasdeveloper.bms.server.activity.ActivityActor): CrmFieldSection = CrmAudit.atomically(tenant) {
        val saved = write(tenant, id, input, existing)
        CrmAudit.saved(
            tenant, actor, "section", saved.id.toString(), saved.name, "la seccion de campos",
            id?.let { existing.firstOrNull { section -> section.id == it } }?.let(::sectionValues), sectionValues(saved), SectionLabels,
        )
        saved
    }

    private val SectionLabels = mapOf("name" to "Nombre", "translations" to "Traducciones")

    private fun sectionValues(section: CrmFieldSection) = mapOf(
        "name" to section.name,
        "translations" to section.translations.entries.joinToString("; ") { "${it.key}: ${it.value}" }.ifEmpty { null },
    )

    private fun write(tenant: Connection, id: UUID?, input: CrmFieldSectionInput, existing: List<CrmFieldSection>): CrmFieldSection {
        if (id == null) {
            if (existing.count { !it.isSystem } >= MaxCustomSections) throw CrmValidationException(tr("El CRM admite hasta {0} secciones propias.", MaxCustomSections))
            val section = CrmFieldSection(UUID.randomUUID(), input.name, (existing.maxOfOrNull { it.position } ?: -1) + 1, translations = input.translations.orEmpty())
            tenant.prepareStatement("INSERT INTO crm_field_sections (id, name, position, name_translations) VALUES (?, ?, ?, CAST(? AS jsonb))").use { insert ->
                insert.setObject(1, section.id)
                insert.setString(2, section.name)
                insert.setInt(3, section.position)
                insert.setString(4, CrmFields.textsJson(section.translations))
                insert.executeUpdate()
            }
            return section
        }
        val current = existing.firstOrNull { it.id == id } ?: throw CrmValidationException(tr("Esa seccion ya no existe."))
        if (current.isSystem) throw CrmValidationException(tr("{0} es una seccion fija de la ficha: no se renombra.", current.name))
        val translations = input.translations ?: current.translations
        tenant.prepareStatement("UPDATE crm_field_sections SET name = ?, name_translations = CAST(? AS jsonb) WHERE id = ?").use { update ->
            update.setString(1, input.name)
            update.setString(2, CrmFields.textsJson(translations))
            update.setObject(3, id)
            update.executeUpdate()
        }
        return current.copy(name = input.name, translations = translations)
    }

    /** Refuses the built-in sections: they are part of the form. */
    fun checkDeletable(section: CrmFieldSection) {
        if (section.isSystem) throw CrmValidationException(tr("{0} es una seccion fija de la ficha: no se elimina.", section.name))
    }

    /** Deletes a custom section; its fields move to the section with the data of the lead (the foreign key refuses to delete a section that still has fields). */
    fun delete(tenant: Connection, section: CrmFieldSection, actor: com.ideasdeveloper.bms.server.activity.ActivityActor): Boolean {
        checkDeletable(section)
        return CrmAudit.atomically(tenant) {
            // The section is locked first: a field that is being saved into it waits (its foreign key needs the row), so none arrives between moving the
            // fields and deleting the section and none makes the delete fail.
            val exists = tenant.prepareStatement("SELECT 1 FROM crm_field_sections WHERE id = ? AND system_key IS NULL FOR UPDATE").use { lock ->
                lock.setObject(1, section.id)
                lock.executeQuery().use { it.next() }
            }
            if (!exists) return@atomically false
            CrmAudit.removed(tenant, actor, "section", section.id.toString(), section.name, "la seccion de campos", sectionValues(section), SectionLabels)
            tenant.prepareStatement("UPDATE crm_field_definitions SET section_id = ? WHERE section_id = ?").use { move ->
                move.setObject(1, homeId(tenant))
                move.setObject(2, section.id)
                move.executeUpdate()
            }
            tenant.prepareStatement("DELETE FROM crm_field_sections WHERE id = ? AND system_key IS NULL").use { it.setObject(1, section.id); it.executeUpdate() == 1 }
        }
    }

    /**
     * The sections after moving [id] one place up or down, or null when it cannot move: "Datos del cliente" never moves, nothing
     * goes before it, and the first or last section has nowhere to go. Positions are renumbered 0..n-1 in the new order.
     */
    fun reorder(sections: List<CrmFieldSection>, id: UUID, up: Boolean): List<CrmFieldSection>? {
        val order = sorted(sections)
        val index = order.indexOfFirst { it.id == id }
        if (index <= 0 || order[index].systemKey == Customer) return null
        val target = if (up) index - 1 else index + 1
        if (target < 1 || target > order.lastIndex) return null
        val moved = order.toMutableList().also { it[index] = order[target]; it[target] = order[index] }
        return moved.mapIndexed { position, section -> section.copy(position = position) }
    }

    /** Moves a section and writes the new positions (only the sections that changed; the sections of a database before V020 are not written). */
    fun move(tenant: Connection, sections: List<CrmFieldSection>, id: UUID, up: Boolean, actor: com.ideasdeveloper.bms.server.activity.ActivityActor): Boolean {
        val moved = reorder(sections, id, up) ?: return false
        val before = sections.associate { it.id to it.position }
        CrmRepository.transaction(tenant) {
            tenant.prepareStatement("UPDATE crm_field_sections SET position = ? WHERE id = ?").use { update ->
                moved.filter { before[it.id] != null && before[it.id] != it.position }.forEach {
                    update.setInt(1, it.position)
                    update.setObject(2, it.id)
                    update.addBatch()
                }
                update.executeBatch()
            }
            val name = sections.firstOrNull { it.id == id }?.name.orEmpty()
            CrmAudit.record(
                tenant, actor, "section", id.toString(), name, com.ideasdeveloper.bms.server.activity.ActivityActions.Updated, "Movio la seccion de campos $name ${if (up) "hacia arriba" else "hacia abajo"}.",
                listOf(com.ideasdeveloper.bms.server.activity.ActivityChange("order", "Orden", sorted(sections).joinToString(", ") { it.name }, moved.joinToString(", ") { it.name })),
            )
        }
        return true
    }

    /** Base name of the form section a field shows in; a field whose section is missing shows in the data of the lead. */
    fun title(field: CrmField, sections: List<CrmFieldSection>): String = of(field, sections).name

    /** The section a field shows in (the data of the lead when it has none or its section is gone). */
    fun of(field: CrmField, sections: List<CrmFieldSection>): CrmFieldSection = sections.firstOrNull { it.id == field.sectionId } ?: home(sections)

    /** Custom fields in the order of the form: section by section (see [sorted]), each by position. */
    fun ordered(fields: List<CrmField>, sections: List<CrmFieldSection>): List<CrmField> {
        val rank = sorted(sections).withIndex().associate { (index, section) -> section.id to index }
        val home = rank.getValue(home(sections).id)
        return fields.sortedWith(
            compareBy<CrmField> { field -> field.sectionId?.let { rank[it] } ?: home }
                .thenBy { it.position }
                .thenBy { it.label.lowercase() }
        )
    }
}
