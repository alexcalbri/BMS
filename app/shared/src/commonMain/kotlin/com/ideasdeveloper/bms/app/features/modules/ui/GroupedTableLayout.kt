package com.ideasdeveloper.bms.app.features.modules.ui

import com.ideasdeveloper.bms.ui.UiColumnKind
import com.ideasdeveloper.bms.ui.UiDataColumn

// Reparto de ancho de la tabla agrupada (sin Compose): que columnas caben y cuanto mide cada una.

internal const val NarrowViewportDp = 600
internal const val MinFirstColumnDp = 120
internal const val MinTextColumnDp = 100
private const val MinColumnDp = 56

// Cuanto crece una columna con el espacio que sobra una vez que todas miden su ancho natural: la primera el doble que
// una de texto; estado, fecha, dinero y personas conservan su ancho natural.
private const val FirstGrowth = 2
private const val TextGrowth = 1

/**
 * Columnas que se dibujan y su ancho en dp. [width] es lo que mide la tabla: todo el ancho disponible, salvo que ni las
 * columnas minimas quepan (entonces la tabla se desplaza de lado). [hidden] cuenta las columnas que no caben.
 */
internal class TableColumns(val columns: List<UiDataColumn>, val widths: List<Int>, val width: Int, val hidden: Int)

// La columna fija: la marcada con `fixed` o, si ninguna lo esta (servidor sin el campo), la primera.
internal fun pinnedColumn(columns: List<UiDataColumn>): UiDataColumn? = columns.firstOrNull { it.fixed == true } ?: columns.firstOrNull()

// La fija va siempre delante; el resto conserva el orden en que llego, que es su prioridad.
internal fun orderedColumns(columns: List<UiDataColumn>): List<UiDataColumn> {
    val pinned = pinnedColumn(columns) ?: return columns
    return listOf(pinned) + columns.filter { it !== pinned }
}

private class ColumnSpec(val natural: Int, val min: Int, val growth: Int)

/**
 * Reparte [viewportDp] entre las columnas:
 * 1. El orden en que llegan es la prioridad. Se muestran las primeras cuyos anchos minimos caben juntos; las demas se
 *    ocultan desde el final. La primera (la fija) siempre se muestra.
 * 2. Con lo que sobra de los minimos, cada columna sube hacia su ancho natural (el declarado), a partes proporcionales a
 *    lo que le falta.
 * 3. Con lo que sobra de los naturales, crecen la primera (el doble) y las de texto; el resto conserva su ancho natural.
 * Asi la tabla ocupa todo el ancho, sin hueco a la derecha. En pantallas estrechas la primera columna no pasa de la mitad.
 */
internal fun layoutColumns(columns: List<UiDataColumn>, viewportDp: Int, selectable: Boolean): TableColumns {
    val ordered = orderedColumns(columns)
    if (ordered.isEmpty()) return TableColumns(emptyList(), emptyList(), 0, 0)
    val fixedPart = GroupStripDp + (if (selectable) SelectColumnDp else 0)
    val available = viewportDp - fixedPart
    val specs = ordered.mapIndexed { index, column -> columnSpec(column, index == 0, viewportDp, available) }

    // Las primeras columnas que caben con su ancho minimo.
    var count = 1
    var minSum = specs[0].min
    while (count < specs.size && minSum + specs[count].min <= available) {
        minSum += specs[count].min
        count++
    }
    val shown = specs.take(count)
    val widths = shown.map { it.min }.toMutableList()
    var room = available - minSum
    if (room > 0) {
        // Primero hacia el ancho natural.
        val gaps = shown.map { it.natural - it.min }
        val totalGap = gaps.sum()
        if (totalGap > 0) {
            val give = minOf(room, totalGap)
            var given = 0
            gaps.forEachIndexed { index, gap ->
                val part = (give.toLong() * gap / totalGap).toInt()
                widths[index] += part
                given += part
            }
            // El resto del redondeo, a las columnas que aun no llegan a su natural, en orden.
            var left = give - given
            for (index in widths.indices) {
                if (left == 0) break
                val more = minOf(left, shown[index].natural - widths[index])
                if (more > 0) {
                    widths[index] += more
                    left -= more
                }
            }
            room -= give
        }
        // Despues, el sobrante a la primera y a las de texto.
        if (room > 0) {
            val weights = shown.map { it.growth }
            val totalWeight = weights.sum()
            var given = 0
            weights.forEachIndexed { index, weight ->
                val part = room * weight / totalWeight
                widths[index] += part
                given += part
            }
            widths[0] += room - given
        }
    }
    return TableColumns(ordered.take(count), widths, fixedPart + widths.sum(), ordered.size - count)
}

private fun columnSpec(column: UiDataColumn, first: Boolean, viewportDp: Int, available: Int): ColumnSpec {
    var natural = column.width.coerceAtLeast(MinColumnDp)
    if (first) {
        // En pantallas estrechas la fija no pasa de la mitad de lo que queda, para dejar sitio a las demas.
        if (viewportDp < NarrowViewportDp) natural = minOf(natural, maxOf(MinFirstColumnDp, available / 2))
        return ColumnSpec(natural, minOf(natural, MinFirstColumnDp), FirstGrowth)
    }
    return if (column.kind == UiColumnKind.Text) {
        ColumnSpec(natural, minOf(natural, MinTextColumnDp), TextGrowth)
    } else {
        ColumnSpec(natural, natural, 0)
    }
}
