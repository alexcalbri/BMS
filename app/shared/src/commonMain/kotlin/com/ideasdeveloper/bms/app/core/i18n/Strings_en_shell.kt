package com.ideasdeveloper.bms.app.core.i18n

// Catalogo ingles de la barra lateral de navegacion. La clave es el texto fuente en espanol, tal como se escribe en tr("...").
internal fun englishShellPart(): Map<String, String> = mapOf(
    "Inicio" to "Home",
    "Bienvenido. Elige una funcion en el menu para empezar." to "Welcome. Pick a function from the menu to get started.",
    "No se pudo cargar el menu." to "Could not load the menu.",
    "Desplegado" to "Expanded",
    "Plegado" to "Collapsed",
    "Abrir el menu" to "Open the menu",
    "Cerrar el menu" to "Close the menu",
    "Ordenar" to "Sort",
    "Ordenar la tabla" to "Arrange the table",
    "La primera columna no se mueve. El orden de las columnas es su prioridad: en pantallas estrechas se ocultan las ultimas." to "The first column does not move. The column order is their priority: on narrow screens the last ones are hidden.",
    "Columnas" to "Columns",
    "Grupos" to "Groups",
    "Subir {0}" to "Move {0} up",
    "Bajar {0}" to "Move {0} down",
    "Restablecer" to "Reset",
    "Al guardar se usara el orden por defecto." to "On saving, the default order will be used.",
    "Este host no puede guardar el orden de la tabla." to "This host cannot save the table order.",
    "No se pudo guardar el orden de la tabla." to "Could not save the table order.",
)
