// Pantallas del catalogo del Punto de venta: la tabla de productos por categoria, el producto con sus variantes e imagen, las categorias y los grupos de modificadores.
// Todo con piezas genericas de UI; el precio se muestra con o sin impuesto segun el ajuste de la empresa y, cuando una tasa no se cobra hoy, con "Hoy se cobra".
// Quien no puede administrar el catalogo ve los mismos datos sin botones de guardar (el permiso se vuelve a comprobar en el servidor al guardar).

package com.ideasdeveloper.bms.modules.pos.screens

import com.ideasdeveloper.bms.modules.pos.api.Actor
import com.ideasdeveloper.bms.modules.pos.api.PosModule
import com.ideasdeveloper.bms.modules.pos.api.PosValidationException
import com.ideasdeveloper.bms.modules.pos.catalog.PosCatalogService
import com.ideasdeveloper.bms.modules.pos.catalog.PosCategory
import com.ideasdeveloper.bms.modules.pos.catalog.PosModifierGroup
import com.ideasdeveloper.bms.modules.pos.catalog.PosPricing
import com.ideasdeveloper.bms.modules.pos.catalog.PosProduct
import com.ideasdeveloper.bms.modules.pos.catalog.PosProductListing
import com.ideasdeveloper.bms.modules.pos.catalog.ProductFilter
import com.ideasdeveloper.bms.modules.pos.settings.PosSettings
import com.ideasdeveloper.bms.modules.pos.settings.PosSettingsService
import com.ideasdeveloper.bms.modules.pos.settings.PosTaxService
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.money.Money
import com.ideasdeveloper.bms.server.money.TaxRateRef
import com.ideasdeveloper.bms.ui.UiBadge
import com.ideasdeveloper.bms.ui.UiButton
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiCellEdit
import com.ideasdeveloper.bms.ui.UiColumnKind
import com.ideasdeveloper.bms.ui.UiDataCell
import com.ideasdeveloper.bms.ui.UiDataColumn
import com.ideasdeveloper.bms.ui.UiDataGroup
import com.ideasdeveloper.bms.ui.UiDataRow
import com.ideasdeveloper.bms.ui.UiField
import com.ideasdeveloper.bms.ui.UiFieldValues
import com.ideasdeveloper.bms.ui.UiFileRef
import com.ideasdeveloper.bms.ui.UiFiles
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiGroupedTable
import com.ideasdeveloper.bms.ui.UiImage
import com.ideasdeveloper.bms.ui.UiLabelColor
import com.ideasdeveloper.bms.ui.UiList
import com.ideasdeveloper.bms.ui.UiListItem
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiRow
import com.ideasdeveloper.bms.ui.UiScreen
import com.ideasdeveloper.bms.ui.UiStatusOption
import com.ideasdeveloper.bms.ui.UiText
import com.ideasdeveloper.bms.ui.UiTextStyle
import com.ideasdeveloper.bms.ui.UiTone
import java.math.BigDecimal
import java.sql.Connection
import java.util.UUID

object PosCatalogScreens {
    // Productos que cabe mostrar en la tabla (el tope de PosCatalogService.listProducts); mas alla se filtra.
    private const val TableLimit = 500

    /** El valor de la celda de disponibilidad: lo que la app manda de vuelta al elegir una opcion. */
    const val Available = "available"
    const val SoldOut = "soldout"

    // ── Entrada ──

    /** Arma [screen] con los datos de la empresa de [tenant] para [actor]. Un id invalido o ajeno lanza [PosValidationException]. */
    fun build(tenant: Connection, actor: Actor, screen: String, params: Map<String, String>, notice: UiNotice? = null, draft: PosDraft? = null): UiScreen = when (screen) {
        "catalog" -> catalog(tenant, actor, params, notice)
        "product" -> product(tenant, actor, params, notice, draft)
        "categories" -> categories(tenant, actor, notice, draft)
        "category" -> category(tenant, actor, params, notice, draft)
        "modifiers" -> modifiers(tenant, actor, notice, draft)
        "group" -> group(tenant, actor, params, notice, draft)
        else -> throw PosValidationException(tr("Seccion no encontrada."))
    }

    // ── Catalogo ──

    private fun catalog(tenant: Connection, actor: Actor, params: Map<String, String>, notice: UiNotice?): UiScreen {
        val settings = PosSettingsService.settings(tenant)
        val categories = PosCatalogService.listCategories(tenant, actor, includeArchived = true)
        val active = categories.filter { it.active }
        val labels = PosScreens.labelled(active.map { it.id to it.name })
        val search = params["search"].orEmpty().trim().take(60)
        val categoryId = labels[params["category"].orEmpty()]
        val unavailable = params["unavailable"] == "true"
        val archived = params["archived"] == "true"
        val filtered = search.isNotEmpty() || categoryId != null || unavailable
        val listings = PosCatalogService.listProducts(tenant, actor, ProductFilter(categoryId, search, archived, unavailable, TableLimit))
        val canManage = actor.can(PosModule.CatalogManage)
        val canAvailability = actor.can(PosModule.CatalogAvailability) || canManage
        // The filters travel with every change so the table comes back as it was.
        val keep = buildMap {
            if (search.isNotEmpty()) put("search", search)
            params["category"]?.takeIf { categoryId != null }?.let { put("category", it) }
            if (unavailable) put("unavailable", "true")
            if (archived) put("archived", "true")
        }
        val byCategory = listings.groupBy { it.product.categoryId }
        val shown = (categories.filter { it.active && (!filtered || byCategory[it.id].orEmpty().isNotEmpty()) } + categories.filter { !it.active && byCategory[it.id].orEmpty().isNotEmpty() })
            .filter { categoryId == null || it.id == categoryId }

        val edit = UiCellEdit(
            request = PosScreens.request(PosScreens.CatalogRoute, "product-availability", keep),
            options = listOf(UiStatusOption(Available, tr("Disponible"), UiLabelColor.Green), UiStatusOption(SoldOut, tr("Agotado"), UiLabelColor.Red)),
            rowParam = "product",
            valueParam = "value",
        )
        val table = UiGroupedTable(
            columns = listOf(
                UiDataColumn("name", tr("Producto"), UiColumnKind.Text, 240, fixed = true),
                UiDataColumn("sku", tr("SKU"), UiColumnKind.Text, 110),
                UiDataColumn("price", priceLabel(settings), UiColumnKind.Money, 190),
                UiDataColumn("status", tr("Disponibilidad"), UiColumnKind.Status, 140, edit = if (canAvailability) edit else null),
            ),
            groups = shown.map { category ->
                UiDataGroup(
                    id = category.id.toString(),
                    title = if (category.active) category.name else tr("{0} (archivada)", category.name),
                    color = category.labelColor ?: UiLabelColor.Gray,
                    rows = byCategory[category.id].orEmpty().map { row(it, settings, canAvailability) },
                    actions = if (canManage && category.active) listOf(UiButton(tr("Nuevo producto"), UiNavigate("product", mapOf("category" to category.id.toString())), style = "secondary")) else emptyList(),
                )
            },
            pageSize = 50,
            emptyText = tr("No hay productos con esos filtros."),
            prefsId = "catalog",
        )
        val filters = UiForm(
            "filters",
            listOf(
                UiField("search", tr("Buscar"), placeholder = tr("Nombre, nombre corto o SKU")),
                UiField("category", tr("Categoria"), type = "dropdown", options = listOf(msg("Todas")) + labels.keys),
                UiField("unavailable", tr("Solo agotados"), type = "boolean"),
                UiField("archived", tr("Ver archivados"), type = "boolean"),
            ),
            mapOf("search" to search, "category" to (params["category"]?.takeIf { categoryId != null } ?: msg("Todas")), "unavailable" to unavailable.toString(), "archived" to archived.toString()),
            submit = UiButton(tr("Filtrar"), UiNavigate("catalog", formId = "filters"), style = "secondary"),
        )
        val body = buildList<UiNode> {
            add(UiCard(listOf(filters), title = tr("Filtros"), actions = if (canManage) listOf(UiButton(tr("Nuevo producto"), UiNavigate("product"))) else emptyList(), collapsible = true, expanded = filtered))
            if (listings.size >= TableLimit) add(UiText(tr("Se muestran los primeros {0} productos: usa los filtros para ver los demas.", TableLimit), UiTextStyle.Caption, UiTone.Warning))
            add(table)
        }
        return PosScreens.frame(actor::can, "catalog", PosScreens.title("catalog"), notice, body)
    }

    private fun row(listing: PosProductListing, settings: PosSettings, canAvailability: Boolean): UiDataRow {
        val product = listing.product
        val activeVariants = product.variants.count { it.active }
        val badges = buildList {
            if (product.openPrice) add(UiBadge(tr("Precio abierto"), UiTone.Info))
            if (activeVariants > 0) add(UiBadge(tr("{0} variantes", activeVariants), UiTone.Neutral))
        }
        val price = when {
            product.openPrice -> tr("Abierto")
            listing.differs -> tr("{0} (hoy {1})", money(listing.normalPrice, settings.currency), money(listing.todayPrice, settings.currency))
            else -> money(listing.normalPrice, settings.currency)
        }
        val status = when {
            !product.active -> UiDataCell(tr("Archivado"), UiLabelColor.Gray, editable = false)
            product.available -> UiDataCell(tr("Disponible"), UiLabelColor.Green, editable = canAvailability)
            else -> UiDataCell(tr("Agotado"), UiLabelColor.Red, editable = canAvailability)
        }
        return UiDataRow(
            id = product.id.toString(),
            cells = mapOf(
                "name" to UiDataCell(product.name, badges = badges),
                "sku" to UiDataCell(product.sku.orEmpty()),
                "price" to UiDataCell(price, tone = if (listing.differs && !product.openPrice) UiTone.Warning else null),
                "status" to status,
            ),
            action = UiNavigate("product", mapOf("id" to product.id.toString())),
            selectable = false,
        )
    }

    // ── Producto ──

    // ── Opciones del formulario del producto ──

    /** Lo que se puede elegir en el formulario de un producto: etiqueta -> id; la misma funcion arma las etiquetas al mostrar y al guardar. */
    class Choices(val categories: Map<String, UUID>, val stations: Map<String, UUID>, val rates: Map<String, UUID>, val groups: Map<String, UUID>, val rateList: List<com.ideasdeveloper.bms.modules.pos.settings.PosTaxRate>)

    fun choices(tenant: Connection, actor: Actor, current: PosProduct?): Choices {
        val categories = PosCatalogService.listCategories(tenant, actor, includeArchived = true).filter { it.active || it.id == current?.categoryId }
        val stations = PosSettingsService.listStations(tenant, includeInactive = true).filter { it.active || it.id == current?.prepStationId }
        val rates = PosTaxService.listRates(tenant)
        val groups = PosCatalogService.listModifierGroups(tenant, actor, includeArchived = true).filter { it.active || it.id in current?.modifierGroupIds.orEmpty() }
        return Choices(
            PosScreens.labelled(categories.map { it.id to it.name }), PosScreens.labelled(stations.map { it.id to it.name }),
            PosScreens.labelled(rates.map { it.id to it.name }), PosScreens.labelled(groups.map { it.id to it.name }), rates,
        )
    }

    private fun product(tenant: Connection, actor: Actor, params: Map<String, String>, notice: UiNotice?, draft: PosDraft?): UiScreen {
        val id = params["id"]?.takeIf { it.isNotBlank() }?.let { PosScreens.uuid(it) ?: throw PosValidationException(tr("El producto no existe.")) }
        val settings = PosSettingsService.settings(tenant)
        val canManage = actor.can(PosModule.CatalogManage)
        val canAvailability = actor.can(PosModule.CatalogAvailability) || canManage
        val listing = id?.let { PosCatalogService.productListing(tenant, actor, it) }
        val current = listing?.product
        val choices = choices(tenant, actor, current)
        val categoryLabels = choices.categories
        val stationLabels = choices.stations
        val rates = choices.rateList
        val rateLabels = choices.rates
        val groupLabels = choices.groups
        val noStation = msg("(Como la categoria)")
        val preselected = PosScreens.uuid(params["category"])?.takeIf { it in categoryLabels.values }

        val base = mapOf(
            "category" to PosScreens.labelOf(categoryLabels, current?.categoryId ?: preselected),
            "name" to current?.name.orEmpty(),
            "shortName" to current?.shortName.orEmpty(),
            "description" to current?.description.orEmpty(),
            "sku" to current?.sku.orEmpty(),
            "price" to (listing?.normalPrice?.toPlainString() ?: ""),
            "openPrice" to (current?.openPrice ?: false).toString(),
            "station" to (PosScreens.labelOf(stationLabels, current?.prepStationId).ifEmpty { noStation }),
            "taxes" to UiFieldValues.options((current?.taxRateIds ?: rates.filter { it.isDefault }.map { it.id }).map { PosScreens.labelOf(rateLabels, it) }.filter { it.isNotEmpty() }),
            "groups" to UiFieldValues.options((current?.modifierGroupIds.orEmpty()).map { PosScreens.labelOf(groupLabels, it) }.filter { it.isNotEmpty() }),
            "image" to UiFieldValues.files(if (current?.imageRef != null) listOf(UiFileRef(current.id.toString(), tr("Imagen"))) else emptyList()),
        )
        val readOnly = !canManage
        val general = tr("General")
        val taxesSection = tr("Impuestos")
        val modifiersSection = tr("Modificadores")
        val imageSection = tr("Imagen")
        val fields = buildList {
            add(UiField("category", tr("Categoria"), type = "dropdown", required = true, readOnly = readOnly, options = categoryLabels.keys.toList(), section = general))
            add(UiField("name", tr("Nombre"), required = true, readOnly = readOnly, section = general))
            add(UiField("shortName", tr("Nombre corto"), readOnly = readOnly, help = tr("Lo que sale en el boton y en la comanda."), section = general))
            add(UiField("description", tr("Descripcion"), type = "textarea", readOnly = readOnly, section = general))
            add(UiField("sku", tr("SKU"), readOnly = readOnly, section = general))
            add(UiField("price", priceLabel(settings), type = "number", readOnly = readOnly, help = tr("Con precio abierto se pide al vender."), section = general))
            add(UiField("openPrice", tr("Precio abierto"), type = "boolean", readOnly = readOnly, section = general))
            add(UiField("station", tr("Estacion de preparacion"), type = "dropdown", readOnly = readOnly, options = listOf(noStation) + stationLabels.keys, help = tr("Donde sale la comanda de este producto."), section = general))
            add(UiField("taxes", tr("Impuestos"), type = "dropdown", multiple = true, readOnly = readOnly, options = rateLabels.keys.toList(), help = tr("Las tasas normales del producto; una tasa apagada hoy no se cobra pero sigue aqui."), section = taxesSection))
            add(UiField("groups", tr("Grupos de modificadores"), type = "dropdown", multiple = true, readOnly = readOnly, options = groupLabels.keys.toList(), section = modifiersSection))
            if (current != null && canManage) {
                add(
                    UiField(
                        "image", tr("Imagen del producto"), type = "files", help = tr("JPEG, PNG o WebP de hasta 1 MB. La imagen se guarda al subirla."), section = imageSection,
                        files = UiFiles(upload = "${PosScreens.ImagesRoute}/upload?product=${current.id}", download = PosScreens.ImagesRoute, folders = false, maxFileBytes = ImageMaxBytes),
                    ),
                )
            }
        }
        val form = UiForm(
            "product", fields, PosScreens.values(draft, "product", base),
            submit = if (canManage) UiButton(tr("Guardar producto"), PosScreens.request(PosScreens.CatalogRoute, "product-save", idParam("id", id), "product")) else null,
            collapsibleSections = true,
            openSections = listOf(general, taxesSection),
        )
        val title = current?.name ?: tr("Nuevo producto")
        val body = buildList<UiNode> {
            add(UiRow(listOf(UiButton(tr("Volver al catalogo"), UiNavigate("catalog"), style = "secondary"))))
            if (current != null) {
                if (!current.active) add(UiText(tr("Este producto esta archivado: no se ofrece en las ventas."), tone = UiTone.Warning))
                if (listing.differs) {
                    add(UiText(tr("Precio normal {0}. Hoy se cobra {1}: una tasa del producto esta apagada o exonerada.", money(listing.normalPrice, settings.currency), money(listing.todayPrice, settings.currency)), tone = UiTone.Warning))
                }
                if (current.imageRef != null) add(UiImage("${PosScreens.ImagesRoute}/${current.id}", height = 160, description = current.name))
            }
            add(form)
            if (current != null) {
                add(statusCard(current, canAvailability, canManage))
                add(variantsCard(current, rates.filter { it.id in current.taxRateIds }.map { TaxRateRef(it.code, it.name, it.percent) }, settings, canManage, draft))
            }
        }
        return PosScreens.frame(actor::can, "product", title, notice, body)
    }

    // Disponibilidad y archivo del producto (la disponibilidad la cambia quien tiene pos.catalog.availability; archivar, quien administra).
    private fun statusCard(product: PosProduct, canAvailability: Boolean, canManage: Boolean): UiNode {
        val back = mapOf("product" to product.id.toString(), "back" to "product")
        val buttons = buildList<UiNode> {
            if (canAvailability && product.active) {
                add(
                    if (product.available) {
                        UiButton(tr("Marcar agotado"), PosScreens.request(PosScreens.CatalogRoute, "product-availability", back + ("value" to SoldOut)), style = "secondary")
                    } else {
                        UiButton(tr("Marcar disponible"), PosScreens.request(PosScreens.CatalogRoute, "product-availability", back + ("value" to Available)))
                    },
                )
            }
            if (canManage) {
                add(
                    if (product.active) {
                        UiButton(tr("Archivar"), PosScreens.request(PosScreens.CatalogRoute, "product-archive", mapOf("id" to product.id.toString(), "archived" to "true"), confirm = tr("El producto deja de ofrecerse en las ventas; las ventas ya hechas no cambian. Continuar?")), style = "danger")
                    } else {
                        UiButton(tr("Restaurar"), PosScreens.request(PosScreens.CatalogRoute, "product-archive", mapOf("id" to product.id.toString(), "archived" to "false")))
                    },
                )
            }
        }
        val state = if (!product.active) tr("Archivado") else if (product.available) tr("Disponible") else tr("Agotado")
        return UiCard(listOf(UiText(state, tone = if (product.active && product.available) UiTone.Success else UiTone.Warning), UiRow(buttons)), title = tr("Estado"))
    }

    // Las variantes: cada una con su formulario; si hay variantes activas la venta pide elegir una.
    private fun variantsCard(product: PosProduct, normal: List<TaxRateRef>, settings: PosSettings, canManage: Boolean, draft: PosDraft?): UiNode {
        val label = priceLabel(settings)
        val activeVariants = product.variants.filter { it.active }
        val children = buildList<UiNode> {
            add(UiText(tr("Con variantes activas la venta pide elegir una; su precio reemplaza al del producto."), UiTextStyle.Caption))
            activeVariants.forEach { variant ->
                val form = "variant-${variant.id}"
                val shown = PosPricing.shownPrice(variant.priceNet, normal, settings.pricesIncludeTax, settings.currency).toPlainString()
                val params = mapOf("product" to product.id.toString(), "id" to variant.id.toString())
                add(
                    UiCard(
                        listOf(
                            UiForm(
                                form, listOf(UiField("name", tr("Nombre"), required = true, readOnly = !canManage), UiField("price", label, type = "number", readOnly = !canManage)),
                                PosScreens.values(draft, form, mapOf("name" to variant.name, "price" to shown)),
                                submit = if (canManage) UiButton(tr("Guardar"), PosScreens.request(PosScreens.CatalogRoute, "variant-save", params, form), style = "secondary") else null,
                            ),
                        ) + if (canManage) listOf<UiNode>(UiRow(listOf(UiButton(tr("Archivar"), PosScreens.request(PosScreens.CatalogRoute, "variant-archive", params + ("archived" to "true")), style = "danger")))) else emptyList(),
                        title = variant.name,
                    ),
                )
            }
            product.variants.filter { !it.active }.forEach { variant ->
                add(
                    UiRow(
                        listOf<UiNode>(UiText(tr("{0} (archivada)", variant.name), tone = UiTone.Warning)) +
                            if (canManage) listOf(UiButton(tr("Restaurar"), PosScreens.request(PosScreens.CatalogRoute, "variant-archive", mapOf("product" to product.id.toString(), "id" to variant.id.toString(), "archived" to "false")), style = "secondary")) else emptyList(),
                    ),
                )
            }
            if (canManage) {
                add(
                    UiForm(
                        "variant-new", listOf(UiField("name", tr("Nueva variante"), required = true), UiField("price", label, type = "number")),
                        PosScreens.values(draft, "variant-new", emptyMap()),
                        submit = UiButton(tr("Agregar variante"), PosScreens.request(PosScreens.CatalogRoute, "variant-save", mapOf("product" to product.id.toString()), "variant-new"), style = "secondary"),
                    ),
                )
            }
        }
        return UiCard(children, title = tr("Variantes"), collapsible = true, expanded = activeVariants.isNotEmpty() || draft?.form == "variant-new")
    }

    // ── Categorias ──

    private fun categories(tenant: Connection, actor: Actor, notice: UiNotice?, draft: PosDraft?): UiScreen {
        val canManage = actor.can(PosModule.CatalogManage)
        val all = PosCatalogService.listCategories(tenant, actor, includeArchived = true)
        val stations = PosSettingsService.listStations(tenant).associateBy { it.id }
        val stationLabels = PosScreens.labelled(PosSettingsService.listStations(tenant, includeInactive = false).map { it.id to it.name })
        val active = all.filter { it.active }
        val body = buildList<UiNode> {
            if (canManage) add(newCategoryCard(stationLabels.keys.toList(), draft))
            add(UiText(tr("El orden de aqui es el de los botones del punto de venta."), UiTextStyle.Caption))
            active.forEachIndexed { index, category ->
                val params = mapOf("id" to category.id.toString())
                val station = category.prepStationId?.let { stations[it]?.name }
                add(
                    UiCard(
                        buildList {
                            add(UiText(listOfNotNull(PosScreens.colorName(category.labelColor).takeIf { category.labelColor != null }, station?.let { tr("Estacion: {0}", it) }).joinToString(" · ").ifEmpty { tr("Sin color ni estacion") }, UiTextStyle.Caption))
                            if (canManage) {
                                add(
                                    UiRow(
                                        buildList {
                                            add(UiButton(tr("Subir"), PosScreens.request(PosScreens.CatalogRoute, "category-move", params + ("dir" to "up")), style = "secondary", enabled = index > 0))
                                            add(UiButton(tr("Bajar"), PosScreens.request(PosScreens.CatalogRoute, "category-move", params + ("dir" to "down")), style = "secondary", enabled = index < active.lastIndex))
                                            add(UiButton(tr("Editar"), UiNavigate("category", params), style = "secondary"))
                                            add(UiButton(tr("Archivar"), PosScreens.request(PosScreens.CatalogRoute, "category-archive", params + ("archived" to "true"), confirm = tr("La categoria deja de mostrarse. Debe estar sin productos activos. Continuar?")), style = "danger"))
                                        },
                                    ),
                                )
                            }
                        },
                        title = category.name,
                    ),
                )
            }
            val archived = all.filter { !it.active }
            if (archived.isNotEmpty()) {
                add(
                    UiCard(
                        archived.map { category ->
                            UiRow(
                                listOf<UiNode>(UiText(category.name)) +
                                    if (canManage) listOf(UiButton(tr("Restaurar"), PosScreens.request(PosScreens.CatalogRoute, "category-archive", mapOf("id" to category.id.toString(), "archived" to "false")), style = "secondary")) else emptyList(),
                            )
                        },
                        title = tr("Archivadas"), collapsible = true, expanded = false,
                    ),
                )
            }
        }
        return PosScreens.frame(actor::can, "categories", PosScreens.title("categories"), notice, body)
    }

    private fun newCategoryCard(stationOptions: List<String>, draft: PosDraft?): UiNode = UiCard(
        listOf(
            UiForm(
                "category-new", categoryFields(stationOptions), PosScreens.values(draft, "category-new", mapOf("color" to PosScreens.NoColor, "station" to msg("(Sin estacion)"))),
                submit = UiButton(tr("Agregar categoria"), PosScreens.request(PosScreens.CatalogRoute, "category-save", formId = "category-new")),
            ),
        ),
        title = tr("Nueva categoria"), collapsible = true, expanded = draft?.form == "category-new",
    )

    private fun categoryFields(stationOptions: List<String>) = listOf(
        UiField("name", tr("Nombre"), required = true),
        UiField("color", tr("Color"), type = "dropdown", options = PosScreens.colorNames()),
        UiField("station", tr("Estacion de preparacion"), type = "dropdown", options = listOf(msg("(Sin estacion)")) + stationOptions, help = tr("Los productos de la categoria salen en la comanda de esta estacion, salvo que el producto tenga la suya.")),
    )

    private fun category(tenant: Connection, actor: Actor, params: Map<String, String>, notice: UiNotice?, draft: PosDraft?): UiScreen {
        val id = PosScreens.uuid(params["id"]) ?: throw PosValidationException(tr("La categoria no existe."))
        val category = PosCatalogService.listCategories(tenant, actor, includeArchived = true).firstOrNull { it.id == id } ?: throw PosValidationException(tr("La categoria no existe."))
        val stations = PosSettingsService.listStations(tenant).filter { it.active || it.id == category.prepStationId }
        val stationLabels = PosScreens.labelled(stations.map { it.id to it.name })
        val base = mapOf("name" to category.name, "color" to PosScreens.colorName(category.labelColor), "station" to (PosScreens.labelOf(stationLabels, category.prepStationId).ifEmpty { msg("(Sin estacion)") }))
        val form = UiForm(
            "category", categoryFields(stationLabels.keys.toList()), PosScreens.values(draft, "category", base),
            submit = UiButton(tr("Guardar categoria"), PosScreens.request(PosScreens.CatalogRoute, "category-save", mapOf("id" to id.toString()), "category")),
        )
        return PosScreens.frame(actor::can, "category", category.name, notice, listOf(UiRow(listOf(UiButton(tr("Volver a las categorias"), UiNavigate("categories"), style = "secondary"))), form))
    }

    // ── Modificadores ──

    private fun modifiers(tenant: Connection, actor: Actor, notice: UiNotice?, draft: PosDraft?): UiScreen {
        val canManage = actor.can(PosModule.CatalogManage)
        val groups = PosCatalogService.listModifierGroups(tenant, actor, includeArchived = true)
        val items = groups.sortedByDescending { it.active }.map { group ->
            UiListItem(
                title = group.name,
                subtitle = tr("{0} modificadores", group.modifiers.count { it.active }) + " · " + selectionText(group),
                badges = buildList {
                    if (!group.active) add(UiBadge(tr("Archivado"), UiTone.Warning))
                    if (group.minSelect > 0) add(UiBadge(tr("Obligatorio"), UiTone.Info))
                    if (group.modifiers.any { it.active && !it.available }) add(UiBadge(tr("Hay agotados"), UiTone.Danger))
                },
                action = UiNavigate("group", mapOf("id" to group.id.toString())),
            )
        }
        val body = buildList<UiNode> {
            if (canManage) {
                add(
                    UiCard(
                        listOf(
                            UiForm(
                                "group-new", groupFields(withModifiers = true), PosScreens.values(draft, "group-new", mapOf("min" to "0")),
                                submit = UiButton(tr("Crear grupo"), PosScreens.request(PosScreens.CatalogRoute, "group-save", formId = "group-new")),
                            ),
                        ),
                        title = tr("Nuevo grupo"), collapsible = true, expanded = draft?.form == "group-new",
                    ),
                )
            }
            add(UiList(items, emptyText = tr("Todavia no hay grupos de modificadores.")))
        }
        return PosScreens.frame(actor::can, "modifiers", PosScreens.title("modifiers"), notice, body)
    }

    private fun groupFields(withModifiers: Boolean) = buildList {
        add(UiField("name", tr("Nombre"), required = true))
        add(UiField("min", tr("Minimo a elegir"), type = "number", help = tr("0 = opcional.")))
        add(UiField("max", tr("Maximo a elegir"), type = "number", help = tr("Vacio = sin tope.")))
        if (withModifiers) add(UiField("modifiers", tr("Modificadores"), type = "textarea", help = tr("Uno por linea: nombre, o nombre; diferencia de precio. Ejemplo: Queso extra; 1.00")))
    }

    private fun group(tenant: Connection, actor: Actor, params: Map<String, String>, notice: UiNotice?, draft: PosDraft?): UiScreen {
        val id = PosScreens.uuid(params["id"]) ?: throw PosValidationException(tr("El grupo de modificadores no existe."))
        val group = PosCatalogService.modifierGroup(tenant, actor, id) ?: throw PosValidationException(tr("El grupo de modificadores no existe."))
        val canManage = actor.can(PosModule.CatalogManage)
        val canAvailability = actor.can(PosModule.CatalogAvailability) || canManage
        val settings = PosSettingsService.settings(tenant)
        val defaultRate = PosTaxService.listRates(tenant).filter { it.isDefault }.map { TaxRateRef(it.code, it.name, it.percent) }
        val label = if (settings.pricesIncludeTax) tr("Diferencia de precio (con impuesto)") else tr("Diferencia de precio (sin impuesto)")
        val groupForm = UiForm(
            "group", groupFields(withModifiers = false).map { if (canManage) it else it.copy(readOnly = true) },
            PosScreens.values(draft, "group", mapOf("name" to group.name, "min" to group.minSelect.toString(), "max" to (group.maxSelect?.toString() ?: ""))),
            submit = if (canManage) UiButton(tr("Guardar grupo"), PosScreens.request(PosScreens.CatalogRoute, "group-save", mapOf("id" to id.toString()), "group")) else null,
        )
        val modifierCards = group.modifiers.filter { it.active }.map { modifier ->
            val form = "modifier-${modifier.id}"
            val params2 = mapOf("group" to id.toString(), "id" to modifier.id.toString())
            val shown = PosPricing.shownPrice(modifier.priceDeltaNet, defaultRate, settings.pricesIncludeTax, settings.currency).toPlainString()
            UiCard(
                listOf<UiNode>(
                    UiForm(
                        form, listOf(UiField("name", tr("Nombre"), required = true, readOnly = !canManage), UiField("price", label, type = "number", readOnly = !canManage)),
                        PosScreens.values(draft, form, mapOf("name" to modifier.name, "price" to shown)),
                        submit = if (canManage) UiButton(tr("Guardar"), PosScreens.request(PosScreens.CatalogRoute, "modifier-save", params2, form), style = "secondary") else null,
                    ),
                    UiRow(
                        buildList {
                            if (canAvailability) {
                                add(
                                    if (modifier.available) {
                                        UiButton(tr("Marcar agotado"), PosScreens.request(PosScreens.CatalogRoute, "modifier-availability", params2 + ("value" to SoldOut)), style = "secondary")
                                    } else {
                                        UiButton(tr("Marcar disponible"), PosScreens.request(PosScreens.CatalogRoute, "modifier-availability", params2 + ("value" to Available)))
                                    },
                                )
                            }
                            if (canManage) add(UiButton(tr("Quitar"), PosScreens.request(PosScreens.CatalogRoute, "modifier-remove", params2, confirm = tr("El modificador se archiva y deja de ofrecerse. Continuar?")), style = "danger"))
                        },
                    ),
                ),
                title = if (modifier.available) modifier.name else tr("{0} (agotado)", modifier.name),
            )
        }
        val body = buildList<UiNode> {
            add(UiRow(listOf(UiButton(tr("Volver a los modificadores"), UiNavigate("modifiers"), style = "secondary"))))
            if (!group.active) add(UiText(tr("Este grupo esta archivado."), tone = UiTone.Warning))
            add(groupForm)
            add(UiCard(modifierCards.ifEmpty { listOf(UiText(tr("Todavia no hay modificadores."), UiTextStyle.Caption)) }, title = tr("Modificadores")))
            if (canManage) {
                add(
                    UiCard(
                        listOf(
                            UiForm(
                                "modifier-new", listOf(UiField("name", tr("Nombre"), required = true), UiField("price", label, type = "number")),
                                PosScreens.values(draft, "modifier-new", emptyMap()),
                                submit = UiButton(tr("Agregar modificador"), PosScreens.request(PosScreens.CatalogRoute, "modifier-save", mapOf("group" to id.toString()), "modifier-new")),
                            ),
                        ),
                        title = tr("Nuevo modificador"),
                    ),
                )
                add(
                    UiRow(
                        listOf(
                            if (group.active) {
                                UiButton(tr("Archivar grupo"), PosScreens.request(PosScreens.CatalogRoute, "group-archive", mapOf("id" to id.toString(), "archived" to "true"), confirm = tr("El grupo deja de ofrecerse en los productos. Continuar?")), style = "danger")
                            } else {
                                UiButton(tr("Restaurar grupo"), PosScreens.request(PosScreens.CatalogRoute, "group-archive", mapOf("id" to id.toString(), "archived" to "false")))
                            },
                        ),
                    ),
                )
            }
        }
        return PosScreens.frame(actor::can, "group", group.name, notice, body)
    }

    private fun selectionText(group: PosModifierGroup): String = when {
        group.minSelect == 0 && group.maxSelect == null -> tr("Opcional")
        group.maxSelect == null -> tr("Elegir al menos {0}", group.minSelect)
        group.minSelect == 0 -> tr("Elegir hasta {0}", group.maxSelect)
        else -> tr("Elegir de {0} a {1}", group.minSelect, group.maxSelect)
    }

    // ── Ayudas privadas ──

    // Las imagenes de producto pesan hasta 1 MB.
    const val ImageMaxBytes = 1_000_000L

    private fun priceLabel(settings: PosSettings) = if (settings.pricesIncludeTax) tr("Precio con impuesto") else tr("Precio sin impuesto")

    private fun money(amount: BigDecimal, currency: String) = Money.format(amount, currency)

    private fun idParam(key: String, id: UUID?): Map<String, String> = if (id == null) emptyMap() else mapOf(key to id.toString())
}
