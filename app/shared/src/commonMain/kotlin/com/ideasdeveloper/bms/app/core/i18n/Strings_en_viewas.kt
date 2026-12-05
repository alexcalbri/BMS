package com.ideasdeveloper.bms.app.core.i18n

// Catalogo ingles de «Ver como otro usuario». La clave es el texto fuente en espanol, tal como se escribe en tr("...").
internal fun englishViewAsPart(): Map<String, String> = mapOf(
    "Ver como otro usuario" to "View as another user",
    "Elige la empresa del usuario al que quieres ver." to "Choose the company of the user you want to view.",
    "Veras la app exactamente como la ve esa persona, solo en lectura y durante un maximo de {0} minutos. No se le avisa." to "You will see the app exactly as that person sees it, read-only and for at most {0} minutes. They are not notified.",
    "No hay resultados." to "No results.",
    "Salir" to "Exit",
    "Viendo como {0} · solo lectura · quedan {1} min" to "Viewing as {0} · read-only · {1} min left",
    "Viendo como {0} · solo lectura · queda menos de 1 min" to "Viewing as {0} · read-only · less than 1 min left",
    "La observación terminó" to "The observation ended",
    "Has vuelto a tu sesion." to "You are back in your own session.",
    "Solo lectura: mientras ves como otro usuario no se pueden hacer cambios" to "Read-only: you cannot make changes while viewing as another user",
    "No disponible mientras ves como otro usuario" to "Not available while viewing as another user",
    "No se pudo cargar la lista de usuarios." to "Could not load the list of users.",
    "No se pudo abrir la vista de ese usuario." to "Could not open the view of that user.",
    "No se pudo comprobar la vista." to "Could not check the view.",
    "La sesion ya no esta activa." to "The session is no longer active.",
    "Ya estas viendo como otro usuario." to "You are already viewing as another user.",
    "El servidor no admite ver como otro usuario." to "The server does not support viewing as another user.",
)
