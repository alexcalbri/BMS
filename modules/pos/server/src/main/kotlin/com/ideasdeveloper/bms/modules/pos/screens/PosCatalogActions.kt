// Operaciones del catalogo que disparan las pantallas del Punto de venta (guardar, archivar, mover, cambiar la disponibilidad).
// Cada una lee el formulario como texto, lo convierte, llama al servicio (que vuelve a comprobar el permiso) y dice que pantalla sigue; si el servicio rechaza,
// la pantalla de origen vuelve a dibujarse con el aviso y lo que la persona habia tecleado.

package com.ideasdeveloper.bms.modules.pos.screens

import com.ideasdeveloper.bms.modules.pos.api.Actor
import com.ideasdeveloper.bms.modules.pos.api.PosModule
import com.ideasdeveloper.bms.modules.pos.api.PosValidationException
import com.ideasdeveloper.bms.modules.pos.catalog.CategoryInput
import com.ideasdeveloper.bms.modules.pos.catalog.ModifierGroupInput
import com.ideasdeveloper.bms.modules.pos.catalog.ModifierInput
import com.ideasdeveloper.bms.modules.pos.catalog.PosCatalogService
import com.ideasdeveloper.bms.modules.pos.catalog.PosModifierGroup
import com.ideasdeveloper.bms.modules.pos.catalog.ProductInput
import com.ideasdeveloper.bms.modules.pos.catalog.VariantInput
import com.ideasdeveloper.bms.modules.pos.settings.PosSettingsService
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.money.Money
import com.ideasdeveloper.bms.server.money.MoneyException
import com.ideasdeveloper.bms.ui.UiFieldValues
import java.math.BigDecimal
import java.sql.Connection
import java.util.UUID

object PosCatalogActions {
    // Las operaciones de disponibilidad piden pos.view y ademas pos.catalog.availability (o administrar); las demas, administrar.
    private val AvailabilityOps = setOf("product-availability", "modifier-availability")
    private val Ops = setOf(
        "category-save", "category-move", "category-archive", "product-save", "product-availability", "product-archive", "variant-save", "variant-archive",
        "group-save", "group-archive", "modifier-save", "modifier-remove", "modifier-availability", "image-remove",
    )

    fun isOperation(op: String) = op in Ops

    /** Si quien tiene los permisos de [can] puede pedir [op]. */
    fun permitted(op: String, can: (String) -> Boolean): Boolean =
        if (op in AvailabilityOps) can(PosModule.View) && (can(PosModule.CatalogAvailability) || can(PosModule.CatalogManage)) else can(PosModule.CatalogManage)

    // ── Entrada ──

    /** Corre [op] con los parametros de la ruta [params] y los valores del formulario [form]; devuelve la pantalla que sigue. */
    fun run(tenant: Connection, actor: Actor, ctx: PosContext, op: String, params: Map<String, String>, form: Map<String, String>): PosOutcome = try {
        execute(tenant, actor, ctx, op, params, form)
    } catch (failure: PosValidationException) {
        val origin = origin(op, params)
        PosOutcome(origin.screen, origin.params, PosScreens.danger(failure.message.orEmpty()), origin.form?.let { PosDraft(it, form) })
    } catch (failure: MoneyException) {
        val origin = origin(op, params)
        PosOutcome(origin.screen, origin.params, PosScreens.danger(failure.message.orEmpty()), origin.form?.let { PosDraft(it, form) })
    }

    private class Origin(val screen: String, val params: Map<String, String>, val form: String?)

    // La pantalla y el formulario de donde sale cada operacion, para volver a ellos si se rechaza.
    private fun origin(op: String, p: Map<String, String>): Origin {
        val id = p["id"]
        return when (op) {
            "category-save" -> if (id == null) Origin("categories", emptyMap(), "category-new") else Origin("category", mapOf("id" to id), "category")
            "category-move", "category-archive" -> Origin("categories", emptyMap(), null)
            "product-save" -> Origin("product", p.filterKeys { it == "id" || it == "category" }, "product")
            "product-availability" -> back(p)
            "product-archive", "image-remove" -> Origin("product", mapOf("id" to (id ?: p["product"].orEmpty())), null)
            "variant-save" -> Origin("product", mapOf("id" to p["product"].orEmpty()), if (id == null) "variant-new" else "variant-$id")
            "variant-archive" -> Origin("product", mapOf("id" to p["product"].orEmpty()), null)
            "group-save" -> if (id == null) Origin("modifiers", emptyMap(), "group-new") else Origin("group", mapOf("id" to id), "group")
            "group-archive" -> Origin("modifiers", emptyMap(), null)
            "modifier-save" -> Origin("group", mapOf("id" to p["group"].orEmpty()), if (id == null) "modifier-new" else "modifier-$id")
            else -> Origin("group", mapOf("id" to p["group"].orEmpty()), null)
        }
    }

    // Tras cambiar la disponibilidad se vuelve a donde se estaba: al producto o a la tabla con sus filtros.
    private fun back(p: Map<String, String>): Origin =
        if (p["back"] == "product") Origin("product", mapOf("id" to p["product"].orEmpty()), null) else Origin("catalog", p.filterKeys { it in FilterKeys }, null)

    private val FilterKeys = setOf("search", "category", "unavailable", "archived")

    // ── Operaciones ──

    private fun execute(tenant: Connection, actor: Actor, ctx: PosContext, op: String, p: Map<String, String>, f: Map<String, String>): PosOutcome = when (op) {
        "category-save" -> saveCategory(tenant, actor, p, f)
        "category-move" -> {
            PosCatalogService.moveCategory(tenant, actor, requireId(p["id"], tr("La categoria no existe.")), up = p["dir"] == "up")
            PosOutcome("categories")
        }
        "category-archive" -> {
            val archived = p["archived"] != "false"
            PosCatalogService.archiveCategory(tenant, actor, requireId(p["id"], tr("La categoria no existe.")), archived)
            PosOutcome("categories", notice = PosScreens.success(if (archived) tr("Categoria archivada.") else tr("Categoria restaurada.")))
        }
        "product-save" -> saveProduct(tenant, actor, ctx, p, f)
        "product-availability" -> {
            val available = p["value"] == PosCatalogScreens.Available
            PosCatalogService.setAvailability(tenant, actor, requireId(p["product"], tr("El producto no existe.")), available)
            val target = back(p)
            PosOutcome(target.screen, target.params, PosScreens.success(if (available) tr("Producto disponible.") else tr("Producto agotado.")))
        }
        "product-archive" -> {
            val archived = p["archived"] != "false"
            val id = requireId(p["id"], tr("El producto no existe."))
            PosCatalogService.archiveProduct(tenant, actor, id, archived)
            PosOutcome("product", mapOf("id" to id.toString()), PosScreens.success(if (archived) tr("Producto archivado.") else tr("Producto restaurado.")))
        }
        "variant-save" -> saveVariant(tenant, actor, p, f)
        "variant-archive" -> {
            val archived = p["archived"] != "false"
            PosCatalogService.archiveVariant(tenant, actor, requireId(p["id"], tr("La variante no existe.")), archived)
            PosOutcome("product", mapOf("id" to p["product"].orEmpty()), PosScreens.success(if (archived) tr("Variante archivada.") else tr("Variante restaurada.")))
        }
        "group-save" -> saveGroup(tenant, actor, p, f)
        "group-archive" -> {
            val archived = p["archived"] != "false"
            val id = requireId(p["id"], tr("El grupo de modificadores no existe."))
            PosCatalogService.archiveModifierGroup(tenant, actor, id, archived)
            PosOutcome("group", mapOf("id" to id.toString()), PosScreens.success(if (archived) tr("Grupo archivado.") else tr("Grupo restaurado.")))
        }
        "modifier-save" -> saveModifier(tenant, actor, p, f)
        "modifier-remove" -> editModifiers(tenant, actor, p) { list -> list.filter { it.id != requireId(p["id"], tr("El modificador no existe.")) } }
        "modifier-availability" -> {
            val available = p["value"] == PosCatalogScreens.Available
            PosCatalogService.setModifierAvailability(tenant, actor, requireId(p["id"], tr("El modificador no existe.")), available)
            PosOutcome("group", mapOf("id" to p["group"].orEmpty()), PosScreens.success(if (available) tr("Modificador disponible.") else tr("Modificador agotado.")))
        }
        "image-remove" -> {
            val id = requireId(p["product"], tr("El producto no existe."))
            PosImages.remove(tenant, actor, ctx, id)
            PosOutcome("product", mapOf("id" to id.toString()), PosScreens.success(tr("Imagen quitada.")))
        }
        else -> throw PosValidationException(tr("Operacion no encontrada."))
    }

    // ── Categorias ──

    private fun saveCategory(tenant: Connection, actor: Actor, p: Map<String, String>, f: Map<String, String>): PosOutcome {
        val id = PosScreens.uuid(p["id"])
        val stations = PosScreens.labelled(PosSettingsService.listStations(tenant, includeInactive = true).map { it.id to it.name })
        val input = CategoryInput(text(f, "name"), PosScreens.colorOf(text(f, "color")), stations[text(f, "station")])
        val saved = PosCatalogService.saveCategory(tenant, actor, input, id)
        return if (id == null) PosOutcome("categories", notice = PosScreens.success(tr("Categoria creada.")))
        else PosOutcome("category", mapOf("id" to saved.id.toString()), PosScreens.success(tr("Categoria guardada.")))
    }

    // ── Productos ──

    private fun saveProduct(tenant: Connection, actor: Actor, ctx: PosContext, p: Map<String, String>, f: Map<String, String>): PosOutcome {
        val id = PosScreens.uuid(p["id"])
        val current = id?.let { PosCatalogService.product(tenant, actor, it) }
        val choices = PosCatalogScreens.choices(tenant, actor, current)
        val settings = PosSettingsService.settings(tenant)
        val categoryId = choices.categories[text(f, "category")] ?: throw PosValidationException(tr("Elige la categoria."))
        val input = ProductInput(
            categoryId = categoryId,
            name = text(f, "name"),
            shortName = text(f, "shortName").ifEmpty { null },
            description = f["description"].orEmpty().trim(),
            sku = text(f, "sku").ifEmpty { null },
            price = amount(f["price"], settings.currency),
            openPrice = f["openPrice"] == "true",
            prepStationId = choices.stations[text(f, "station")],
            taxRateIds = chosen(f["taxes"], choices.rates),
            modifierGroupIds = chosen(f["groups"], choices.groups),
        )
        val saved = PosCatalogService.saveProduct(tenant, actor, input, id)
        // La imagen se sube aparte y se guarda al subirla: aqui solo se quita si la persona vacio el campo.
        if (current?.imageRef != null && f.containsKey("image") && UiFieldValues.files(f["image"].orEmpty()).isEmpty()) PosImages.remove(tenant, actor, ctx, saved.id)
        return PosOutcome("product", mapOf("id" to saved.id.toString()), PosScreens.success(tr("Producto guardado.")))
    }

    private fun saveVariant(tenant: Connection, actor: Actor, p: Map<String, String>, f: Map<String, String>): PosOutcome {
        val productId = requireId(p["product"], tr("El producto no existe."))
        val settings = PosSettingsService.settings(tenant)
        PosCatalogService.saveVariant(tenant, actor, productId, VariantInput(text(f, "name"), amount(f["price"], settings.currency)), PosScreens.uuid(p["id"]))
        return PosOutcome("product", mapOf("id" to productId.toString()), PosScreens.success(tr("Variante guardada.")))
    }

    // ── Modificadores ──

    private fun saveGroup(tenant: Connection, actor: Actor, p: Map<String, String>, f: Map<String, String>): PosOutcome {
        val id = PosScreens.uuid(p["id"])
        val settings = PosSettingsService.settings(tenant)
        val existing = id?.let { gid -> activeModifiers(PosCatalogService.modifierGroup(tenant, actor, gid)) }.orEmpty()
        val typed = if (id == null) parseModifiers(f["modifiers"].orEmpty(), settings.currency) else emptyList()
        val input = ModifierGroupInput(text(f, "name"), integer(f["min"], tr("El minimo no es valido.")) ?: 0, integer(f["max"], tr("El maximo no es valido.")), existing + typed)
        val saved = PosCatalogService.saveModifierGroup(tenant, actor, input, id)
        return PosOutcome("group", mapOf("id" to saved.id.toString()), PosScreens.success(if (id == null) tr("Grupo creado.") else tr("Grupo guardado.")))
    }

    private fun saveModifier(tenant: Connection, actor: Actor, p: Map<String, String>, f: Map<String, String>): PosOutcome {
        val settings = PosSettingsService.settings(tenant)
        val id = PosScreens.uuid(p["id"])
        val name = text(f, "name")
        val delta = amount(f["price"], settings.currency)
        return editModifiers(tenant, actor, p) { list ->
            if (id == null) list + ModifierInput(null, name, delta)
            else list.map { if (it.id == id) ModifierInput(id, name, delta, it.available) else it }
        }
    }

    // Reenvia el grupo con la lista de modificadores cambiada (los que ya existian conservan su precio neto exacto).
    private fun editModifiers(tenant: Connection, actor: Actor, p: Map<String, String>, change: (List<ModifierInput>) -> List<ModifierInput>): PosOutcome {
        val groupId = requireId(p["group"], tr("El grupo de modificadores no existe."))
        val group = PosCatalogService.modifierGroup(tenant, actor, groupId) ?: throw PosValidationException(tr("El grupo de modificadores no existe."))
        PosCatalogService.saveModifierGroup(tenant, actor, ModifierGroupInput(group.name, group.minSelect, group.maxSelect, change(activeModifiers(group))), groupId)
        return PosOutcome("group", mapOf("id" to groupId.toString()), PosScreens.success(tr("Modificadores guardados.")))
    }

    private fun activeModifiers(group: PosModifierGroup?): List<ModifierInput> =
        group?.modifiers.orEmpty().filter { it.active }
            .map { ModifierInput(it.id, it.name, BigDecimal.ZERO, it.available, it.priceDeltaNet) }

    // "Nombre" o "Nombre; precio", uno por linea.
    private fun parseModifiers(text: String, currency: String): List<ModifierInput> =
        text.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
            val cut = line.lastIndexOf(';')
            if (cut < 0) ModifierInput(null, line) else ModifierInput(null, line.substring(0, cut).trim(), amount(line.substring(cut + 1), currency))
        }

    // ── Lectura de valores ──

    private fun text(form: Map<String, String>, key: String) = form[key].orEmpty().trim()

    private fun requireId(text: String?, message: String): UUID = PosScreens.uuid(text) ?: throw PosValidationException(message)

    // Lo tecleado como monto de la moneda (vacio = 0); un monto invalido sale como rechazo del formulario.
    private fun amount(text: String?, currency: String): BigDecimal = try {
        Money.parse(text, currency) ?: BigDecimal.ZERO
    } catch (failure: MoneyException) {
        throw PosValidationException(failure.message.orEmpty())
    }

    private fun integer(text: String?, message: String): Int? {
        val clean = text?.trim().orEmpty()
        if (clean.isEmpty()) return null
        return clean.toIntOrNull()?.takeIf { it in 0..1000 } ?: throw PosValidationException(message)
    }

    // Las opciones elegidas de un desplegable multiple, ya como ids (una etiqueta que no existe se rechaza).
    private fun chosen(value: String?, labels: Map<String, UUID>): List<UUID> =
        UiFieldValues.options(value.orEmpty()).map { labels[it] ?: throw PosValidationException(tr("Una de las opciones elegidas ya no existe.")) }.distinct()
}
