package com.ideasdeveloper.bms.modules.crm.leads

/**
 * Joins the "updated" rows the history of a lead gets while it is edited with the automatic save (one row per saved field would flood it):
 * the body of each row is lines "Label: before -> after" (plus plain lines such as "Mensaje modificado"). Pure.
 */
object CrmHistoryMerge {
    private val change = Regex("^(.+?): (.*) -> (.*)$")

    private sealed interface Line {
        data class Changed(val label: String, val before: String, val after: String) : Line
        data class Plain(val text: String) : Line
    }

    private const val Arrow = " -> "

    // A line with more than one arrow after its label ("Notas: a -> b -> c") cannot be split into before and after (the arrow can be part of either value):
    // it is kept as it is, never merged.
    private fun parse(body: String): List<Line> = body.lines().filter { it.isNotBlank() }.map { line ->
        change.matchEntire(line)?.takeIf { (it.groupValues[2] + Arrow + it.groupValues[3]).split(Arrow).size == 2 }
            ?.let { Line.Changed(it.groupValues[1], it.groupValues[2], it.groupValues[3]) } ?: Line.Plain(line)
    }

    /**
     * The body that replaces [previous] once [latest] is saved: for each label the oldest "before" and the newest "after" (the order of first appearance);
     * a line whose value went back to the original disappears; a plain line is kept once. Null when nothing is left: the row is deleted.
     */
    fun merge(previous: String, latest: String): String? {
        val changed = LinkedHashMap<String, Line.Changed>()
        val plain = LinkedHashSet<String>()
        (parse(previous) + parse(latest)).forEach { line ->
            when (line) {
                is Line.Plain -> plain += line.text
                is Line.Changed -> changed[line.label] = changed[line.label]?.copy(after = line.after) ?: line
            }
        }
        val lines = changed.values.filter { it.before != it.after }.map { "${it.label}: ${it.before} -> ${it.after}" } + plain
        return lines.joinToString("\n").ifEmpty { null }
    }
}
