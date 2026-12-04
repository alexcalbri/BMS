package com.ideasdeveloper.bms.ui

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Colores con nombre para etiquetas y estados (la app los traduce a su paleta clara/oscura; desconocido = gris). */
object UiLabelColor {
    const val Gray = "gray"
    const val Blue = "blue"
    const val Navy = "navy"
    const val Purple = "purple"
    const val Pink = "pink"
    const val Red = "red"
    const val Orange = "orange"
    const val Yellow = "yellow"
    const val Lime = "lime"
    const val Green = "green"
    const val Teal = "teal"
    const val Brown = "brown"
    val all = listOf(Gray, Blue, Navy, Purple, Pink, Red, Orange, Yellow, Lime, Green, Teal, Brown)

    /** Color por defecto de cada UiTone, para modulos que solo tienen tonos (p. ej. StageTone). */
    fun ofTone(tone: String?): String = when (tone) {
        UiTone.Info -> Blue
        UiTone.Success -> Green
        UiTone.Warning -> Orange
        UiTone.Danger -> Red
        else -> Gray
    }
}

/** Persona de una celda o tarjeta: la app dibuja un avatar con [initials] y un color estable derivado de [id]. */
@Serializable
data class UiPerson(val id: String, val name: String, val initials: String)

object UiColumnKind {
    /** Texto (la primera columna suele ser el nombre y fija al hacer scroll). */
    const val Text = "text"

    /** Bloque de color a toda la celda (color + text); editable con [UiCellEdit]. */
    const val Status = "status"

    /** Avatares (cell.people), maximo 3 y "+n". */
    const val People = "people"

    /** Texto ya formateado por el servidor; cell.tone marca vencido (danger) o proximo (warning). */
    const val Date = "date"

    /** Texto ya formateado, alineado a la derecha. */
    const val Money = "money"
}

/**
 * Edicion de una celda de estado: al tocarla la app abre un menu con las opciones (de la celda o, si la celda no trae,
 * de la columna) y ejecuta [request] anadiendo [rowParam] = id de fila y [valueParam] = valor elegido.
 */
@Serializable
data class UiCellEdit(
    val request: UiRequest,
    val options: List<UiStatusOption> = emptyList(),
    val rowParam: String = "row",
    val valueParam: String = "value",
)

@Serializable
data class UiStatusOption(val value: String, val label: String, val color: String = UiLabelColor.Gray)

@Serializable
data class UiDataColumn(
    val key: String,
    val label: String,
    val kind: String = UiColumnKind.Text,
    // Ancho en dp; la tabla suma los anchos y hace scroll horizontal si no caben.
    val width: Int = 160,
    // Solo kind=status: como se cambia. Nulo = solo lectura.
    val edit: UiCellEdit? = null,
    // Verdadero en la primera columna (el nombre): no se mueve ni se oculta al reordenar o en pantallas estrechas. Nulo = movible. Core 0.19.0.
    val fixed: Boolean? = null,
) {
    // The shapes packages compiled before [fixed] call (CRM_EXTENSION_API.md 2.5): kept for them, hidden from new code.
    @Deprecated("Kept for packages compiled before fixed existed.", level = DeprecationLevel.HIDDEN)
    constructor(key: String, label: String, kind: String = UiColumnKind.Text, width: Int = 160, edit: UiCellEdit? = null) :
        this(key, label, kind, width, edit, null)

    @Deprecated("Kept for packages compiled before fixed existed.", level = DeprecationLevel.HIDDEN)
    fun copy(key: String = this.key, label: String = this.label, kind: String = this.kind, width: Int = this.width, edit: UiCellEdit? = this.edit): UiDataColumn =
        UiDataColumn(key, label, kind, width, edit, fixed)
}

@Serializable
data class UiDataCell(
    val text: String = "",
    // status: color de fondo (UiLabelColor). text/date: no se usa.
    val color: String? = null,
    // date/text: tono del texto (UiTone), p. ej. danger si vencido.
    val tone: String? = null,
    val people: List<UiPerson> = emptyList(),
    // Pequenas etiquetas junto al texto (p. ej. "Por revisar", "Mencionado").
    val badges: List<UiBadge> = emptyList(),
    // status: opciones propias de esta celda (p. ej. transiciones permitidas); nulo = las de la columna.
    val options: List<UiStatusOption>? = null,
    // status: false = no se puede cambiar esta celda (archivado, solo lectura por mencion).
    val editable: Boolean = true,
)

@Serializable
data class UiDataRow(
    val id: String,
    val cells: Map<String, UiDataCell>,
    // Clic en la fila (fuera de una celda editable), tipicamente UiNavigate al detalle.
    val action: UiAction? = null,
    // Si la fila admite seleccion para las acciones en lote.
    val selectable: Boolean = true,
)

@Serializable
data class UiDataGroup(
    val id: String,
    val title: String,
    val color: String = UiLabelColor.Gray,
    val rows: List<UiDataRow> = emptyList(),
    // Total real del grupo (puede ser mayor que rows.size). Nulo = rows.size.
    val total: Int? = null,
    // Cuando total > rows.size: como pedir mas al servidor (p. ej. UiNavigate filtrando por el grupo).
    val more: UiAction? = null,
    val collapsed: Boolean = false,
    // Piezas a la derecha del titulo (p. ej. boton "Nueva tarea").
    val actions: List<UiNode> = emptyList(),
)

/**
 * Tabla agrupada: grupos plegables con color, columnas tipadas, clic en fila, scroll horizontal, seleccion y acciones en
 * lote (mismo contrato que UiBoard: la app anade "cards" = ids separados por coma y "value"). Cada grupo muestra al
 * principio [pageSize] filas; "Ver mas" muestra las siguientes [pageSize] ya enviadas y, cuando se acaban y el grupo
 * tiene [UiDataGroup.more], ejecuta esa accion. Necesita app 0.16.0: el modulo que la usa sube su minAppVersion.
 *
 * [prefsId] (Core 0.19.0): con valor, la tabla admite que cada usuario reordene columnas y grupos. El modulo declara una clave local
 * estable de la tabla (p. ej. "leads", letras minusculas, cifras y "_"); el Core la antepone con el id del modulo al servir la
 * pantalla ("<modulo>.<clave>"), guarda por usuario el orden elegido (GET/PUT /ui/table-prefs/{prefsId}) y entrega [columns] y
 * [groups] YA ordenados: la columna [UiDataColumn.fixed] siempre primera, el resto segun la preferencia (lo nuevo al final) y el
 * orden de [columns] es la prioridad para ocultar en pantallas estrechas. Nulo = la tabla no se reordena.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("groupedTable")
data class UiGroupedTable(
    val columns: List<UiDataColumn>,
    val groups: List<UiDataGroup>,
    val pageSize: Int = 25,
    val actions: List<UiBoardAction> = emptyList(),
    val emptyText: String = "Sin datos.",
    val prefsId: String? = null,
    @EncodeDefault override val type: String = "groupedTable",
) : UiNode {
    // The shape packages compiled before [prefsId] call (CRM_EXTENSION_API.md 2.5): kept for them, hidden from new code.
    @Deprecated("Kept for packages compiled before prefsId existed.", level = DeprecationLevel.HIDDEN)
    constructor(
        columns: List<UiDataColumn>, groups: List<UiDataGroup>, pageSize: Int = 25, actions: List<UiBoardAction> = emptyList(),
        emptyText: String = "Sin datos.", type: String = "groupedTable",
    ) : this(columns, groups, pageSize, actions, emptyText, null, type)

    @Deprecated("Kept for packages compiled before prefsId existed.", level = DeprecationLevel.HIDDEN)
    fun copy(
        columns: List<UiDataColumn> = this.columns, groups: List<UiDataGroup> = this.groups, pageSize: Int = this.pageSize,
        actions: List<UiBoardAction> = this.actions, emptyText: String = this.emptyText, type: String = this.type,
    ): UiGroupedTable = UiGroupedTable(columns, groups, pageSize, actions, emptyText, prefsId, type)
}
