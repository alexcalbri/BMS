package com.ideasdeveloper.bms.server.summaries

/**
 * The summaries a person chose for the main view: the global ids (`<moduleId>.<id>`), in order, kept as one short text in the preferences of the
 * person (ModulePreferences, key [Key], at most [MaxValue] characters), in the company of their session. "-" is a saved empty choice (they
 * want none); no value at all means they have not chosen (the modules' defaults show).
 */
object SummarySelection {
    const val Key = "home.summaries"
    const val MaxIds = 20
    private const val Separator = ","
    private const val Empty = "-"

    // `<moduleId>.<id>`: the module part as module ids are, the local part as ModuleSummaryDefinition.id is.
    val GlobalId = Regex("^[a-z][a-z0-9_-]{0,38}\\.[a-z][a-z0-9_]{0,39}$")

    fun format(ids: List<String>): String = if (ids.isEmpty()) Empty else ids.joinToString(Separator)

    /** The ids saved in [text] (only well-formed ones, without repeats); null when there is nothing saved. */
    fun parse(text: String?): List<String>? {
        if (text.isNullOrEmpty()) return null
        if (text == Empty) return emptyList()
        return text.split(Separator).filter { GlobalId.matches(it) }.distinct()
    }
}
