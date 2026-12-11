// Piezas comunes de las pantallas del Punto de venta: los ids y titulos de las pantallas, el menu segun los permisos, el marco de cada pantalla,
// los borradores de un formulario rechazado y las ayudas para armar formularios (etiquetas sin repetir, colores con nombre, solicitudes al modulo).
// Las pantallas son funciones puras: reciben los datos ya cargados y devuelven la UiScreen; cada archivo de pantallas carga lo suyo.

package com.ideasdeveloper.bms.modules.pos.screens

import com.ideasdeveloper.bms.modules.pos.api.PosModule
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.numbering.ModuleDocumentNumbers
import com.ideasdeveloper.bms.server.storage.ModuleFiles
import com.ideasdeveloper.bms.ui.UiLabelColor
import com.ideasdeveloper.bms.ui.UiNavItem
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiNavigation
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiRequest
import com.ideasdeveloper.bms.ui.UiScreen
import com.ideasdeveloper.bms.ui.UiText
import com.ideasdeveloper.bms.ui.UiTextStyle
import com.ideasdeveloper.bms.ui.UiTone
import java.util.UUID

/** Lo que una operacion necesita de la peticion ademas de la base: los archivos del modulo en la empresa y el numerador de series. */
class PosContext(val files: ModuleFiles, val numbers: ModuleDocumentNumbers)

/** Lo que tecleo la persona en el formulario [form] cuando se rechazo: al volver a dibujar la pantalla el formulario conserva sus valores. */
class PosDraft(val form: String, val values: Map<String, String>)

/** La pantalla que sigue a una operacion: su id, sus parametros, el aviso y, si se rechazo, el borrador. */
class PosOutcome(val screen: String, val params: Map<String, String> = emptyMap(), val notice: UiNotice? = null, val draft: PosDraft? = null)

object PosScreens {
    // ── Rutas ──

    const val UiRoute = "/modules/pos/ui"
    const val CatalogRoute = "/modules/pos/catalog"
    const val SettingsRoute = "/modules/pos/settings"
    const val ImagesRoute = "/modules/pos/images"

    // ── Pantallas ──

    private val Titles = mapOf(
        "home" to msg("Inicio"),
        "catalog" to msg("Catalogo"),
        "product" to msg("Producto"),
        "categories" to msg("Categorias"),
        "category" to msg("Categoria"),
        "modifiers" to msg("Modificadores"),
        "group" to msg("Grupo de modificadores"),
        "general" to msg("Moneda y recibo"),
        "taxes" to msg("Impuestos"),
        "tax-rate" to msg("Impuesto"),
        "stations" to msg("Estaciones de preparacion"),
        "series" to msg("Numeracion"),
        "printing" to msg("Impresion"),
    )

    val Screens: Set<String> = Titles.keys

    // Las pantallas de ajustes piden pos.settings.manage; editar una categoria, pos.catalog.manage; las demas, pos.view.
    private val SettingsScreens = listOf("general", "taxes", "tax-rate", "stations", "series", "printing")

    fun isScreen(id: String): Boolean = id in Screens

    fun title(screen: String): String = Titles[screen]?.let { tr(it) } ?: tr(PosModule.displayName)

    /** Si quien tiene los permisos de [can] puede abrir [screen]. */
    fun canOpen(screen: String, can: (String) -> Boolean): Boolean = when (screen) {
        in SettingsScreens -> can(PosModule.SettingsManage)
        "category" -> can(PosModule.CatalogManage)
        else -> can(PosModule.View)
    }

    // ── Menu ──

    /** Una entrada del menu del modulo; [children] cuelgan de ella (un nivel). */
    class Section(val id: String, val label: String, val children: List<Section> = emptyList())

    /** Las entradas del menu que [can] permite: nada sin pos.view; Ajustes solo con pos.settings.manage. */
    fun menu(can: (String) -> Boolean): List<Section> {
        if (!can(PosModule.View)) return emptyList()
        val settings = if (can(PosModule.SettingsManage)) {
            listOf(Section("settings", tr("Ajustes"), listOf("general", "taxes", "stations", "series", "printing").map { Section(it, title(it)) }))
        } else {
            emptyList()
        }
        return listOf("home", "catalog", "categories", "modifiers").map { Section(it, title(it)) } + settings
    }

    /** Las entradas del menu como la app las dibuja: una con hijas abre la primera de ellas. */
    fun navItems(can: (String) -> Boolean): List<UiNavItem> = menu(can).map { section ->
        UiNavItem(section.id, section.label, UiNavigate(section.children.firstOrNull()?.id ?: section.id), section.children.takeIf { it.isNotEmpty() }?.map { UiNavItem(it.id, it.label, UiNavigate(it.id)) })
    }

    // La entrada del menu que queda marcada en una pantalla que no esta en el menu.
    private fun selectedOf(screen: String) = when (screen) {
        "product" -> "catalog"
        "category" -> "categories"
        "group" -> "modifiers"
        "tax-rate" -> "taxes"
        else -> screen
    }

    // ── Marco ──

    /** La pantalla [title] con el menu del modulo, el aviso y el titulo grande delante del [body]. */
    fun frame(can: (String) -> Boolean, selected: String, title: String, notice: UiNotice?, body: List<UiNode>) = UiScreen(
        title = title,
        navigation = UiNavigation(title = tr(PosModule.displayName), items = navItems(can), selected = selectedOf(selected)),
        notice = notice,
        body = listOf<UiNode>(UiText(title, UiTextStyle.Title)) + body,
    )

    // ── Formularios ──

    /** Los valores de [form]: los del [draft] si el borrador es de ese formulario; si no, los de [base]. */
    fun values(draft: PosDraft?, form: String, base: Map<String, String>): Map<String, String> = if (draft != null && draft.form == form) draft.values else base

    /** Una solicitud al modulo: la ruta de [route] con la operacion [op] (`/modules/pos/catalog/<op>`), sus parametros y, si lleva formulario, su [formId]. */
    fun request(route: String, op: String, params: Map<String, String> = emptyMap(), formId: String? = null, confirm: String? = null) =
        UiRequest("$route/$op", params = params, confirm = confirm, formId = formId)

    /** Etiqueta -> id de cada elemento, sin repetir etiquetas (dos con el mismo nombre quedan "Nombre" y "Nombre [2]"); la misma funcion resuelve la eleccion al guardar. */
    fun <T> labelled(items: List<Pair<T, String>>): LinkedHashMap<String, T> {
        val result = LinkedHashMap<String, T>()
        items.forEach { (item, name) ->
            var label = name
            var n = 2
            while (label in result) label = "$name [${n++}]"
            result[label] = item
        }
        return result
    }

    /** La etiqueta de [id] en [labels] (el reverso de [labelled]), o vacio. */
    fun <T> labelOf(labels: Map<String, T>, id: T?): String = labels.entries.firstOrNull { it.value == id }?.key.orEmpty()

    // ── Colores ──

    // Nombres en castellano de los colores con nombre del Core (lo que se elige) y el color que guardan.
    private val Colors = linkedMapOf(
        msg("Gris") to UiLabelColor.Gray, msg("Azul") to UiLabelColor.Blue, msg("Azul marino") to UiLabelColor.Navy, msg("Morado") to UiLabelColor.Purple,
        msg("Rosa") to UiLabelColor.Pink, msg("Rojo") to UiLabelColor.Red, msg("Naranja") to UiLabelColor.Orange, msg("Amarillo") to UiLabelColor.Yellow,
        msg("Lima") to UiLabelColor.Lime, msg("Verde") to UiLabelColor.Green, msg("Turquesa") to UiLabelColor.Teal, msg("Cafe") to UiLabelColor.Brown,
    )

    /** Los nombres de color que se ofrecen, en orden (la primera opcion es "sin color"). */
    fun colorNames(): List<String> = listOf(NoColor) + Colors.keys

    /** El nombre elegido -> el color con nombre del Core, o nulo para "sin color". */
    fun colorOf(name: String): String? = Colors[name]

    /** El nombre en castellano de un color guardado. */
    fun colorName(color: String?): String = Colors.entries.firstOrNull { it.value == color }?.key ?: NoColor

    /** La opcion de "sin color". */
    val NoColor: String get() = msg("Sin color")

    // ── Ayudas ──

    fun uuid(text: String?): UUID? = text?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { UUID.fromString(it) }.getOrNull() }

    fun success(text: String) = UiNotice(text, UiTone.Success)

    fun danger(text: String) = UiNotice(text, UiTone.Danger)
}
