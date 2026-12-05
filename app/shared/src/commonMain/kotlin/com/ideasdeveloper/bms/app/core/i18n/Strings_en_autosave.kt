package com.ideasdeveloper.bms.app.core.i18n

// Catalogo ingles del guardado automatico de formularios. La clave es el texto fuente en espanol, tal como se escribe en tr("...").
internal fun englishAutosavePart(): Map<String, String> = mapOf(
    "Guardando…" to "Saving…",
    "Guardado" to "Saved",
    "Faltan: {0}" to "Missing: {0}",
    "Revisa: {0}" to "Check: {0}",
    "Sin conexión: se guardará al volver" to "Offline: it will save when you are back online",
    "{0} lo cambió otra persona: quedó «{1}»" to "{0} was changed by someone else: it is now “{1}”",
    "Solo lectura" to "Read-only",
    "Ese registro ya no esta disponible." to "That record is no longer available.",
    "No se pudo guardar." to "Could not save.",
    "No se pudo guardar. ¿Salir y perder los cambios?" to "Could not save. Leave and lose the changes?",
    "Salir sin guardar" to "Leave without saving",
    "Quedarme" to "Stay",
    "¿Descartar lo escrito?" to "Discard what you typed?",
    "Descartar" to "Discard",
    "Seguir editando" to "Keep editing",
)
