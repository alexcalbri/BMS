package com.ideasdeveloper.bms.server.tableprefs

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * What a user chose for one grouped table (UiGroupedTable with a prefsId, Core 0.19.0): the keys of its columns and the ids of its groups
 * in the order they want. Empty lists mean "the default order". It is only an order: the table decides what exists.
 */
@Serializable
data class TablePrefs(val columns: List<String> = emptyList(), val groups: List<String> = emptyList()) {
    val isEmpty: Boolean get() = columns.isEmpty() && groups.isEmpty()
}

object TablePrefsRules {
    const val MaxColumns = 60
    const val MaxGroups = 200
    const val MaxText = 80

    // Tables a user can have a preference for (a stale table is overwritten or removed with the user).
    const val MaxTablesPerUser = 100

    // The id the Core gives a table: "<module>.<local key>". At most 80 characters.
    val PrefsId = Regex("^[a-z][a-z0-9_]{0,38}\\.[a-z][a-z0-9_]{0,39}$")

    // What a module writes in UiGroupedTable.prefsId: only its own key of the table.
    val LocalKey = Regex("^[a-z][a-z0-9_]{0,39}$")

    // Column keys and group ids: letters, digits and a few separators (stage ids are UUIDs, column keys are words with ":" for extras).
    private val Item = Regex("^[A-Za-z0-9][A-Za-z0-9_.:\\-]{0,79}$")

    /** Whether [prefs] fit the limits and carry only safe characters. */
    fun valid(prefs: TablePrefs): Boolean =
        prefs.columns.size <= MaxColumns && prefs.groups.size <= MaxGroups &&
            prefs.columns.all { Item.matches(it) } && prefs.groups.all { Item.matches(it) }
}

/**
 * The order a table is served in: [fixed] items first (in their default order), then the ones the user ordered (unknown keys are
 * ignored, a key repeated counts once), then everything new in its default order.
 */
internal fun <T> orderedBy(defaults: List<T>, preferred: List<String>, keyOf: (T) -> String, fixed: (T) -> Boolean = { false }): List<T> {
    val rank = HashMap<String, Int>()
    preferred.forEachIndexed { index, key -> rank.putIfAbsent(key, index) }
    val (pinned, movable) = defaults.partition(fixed)
    val (chosen, rest) = movable.partition { keyOf(it) in rank }
    return pinned + chosen.sortedBy { rank.getValue(keyOf(it)) } + rest
}

/**
 * The JSON of a served screen with every groupedTable that has a prefsId rewritten: the id gets the module's prefix and the columns and
 * groups come in the user's order. [prefsOf] receives the final ids and answers the saved preferences of the user. Anything that is not
 * such a table is returned as it is, so a screen without them is never touched.
 */
internal object TablePrefsApply {
    /** Local keys of the tables of [element] that ask for preferences (valid ones only). */
    fun localKeys(element: JsonElement): Set<String> = buildSet { collect(element, this) }

    private fun collect(element: JsonElement, into: MutableSet<String>) {
        when (element) {
            is JsonObject -> {
                if (isTable(element)) element.localKey()?.let { into += it }
                element.values.forEach { collect(it, into) }
            }
            is JsonArray -> element.forEach { collect(it, into) }
            else -> Unit
        }
    }

    fun rewrite(element: JsonElement, moduleId: String, prefsOf: (String) -> TablePrefs?): JsonElement = when (element) {
        is JsonObject -> {
            val mapped = JsonObject(element.mapValues { (_, child) -> rewrite(child, moduleId, prefsOf) })
            if (isTable(element)) table(mapped, moduleId, prefsOf) else mapped
        }
        is JsonArray -> JsonArray(element.map { rewrite(it, moduleId, prefsOf) })
        else -> element
    }

    private fun isTable(node: JsonObject) = (node["type"] as? JsonPrimitive)?.contentOrNull == "groupedTable" && node.containsKey("prefsId")

    private fun JsonObject.localKey(): String? = (this["prefsId"] as? JsonPrimitive)?.contentOrNull?.takeIf { TablePrefsRules.LocalKey.matches(it) }

    private fun table(node: JsonObject, moduleId: String, prefsOf: (String) -> TablePrefs?): JsonObject {
        val local = node.localKey()
        // A key that is not valid is dropped: the table is served as it is, with no way to reorder it.
        if (local == null) return JsonObject(node - "prefsId")
        val id = "$moduleId.$local"
        if (!TablePrefsRules.PrefsId.matches(id)) return JsonObject(node - "prefsId")
        val prefs = prefsOf(id) ?: TablePrefs()
        val result = LinkedHashMap(node)
        result["prefsId"] = JsonPrimitive(id)
        (node["columns"] as? JsonArray)?.let { columns ->
            result["columns"] = JsonArray(orderedBy(columns, prefs.columns, { keyOf(it, "key") }, { fixedOf(it) }))
        }
        (node["groups"] as? JsonArray)?.let { groups ->
            result["groups"] = JsonArray(orderedBy(groups, prefs.groups, { keyOf(it, "id") }))
        }
        return JsonObject(result)
    }

    private fun keyOf(element: JsonElement, name: String): String = ((element as? JsonObject)?.get(name) as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun fixedOf(element: JsonElement): Boolean = ((element as? JsonObject)?.get("fixed") as? JsonPrimitive)?.contentOrNull == "true"
}
