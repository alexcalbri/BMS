package com.ideasdeveloper.bms.app.features.customers.ui

import com.ideasdeveloper.bms.app.core.i18n.AppLanguage
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.features.modules.data.CustomerFieldResponse
import com.ideasdeveloper.bms.app.features.modules.data.CustomerFieldSectionResponse

// Los campos de un cliente agrupados por su seccion. [title] ya viene en el idioma de quien mira (lo manda el servidor): no se traduce aqui.
internal data class CustomerFieldGroup(val sectionId: String?, val title: String?, val fields: List<CustomerFieldResponse>)

/**
 * Agrupa [fields] por seccion, en el orden de [sections] y con los campos en el orden recibido dentro de cada una. Una seccion sin campos no
 * sale. Un campo cuya seccion no esta en la lista (un servidor antiguo no manda secciones) va en un ultimo grupo sin titulo: la lista plana de
 * antes, sin un bloque inventado.
 */
internal fun groupCustomerFields(fields: List<CustomerFieldResponse>, sections: List<CustomerFieldSectionResponse>): List<CustomerFieldGroup> {
    val known = sections.map { it.id }.toSet()
    val groups = sections.mapNotNull { section ->
        fields.filter { it.sectionId == section.id }.takeIf { it.isNotEmpty() }?.let { CustomerFieldGroup(section.id, section.name, it) }
    }
    val loose = fields.filter { it.sectionId !in known }
    return if (loose.isEmpty()) groups else groups + CustomerFieldGroup(null, null, loose)
}

// Idioma "otro" del editor: el que no es el de la interfaz entre espanol (base) e ingles. La persona escribe en el suyo y, si quiere, en este.
internal fun otherFieldLanguage(current: String = AppLanguage.current): String = if (current == "es") "en" else "es"

// Texto del campo "nombre en el otro idioma" (el espanol es el idioma base de la empresa).
internal fun otherLanguageLabel(other: String): String = if (other == "es") tr("Nombre en español (idioma base, opcional)") else tr("Nombre en inglés (opcional)")

/** El nombre que ya hay en [other] para precargar el editor: el base para "es", la traduccion escrita para los demas. */
internal fun existingOtherName(field: CustomerFieldResponse, other: String): String =
    if (other == "es") field.baseLabel.ifBlank { field.label } else field.labelTranslations[other].orEmpty()

internal fun existingOtherName(section: CustomerFieldSectionResponse, other: String): String =
    if (other == "es") section.baseName.ifBlank { section.name } else section.translations[other].orEmpty()

// El nombre en el otro idioma solo viaja si la persona escribio algo.
internal fun otherNames(other: String, text: String): Map<String, String>? = text.trim().takeIf { it.isNotEmpty() }?.let { mapOf(other to it) }
