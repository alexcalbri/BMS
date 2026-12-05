package com.ideasdeveloper.bms.server.auth.application

import com.ideasdeveloper.bms.server.i18n.tr

/** Name and email every user must have (changes are recorded with them; the email gets reset codes). */
object UserProfileRules {
    const val MaxNameLength = 120
    const val MaxEmailLength = 254
    private val emailPattern = Regex("""^[^\s@]+@[^\s@]+\.[^\s@]+$""")

    fun validName(name: String): Boolean = name.trim().length in 2..MaxNameLength && !hasControlCharacters(name)

    fun validEmail(email: String): Boolean = email.trim().let { it.length <= MaxEmailLength && emailPattern.matches(it) && !hasControlCharacters(it) }

    /**
     * Control characters (C0, DEL, C1, line and paragraph separators) are refused in names of users,
     * companies, the server and its workspace: they break audit rows, logs and what other users see.
     */
    fun hasControlCharacters(text: String): Boolean = text.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }

    /**
     * The first problem with a name and email, or null when both are valid. [currentName] is the name the user already has when the
     * profile of an existing user is saved: a reserved name is refused only when the name CHANGES, so a user who already has one (before
     * the packages reserved it) can still save the rest of the profile. [checkReserved] false skips that check for a caller that runs
     * it later with [reservedProblem], once it knows the current name.
     */
    fun problem(name: String, email: String, currentName: String? = null, checkReserved: Boolean = true): String? = when {
        hasControlCharacters(name) -> tr("el nombre no puede tener caracteres de control.")
        !validName(name) -> tr("escribe un nombre de 2 a {0} caracteres.", MaxNameLength)
        checkReserved && reservedProblem(name, currentName) != null -> reservedProblem(name, currentName)
        !validEmail(email) -> tr("escribe un correo válido.")
        else -> null
    }

    /** The problem of a reserved [name], or null when it is not reserved or it is the [currentName] the user already has (unchanged). */
    fun reservedProblem(name: String, currentName: String?): String? = when {
        !reservedName(name) -> null
        currentName != null && sameName(name, currentName) -> null
        // The activity log adds these itself ("Agente de Ana", "Luis (desde el servidor)"): a name may not fake them.
        com.ideasdeveloper.bms.server.activity.ActivityNames.hasOwnMarker(name) ->
            tr("el nombre no puede contener \"Agente de\", \"desde el servidor\", \"Importación (\", \"Automatización\" ni \"Tarea programada\".")
        // The name of one of the log's own actors (the system, an integration a package declared): it would pass for it.
        else -> tr("ese nombre está reservado para una integración o para el sistema; elige otro.")
    }

    private fun sameName(a: String, b: String): Boolean =
        com.ideasdeveloper.bms.server.activity.ActivityNames.reservedKey(a) == com.ideasdeveloper.bms.server.activity.ActivityNames.reservedKey(b)

    /** Whether [name] contains a marker of the activity log (ActivityNames); existing names are only quoted when shown. */
    fun reservedName(name: String): Boolean = com.ideasdeveloper.bms.server.activity.ActivityNames.hasMarker(name)

    fun isComplete(name: String?, email: String?): Boolean = name != null && email != null && validName(name) && validEmail(email)
}
