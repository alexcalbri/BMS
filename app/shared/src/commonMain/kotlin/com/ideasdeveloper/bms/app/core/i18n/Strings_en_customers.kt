package com.ideasdeveloper.bms.app.core.i18n

// Catalogo ingles de los campos de Clientes y sus secciones. La clave es el texto fuente en espanol, tal como se escribe en tr("...").
internal fun englishCustomersPart(): Map<String, String> = mapOf(
    "Secciones de los campos" to "Field sections",
    "Los campos se muestran en la ficha agrupados por sección." to "Fields are shown in the customer form grouped by section.",
    "1 campo" to "1 field",
    "{0} campos" to "{0} fields",
    "Nombre de la sección" to "Section name",
    "Sección guardada." to "Section saved.",
    "Sección movida." to "Section moved.",
    "Sección eliminada. Sus campos pasaron a la sección de datos del cliente." to "Section deleted. Its fields moved to the customer details section.",
    "Sección creada." to "Section created.",
    "Nueva sección" to "New section",
    "Crear sección" to "Create section",
    "Sección" to "Section",
    "Subir" to "Move up",
    "Bajar" to "Move down",
    "Nombre del campo" to "Field name",
    "Nombre del campo, ej: Dirección" to "Field name, e.g. Address",
    "Nombre en español (idioma base, opcional)" to "Name in Spanish (base language, optional)",
    "Nombre en inglés (opcional)" to "Name in English (optional)",
    "Clave (opcional, se genera del nombre)" to "Key (optional, made from the name)",
    "Nuevo campo" to "New field",
    "Campo guardado." to "Field saved.",
    "Campo eliminado. Los valores de los clientes se conservan." to "Field deleted. The values already saved in the customers are kept.",
    "No se pudo guardar el cambio." to "The change could not be saved.",
    "Guardado en español" to "Saved in Spanish",
)
