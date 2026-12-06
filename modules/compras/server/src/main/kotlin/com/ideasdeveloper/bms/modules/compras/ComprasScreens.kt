package com.ideasdeveloper.bms.modules.compras

import com.ideasdeveloper.bms.server.i18n.localizedFor
import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.texts.RecordTextForm
import com.ideasdeveloper.bms.ui.UiBadge
import com.ideasdeveloper.bms.ui.UiBarChart
import com.ideasdeveloper.bms.ui.UiBoard
import com.ideasdeveloper.bms.ui.UiBoardCard
import com.ideasdeveloper.bms.ui.UiBoardColumn
import com.ideasdeveloper.bms.ui.UiButton
import com.ideasdeveloper.bms.ui.UiCard
import com.ideasdeveloper.bms.ui.UiChartPoint
import com.ideasdeveloper.bms.ui.UiField
import com.ideasdeveloper.bms.ui.UiFieldValues
import com.ideasdeveloper.bms.ui.UiFiles
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiGrid
import com.ideasdeveloper.bms.ui.UiList
import com.ideasdeveloper.bms.ui.UiListItem
import com.ideasdeveloper.bms.ui.UiMetric
import com.ideasdeveloper.bms.ui.UiNavItem
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiNavigation
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiRequest
import com.ideasdeveloper.bms.ui.UiRow
import com.ideasdeveloper.bms.ui.UiScreen
import com.ideasdeveloper.bms.ui.UiStatus
import com.ideasdeveloper.bms.ui.UiTable
import com.ideasdeveloper.bms.ui.UiTableColumn
import com.ideasdeveloper.bms.ui.UiText
import com.ideasdeveloper.bms.ui.UiTextStyle
import com.ideasdeveloper.bms.ui.UiTimeline
import com.ideasdeveloper.bms.ui.UiTimelineEntry
import com.ideasdeveloper.bms.ui.UiTone
import java.math.BigDecimal
import java.sql.Connection
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import com.ideasdeveloper.bms.modules.compras.api.Actor
import com.ideasdeveloper.bms.modules.compras.api.ComprasImportContext
import com.ideasdeveloper.bms.modules.compras.api.ComprasModule
import com.ideasdeveloper.bms.modules.compras.api.Priority
import com.ideasdeveloper.bms.modules.compras.api.RequestStatus

/**
 * Pantallas de Compras con piezas genericas de UI. Los constructores `...Screen` son puros: reciben los datos
 * ya cargados y devuelven la [UiScreen], asi se prueban sin base de datos. [build] carga los datos (JDBC,
 * bloqueante: llamar dentro de withContext(Dispatchers.IO)) y llama al constructor de cada pantalla.
 * El dinero se muestra con [ComprasMoney.format]; solo el grafico de barras convierte a Double.
 */
object ComprasScreens {
    const val UiRoute = "/modules/compras/ui"

    /** Donde la app sube y baja los archivos de los formularios (ver ComprasServerModule). */
    const val FilesRoute = "$UiRoute/files"
    const val All = "Todos"
    const val NoDepartment = "Sin departamento"
    const val PageSize = 50
    const val MaxPageSize = 200
    const val BoardPerColumn = 50
    const val Dot = " · "
    val Files = UiFiles(upload = FilesRoute, download = FilesRoute, maxFileBytes = ComprasAttachments.MaxFileBytes)

    /** Entrada del menu del modulo. */
    data class Section(val id: String, val label: String)

    // ---- Datos ya cargados ----

    data class HomeData(
        val pendingForMe: Int,
        val myOpen: Int,
        val highOpen: Int,
        /** Aprobado este mes por moneda; null si el actor no ve totales. */
        val approvedThisMonth: List<TotalRow>?,
        val recent: List<PurchaseRequest>,
    )

    data class RequestsData(
        val params: Map<String, String>,
        val departments: List<Department>,
        val items: List<PurchaseRequest>,
        val total: Int,
        val limit: Int,
    )

    class BoardColumnData(val status: RequestStatus, val cards: List<PurchaseRequest>, val total: Int)

    data class ApprovalsData(val items: List<PurchaseRequest>, val approver: Approver?)

    data class TotalsData(
        val from: LocalDate,
        val to: LocalDate,
        val byDepartment: List<TotalRow>,
        val byMonth: List<TotalRow>,
        val byStatus: List<TotalRow>,
    )

    data class DetailData(
        val request: PurchaseRequest,
        val approver: Approver?,
        val quotes: List<Quote>,
        val attachments: List<ComprasAttachments.Attachment>,
        val events: List<RequestEvent>,
        val departments: List<Department>,
        val texts: RecordTextForm.View? = null, // lo que ve quien lee: descripción y motivo de la decisión
        val quoteNotes: Map<UUID, String> = emptyMap(),
    )

    data class NewData(val departments: List<Department>, val defaultCurrency: String)

    // ---- Menu y permisos ----

    private val Titles = mapOf(
        "home" to msg("Inicio"),
        "requests" to msg("Solicitudes"),
        "board" to msg("Tablero"),
        "approvals" to msg("Por aprobar"),
        "high" to msg("Altas y criticas"),
        "totals" to msg("Totales"),
        "import" to msg("Importar"),
        "request" to msg("Solicitud"),
        "new" to msg("Nueva solicitud"),
        "settings" to msg("Ajustes"),
    )

    val Screens: Set<String> = Titles.keys

    fun isScreen(id: String): Boolean = id in Screens

    fun title(screen: String): String = Titles[screen]?.let { tr(it) } ?: tr(ComprasModule.displayName)

    /** Quien con [can] puede abrir [screen]. El detalle y la nueva solicitud no estan en el menu. */
    fun canOpen(screen: String, can: (String) -> Boolean): Boolean = when (screen) {
        "home", "requests", "board", "high", "request" -> can(ComprasModule.View)
        "approvals" -> can(ComprasModule.Approve) && can(ComprasModule.View)
        "totals" -> can(ComprasModule.View) && (can(ComprasModule.ViewAll) || can(ComprasModule.Manage))
        "new" -> can(ComprasModule.View) && can(ComprasModule.Create)
        "import" -> can(ComprasModule.View) && can(ComprasModule.Import)
        "settings" -> can(ComprasModule.View) && can(ComprasModule.Manage)
        else -> false
    }

    /** Secciones del menu para quien tiene [can]. */
    fun menu(can: (String) -> Boolean): List<Section> =
        listOf("home", "requests", "board", "approvals", "high", "totals", "import", "settings")
            .filter { canOpen(it, can) }
            .map { Section(it, tr(Titles.getValue(it))) }

    /** Seccion del menu que queda marcada cuando se abre [screen]. */
    fun selectedOf(screen: String): String = when (screen) {
        "request", "new" -> "requests"
        else -> screen
    }

    fun frame(actor: Actor, selected: String, title: String, notice: UiNotice?, body: List<UiNode>) = UiScreen(
        title = title,
        navigation = UiNavigation(
            title = tr(ComprasModule.displayName),
            items = menu(actor::can).map { UiNavItem(it.id, it.label, UiNavigate(it.id)) },
            selected = selectedOf(selected),
        ),
        notice = notice,
        body = listOf<UiNode>(UiText(title, UiTextStyle.Title)) + body,
    )

    // ---- Formato ----

    private val DateTime: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())

    fun time(instant: Instant): String = DateTime.format(instant)

    fun money(amount: BigDecimal?, currency: String): String = amount?.let { ComprasMoney.format(it, currency) } ?: tr("Sin monto")

    fun requestTitle(request: PurchaseRequest) = request.folio + Dot + request.title

    fun badges(request: PurchaseRequest): List<UiBadge> =
        listOf(UiBadge(tr(request.status.label), request.status.tone), UiBadge(tr(request.priority.label), request.priority.tone))

    private fun open(request: PurchaseRequest) = UiNavigate("request", mapOf("id" to request.id.toString()))

    private fun subtitle(request: PurchaseRequest): String = listOfNotNull(
        request.departmentName ?: tr(NoDepartment),
        request.requesterName,
        request.requiredDate?.let { tr("Requerida {0}", it) },
    ).joinToString(Dot)

    fun listItem(request: PurchaseRequest) = UiListItem(
        title = requestTitle(request),
        subtitle = subtitle(request),
        trailing = money(request.approvalAmount, request.approvalCurrency),
        badges = badges(request),
        action = open(request),
    )

    /** Suma por moneda de filas de totales (cualquier etiqueta), ordenada por moneda. */
    fun sumByCurrency(rows: List<TotalRow>): List<TotalRow> =
        rows.groupBy { it.currency }.toSortedMap().map { (currency, group) ->
            TotalRow("", currency, group.fold(BigDecimal.ZERO) { sum, row -> sum + row.total }, group.sumOf { it.count })
        }

    // ---- Filtros de la lista ----

    /** Filtro de la lista a partir de los parametros del formulario (los nombres que muestran los desplegables). */
    fun filterOf(params: Map<String, String>, departments: List<Department>): RequestFilter = RequestFilter(
        status = RequestStatus.entries.firstOrNull { it.label == params["fStatus"] },
        priority = Priority.entries.firstOrNull { it.label == params["fPriority"] },
        departmentId = departments.firstOrNull { it.name == params["fDepartment"] }?.id,
        mine = params["mine"] == "true",
        text = params["q"]?.trim()?.takeIf { it.isNotEmpty() },
    )

    private val FilterKeys = setOf("q", "fStatus", "fPriority", "fDepartment", "mine")

    private fun keepFilters(params: Map<String, String>): Map<String, String> =
        params.filterKeys { it in FilterKeys }.filterValues { it.isNotBlank() && it != All && it != "false" }

    fun pageLimit(params: Map<String, String>): Int = (params["limit"]?.toIntOrNull() ?: PageSize).coerceIn(PageSize, MaxPageSize)

    // ---- Carga ----

    /** Carga los datos de [screen] y arma la pantalla. Bloqueante (JDBC). */
    fun build(
        tenant: Connection,
        actor: Actor,
        screen: String,
        params: Map<String, String>,
        notice: UiNotice? = null,
        submitted: Map<String, String>? = null,
        // Contexto para las fuentes de importacion (solo la pantalla Importar lo pide).
        importContext: (() -> ComprasImportContext)? = null,
        texts: ComprasTexts.Reader? = null, // el texto libre en el idioma de quien lee (TRADUCCION_FASES_FINALES.md F-E)
    ): UiScreen {
        if (!canOpen(screen, actor::can)) {
            return frame(actor, "home", tr(ComprasModule.displayName), UiNotice(tr("No tienes permiso para ver esta seccion."), UiTone.Danger), emptyList())
        }
        return when (screen) {
            "requests" -> loadRequests(tenant, actor, params, notice)
            "board" -> loadBoard(tenant, actor, notice)
            "approvals" -> approvalsScreen(
                actor,
                ApprovalsData(ComprasRepository.list(tenant, actor, RequestFilter(pendingMyApproval = true), MaxPageSize, 0), ComprasRepository.approver(tenant, actor)),
                notice,
            )
            "high" -> highScreen(actor, ComprasRepository.list(tenant, actor, RequestFilter(highOnly = true), MaxPageSize, 0), notice)
            "totals" -> loadTotals(tenant, actor, params, notice)
            "request" -> loadDetail(tenant, actor, params, notice, submitted, texts)
            "new" -> newScreen(actor, NewData(ComprasRepository.departments(tenant, onlyActive = true), ComprasRepository.settings(tenant).defaultCurrency), notice, submitted)
            "import" -> {
                val ctx = importContext?.invoke()
                val cards = if (ctx == null) emptyList() else ComprasActions.activeSources(ComprasImportSources.all) { it.isEnabled(ctx) }.map { ImportCard(it.id, it.label, localizedFor(it, ComprasImportSources.guarded(it, "screen", emptyList()) { it.screen(ctx, params) })) }
                importScreen(actor, cards, notice)
            }
            "settings" -> ComprasAdminScreens.build(tenant, actor, notice, submitted)
            else -> loadHome(tenant, actor, notice)
        }
    }

    private fun loadHome(tenant: Connection, actor: Actor, notice: UiNotice?): UiScreen {
        val today = LocalDate.now()
        val approver = ComprasRepository.approver(tenant, actor)
        val data = HomeData(
            pendingForMe = if (actor.can(ComprasModule.Approve)) ComprasRepository.countPendingForMe(tenant, actor, approver) else 0,
            myOpen = ComprasRepository.count(tenant, actor, RequestFilter(mine = true, openOnly = true), approver),
            highOpen = ComprasRepository.count(tenant, actor, RequestFilter(highOnly = true), approver),
            approvedThisMonth = if (ComprasVisibility.seesAll(actor)) {
                sumByCurrency(ComprasRepository.totalsByDepartment(tenant, actor, ComprasRepository.TotalsFilter(from = today.withDayOfMonth(1), to = today)))
            } else {
                null
            },
            recent = ComprasRepository.list(tenant, actor, RequestFilter(), 10, 0, approver),
        )
        return homeScreen(actor, data, notice)
    }

    private fun loadRequests(tenant: Connection, actor: Actor, params: Map<String, String>, notice: UiNotice?): UiScreen {
        val departments = ComprasRepository.departments(tenant)
        val filter = filterOf(params, departments)
        val limit = pageLimit(params)
        val items = ComprasRepository.list(tenant, actor, filter, limit, 0)
        val total = ComprasRepository.count(tenant, actor, filter)
        return requestsScreen(actor, RequestsData(params, departments.filter { it.active }, items, total, limit), notice)
    }

    private fun loadBoard(tenant: Connection, actor: Actor, notice: UiNotice?): UiScreen {
        val approver = ComprasRepository.approver(tenant, actor)
        val counts = ComprasRepository.countsByStatus(tenant, actor, RequestFilter(), approver)
        val columns = BoardStatuses.map { status ->
            BoardColumnData(
                status,
                ComprasRepository.list(tenant, actor, RequestFilter(status = status), BoardPerColumn, 0, approver),
                counts[status] ?: 0,
            )
        }
        return boardScreen(actor, columns, notice)
    }

    private fun loadTotals(tenant: Connection, actor: Actor, params: Map<String, String>, notice: UiNotice?): UiScreen {
        val today = LocalDate.now()
        val parsedFrom = params["from"]?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val parsedTo = params["to"]?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val from = parsedFrom ?: today.withDayOfYear(1)
        val to = parsedTo ?: today
        if (from.isAfter(to)) {
            return totalsScreen(actor, TotalsData(from, to, emptyList(), emptyList(), emptyList()), UiNotice(tr("La fecha inicial es posterior a la final."), UiTone.Warning))
        }
        val filter = ComprasRepository.TotalsFilter(from = from, to = to)
        val data = TotalsData(
            from, to,
            ComprasRepository.totalsByDepartment(tenant, actor, filter),
            ComprasRepository.totalsByMonth(tenant, actor, filter),
            ComprasRepository.totalsByStatus(tenant, actor, filter),
        )
        return totalsScreen(actor, data, notice)
    }

    private fun loadDetail(tenant: Connection, actor: Actor, params: Map<String, String>, notice: UiNotice?, submitted: Map<String, String>?, texts: ComprasTexts.Reader?): UiScreen {
        val id = params["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val request = id?.let { ComprasRepository.get(tenant, it, actor) }
            ?: return frame(actor, "requests", title("request"), notice ?: UiNotice(tr("Esa solicitud no existe o no tienes acceso a ella."), UiTone.Warning), emptyList())
        val quotes = ComprasRepository.quotes(tenant, actor, request.id)
        val data = DetailData(
            request = request,
            approver = ComprasRepository.approver(tenant, actor),
            quotes = quotes,
            attachments = ComprasAttachments.forRequest(tenant, actor, request.id),
            events = ComprasRepository.events(tenant, actor, request.id),
            departments = ComprasRepository.departments(tenant),
            texts = texts?.let { ComprasTexts.request(it, tenant, request) },
            quoteNotes = texts?.let { ComprasTexts.quoteNotes(it, tenant, quotes) }.orEmpty(),
        )
        return detailScreen(actor, data, notice, submitted)
    }

    // ---- Importar ----

    /** Tarjeta de una fuente de importacion: sus piezas las arma la extension. */
    class ImportCard(val id: String, val label: String, val nodes: List<UiNode>)

    fun importScreen(actor: Actor, cards: List<ImportCard>, notice: UiNotice? = null): UiScreen {
        val body: List<UiNode> = if (cards.isEmpty()) {
            listOf(UiText(tr("Instala una extension de importacion para traer tus tableros."), UiTextStyle.Caption))
        } else {
            cards.map { UiCard(it.nodes, title = it.label) }
        }
        return frame(actor, "import", title("import"), notice, body)
    }

    // ---- Inicio ----

    fun homeScreen(actor: Actor, data: HomeData, notice: UiNotice? = null): UiScreen {
        val metrics = buildList<UiNode> {
            if (actor.can(ComprasModule.Approve)) {
                add(
                    UiCard(
                        listOf(
                            UiMetric(
                                tr("Por aprobar por mi"), data.pendingForMe.toString(),
                                caption = if (data.pendingForMe > 0) tr("Revisa Por aprobar") else tr("Al dia"),
                                captionTone = if (data.pendingForMe > 0) UiTone.Warning else UiTone.Success,
                            ),
                        ),
                    ),
                )
            }
            add(UiCard(listOf(UiMetric(tr("Mis abiertas"), data.myOpen.toString()))))
            add(UiCard(listOf(UiMetric(tr("Altas y criticas abiertas"), data.highOpen.toString(), captionTone = UiTone.Warning))))
            data.approvedThisMonth?.let { rows ->
                if (rows.isEmpty()) {
                    add(UiCard(listOf(UiMetric(tr("Aprobado este mes"), "0.00"))))
                } else {
                    rows.forEach { row -> add(UiCard(listOf(UiMetric(tr("Aprobado este mes ({0})", row.currency), money(row.total, row.currency), caption = tr("{0} solicitudes", row.count))))) }
                }
            }
        }
        val body = buildList<UiNode> {
            add(UiGrid(metrics, minItemWidth = 180))
            if (actor.can(ComprasModule.Create)) add(UiRow(listOf(UiButton(tr("Nueva solicitud"), UiNavigate("new")))))
            add(UiCard(listOf(UiList(data.recent.map(::listItem), emptyText = tr("Aun no hay solicitudes."))), title = tr("Mas recientes")))
        }
        return frame(actor, "home", title("home"), notice, body)
    }

    // ---- Solicitudes ----

    fun requestsScreen(actor: Actor, data: RequestsData, notice: UiNotice? = null): UiScreen {
        val fields = listOf(
            UiField("q", tr("Buscar"), placeholder = tr("Folio, titulo, descripcion o solicitante")),
            UiField("fStatus", tr("Estado"), type = "dropdown", options = listOf(All) + RequestStatus.entries.map { it.label }),
            UiField("fPriority", tr("Prioridad"), type = "dropdown", options = listOf(All) + Priority.entries.map { it.label }),
            UiField("fDepartment", tr("Departamento"), type = "dropdown", options = listOf(All) + data.departments.map { it.name }),
            UiField("mine", tr("Solo mias"), type = "boolean"),
        )
        val values = fields.associate { field ->
            field.key to (data.params[field.key] ?: if (field.type == "dropdown") All else if (field.type == "boolean") "false" else "")
        }
        val filters = UiCard(
            listOf(
                UiForm(
                    "filters", fields, values,
                    submit = UiButton(tr("Filtrar"), UiNavigate("requests", formId = "filters"), style = "secondary"),
                    minFieldWidth = 200,
                ),
            ),
        )
        val more = if (data.items.size >= data.limit && data.total > data.items.size && data.limit < MaxPageSize) {
            listOf(UiButton(tr("Ver mas"), UiNavigate("requests", keepFilters(data.params) + ("limit" to (data.limit + PageSize).toString())), style = "secondary"))
        } else {
            emptyList()
        }
        val header = buildList<UiNode> {
            if (actor.can(ComprasModule.Create)) add(UiRow(listOf(UiButton(tr("Nueva solicitud"), UiNavigate("new")))))
            add(filters)
        }
        val caption = UiText(tr("Mostrando {0} de {1} solicitudes.", data.items.size, data.total), UiTextStyle.Caption)
        return frame(actor, "requests", title("requests"), notice, header + UiList(data.items.map(::listItem), emptyText = tr("No hay solicitudes con esos filtros.")) + caption + more)
    }

    // ---- Tablero ----

    /** Una columna por estado, sin canceladas y con rechazadas al final. */
    val BoardStatuses: List<RequestStatus> = RequestStatus.entries.filter { it != RequestStatus.Cancelled && it != RequestStatus.Rejected } + RequestStatus.Rejected

    fun boardCard(request: PurchaseRequest) = UiBoardCard(
        id = request.id.toString(),
        title = requestTitle(request),
        subtitle = subtitle(request),
        details = listOf(money(request.approvalAmount, request.approvalCurrency)),
        badges = listOf(UiBadge(tr(request.priority.label), request.priority.tone)),
        action = open(request),
    )

    fun boardScreen(actor: Actor, columns: List<BoardColumnData>, notice: UiNotice? = null): UiScreen {
        val canMove = actor.can(ComprasModule.Create) || actor.can(ComprasModule.Manage) || actor.can(ComprasModule.Approve)
        val board = UiBoard(
            columns = columns.map { column ->
                UiBoardColumn(
                    id = column.status.id,
                    title = tr(column.status.label),
                    tone = column.status.tone,
                    caption = if (column.total == 1) tr("1 solicitud") else tr("{0} solicitudes", column.total),
                    cards = column.cards.take(BoardPerColumn).map(::boardCard),
                )
            },
            move = if (canMove) UiRequest("$UiRoute/board", params = mapOf("op" to "move")) else null,
            emptyText = tr("Sin solicitudes."),
        )
        return frame(actor, "board", title("board"), notice, listOf(board))
    }

    // ---- Por aprobar ----

    fun approvalsScreen(actor: Actor, data: ApprovalsData, notice: UiNotice? = null): UiScreen {
        val body = buildList<UiNode> {
            val approver = data.approver
            if (!actor.isOwner) {
                if (approver == null) {
                    add(UiText(tr("Tienes permiso para aprobar, pero no estas en la lista de aprobadores: pide a quien administra Compras que te agregue en Ajustes."), tone = UiTone.Warning))
                } else if (!approver.active) {
                    add(UiText(tr("Tu aprobador esta inactivo: pide a quien administra Compras que lo active en Ajustes."), tone = UiTone.Warning))
                }
            }
            if (data.items.isEmpty()) {
                add(UiText(tr("No hay solicitudes pendientes dentro de tu limite."), UiTextStyle.Caption))
            }
            data.items.forEach { request ->
                val form = "decision-${request.id}"
                val params = mapOf("id" to request.id.toString())
                add(
                    UiCard(
                        title = requestTitle(request),
                        children = listOf(
                            UiText(subtitle(request)),
                            UiText(tr("Monto: {0}", money(request.approvalAmount, request.approvalCurrency)), UiTextStyle.Subtitle),
                            UiForm(form, listOf(UiField("reason", tr("Motivo o comentario"), type = "textarea", help = tr("Obligatorio al rechazar."))), minFieldWidth = 320),
                            UiRow(
                                listOf(
                                    UiButton(tr("Aprobar"), UiRequest("$UiRoute/approvals", params = params + ("op" to "approve"), formId = form)),
                                    UiButton(tr("Rechazar"), UiRequest("$UiRoute/approvals", params = params + ("op" to "reject"), formId = form), style = "danger"),
                                    UiButton(tr("Ver detalle"), open(request), style = "secondary"),
                                ),
                            ),
                        ),
                    ),
                )
            }
        }
        return frame(actor, "approvals", title("approvals"), notice, body)
    }

    // ---- Altas y criticas ----

    /** Criticas primero, luego por fecha requerida (sin fecha al final) y por antiguedad. */
    fun sortHigh(items: List<PurchaseRequest>): List<PurchaseRequest> =
        items.filter { it.status.open }.sortedWith(
            compareByDescending<PurchaseRequest> { it.priority.rank }
                .thenBy { it.requiredDate == null }
                .thenBy { it.requiredDate ?: LocalDate.MAX }
                .thenBy { it.createdAt },
        )

    fun highScreen(actor: Actor, items: List<PurchaseRequest>, notice: UiNotice? = null): UiScreen =
        frame(
            actor, "high", title("high"), notice,
            listOf(UiList(sortHigh(items).map(::listItem), emptyText = tr("No hay solicitudes altas o criticas abiertas."))),
        )

    // ---- Totales ----

    private fun statusLabel(id: String) = RequestStatus.fromId(id)?.let { tr(it.label) } ?: id

    private fun totalsBlock(title: String, rows: List<TotalRow>, labelOf: (String) -> String, chart: Boolean): UiNode {
        if (rows.isEmpty()) return UiCard(listOf(UiText(tr("Sin datos en este periodo."), UiTextStyle.Caption)), title = title)
        val children = rows.groupBy { it.currency }.toSortedMap().flatMap { (currency, group) ->
            listOfNotNull<UiNode>(
                UiText(currency, UiTextStyle.Subtitle),
                UiTable(
                    columns = listOf(UiTableColumn("label", tr("Concepto")), UiTableColumn("count", tr("Solicitudes")), UiTableColumn("total", tr("Total"))),
                    rows = group.map { mapOf("label" to labelOf(it.label), "count" to it.count.toString(), "total" to ComprasMoney.format(it.total, currency)) },
                ),
                // Double solo para dibujar el grafico: las tablas muestran el monto exacto.
                if (chart) UiBarChart(group.map { UiChartPoint(labelOf(it.label), it.total.toDouble()) }) else null,
            )
        }
        return UiCard(children, title = title)
    }

    fun totalsScreen(actor: Actor, data: TotalsData, notice: UiNotice? = null): UiScreen {
        val range = UiCard(
            listOf(
                UiForm(
                    "range",
                    listOf(UiField("from", tr("Desde"), type = "date"), UiField("to", tr("Hasta"), type = "date")),
                    mapOf("from" to data.from.toString(), "to" to data.to.toString()),
                    submit = UiButton(tr("Ver"), UiNavigate("totals", formId = "range"), style = "secondary"),
                    minFieldWidth = 200,
                ),
                UiText(tr("Por departamento y por mes cuentan solicitudes aprobadas, compradas y completadas (por fecha de decision). Por estado cuenta las creadas en el rango. Sin conversion entre monedas."), UiTextStyle.Caption),
            ),
        )
        val body = listOf(
            range,
            totalsBlock(tr("Por departamento"), data.byDepartment, { if (it == NoDepartment) tr(NoDepartment) else it }, chart = true),
            totalsBlock(tr("Por mes (ultimos 12)"), data.byMonth, { it }, chart = true),
            totalsBlock(tr("Por estado"), data.byStatus, ::statusLabel, chart = false),
        )
        return frame(actor, "totals", title("totals"), notice, body)
    }

    // ---- Formularios de solicitud ----

    private fun departmentOptions(departments: List<Department>, current: String? = null): List<String> =
        listOf(NoDepartment) + (departments.filter { it.active }.map { it.name } + listOfNotNull(current)).distinct().filter { it != NoDepartment }

    private fun requestFields(departments: List<Department>, currentDepartment: String?, withFiles: Boolean): List<UiField> = buildList {
        add(UiField("title", tr("Titulo"), required = true, placeholder = tr("Que se necesita comprar")))
        add(UiField("description", tr("Descripcion"), type = "textarea"))
        add(UiField("department", tr("Departamento"), type = "dropdown", options = departmentOptions(departments, currentDepartment)))
        add(UiField("amount", tr("Monto estimado"), type = "number", help = tr("Puedes dejarlo vacio si vas a cotizar; para pedir aprobacion hace falta un monto.")))
        add(UiField("currency", tr("Moneda"), help = tr("Codigo de 3 letras, por ejemplo USD.")))
        add(UiField("requiredDate", tr("Fecha requerida"), type = "date"))
        add(UiField("priority", tr("Prioridad"), type = "dropdown", options = Priority.entries.map { it.label }))
        if (withFiles) add(UiField("files", tr("Archivos de respaldo"), type = "files", files = Files, help = tr("Facturas, proformas, cotizaciones...")))
    }

    fun valuesOf(request: PurchaseRequest): Map<String, String> = mapOf(
        "title" to request.title,
        "description" to request.description,
        "department" to (request.departmentName ?: NoDepartment),
        "amount" to (request.estimatedAmount?.toPlainString() ?: ""),
        "currency" to request.currency,
        "requiredDate" to (request.requiredDate?.toString() ?: ""),
        "priority" to request.priority.label,
    )

    fun newScreen(actor: Actor, data: NewData, notice: UiNotice? = null, submitted: Map<String, String>? = null): UiScreen {
        val values = submitted ?: mapOf("priority" to Priority.Medium.label, "currency" to data.defaultCurrency, "department" to NoDepartment)
        val body = listOf<UiNode>(
            UiCard(
                listOf(
                    UiForm(
                        "request", requestFields(data.departments, null, withFiles = true), values,
                        submit = UiButton(tr("Guardar borrador"), UiRequest("$UiRoute/new", params = mapOf("op" to "create"), formId = "request"), style = "secondary"),
                    ),
                    UiRow(listOf(UiButton(tr("Enviar a aprobacion"), UiRequest("$UiRoute/new", params = mapOf("op" to "create", "submit" to "true"), formId = "request")))),
                ),
            ),
        )
        return frame(actor, "new", title("new"), notice, body)
    }

    // ---- Detalle ----

    /** Texto del boton que lleva la solicitud de [from] a [to]. */
    fun transitionLabel(from: RequestStatus, to: RequestStatus): String = when (to) {
        RequestStatus.Quoting -> tr("Enviar a cotizacion")
        RequestStatus.PendingApproval -> tr("Enviar a aprobacion")
        RequestStatus.Approved -> tr("Aprobar")
        RequestStatus.Rejected -> tr("Rechazar")
        RequestStatus.Draft -> when (from) {
            RequestStatus.PendingApproval -> tr("Retirar")
            RequestStatus.Rejected -> tr("Reabrir")
            else -> tr("Volver a borrador")
        }
        RequestStatus.InProgress -> tr("Marcar comprada / en progreso")
        RequestStatus.Completed -> tr("Completar")
        RequestStatus.Cancelled -> tr("Cancelar solicitud")
    }

    private fun transitionButton(request: PurchaseRequest, to: RequestStatus) = UiButton(
        transitionLabel(request.status, to),
        UiRequest(
            "$UiRoute/request",
            params = mapOf("id" to request.id.toString(), "op" to "transition", "to" to to.id),
            confirm = if (to == RequestStatus.Cancelled) tr("Se cancela la solicitud y ya no se podra reabrir. Continuar?") else null,
        ),
        style = when (to) {
            RequestStatus.Cancelled -> "danger"
            RequestStatus.Draft -> "secondary"
            else -> "primary"
        },
    )

    private fun decisionText(request: PurchaseRequest, shownReason: String? = request.decisionReason): String? {
        val at = request.decidedAt ?: return null
        val who = request.decidedByName ?: tr("Alguien")
        val verb = if (request.status == RequestStatus.Rejected) tr("Rechazada") else tr("Aprobada")
        val amount = request.approvedAmount?.let { tr(" Monto aprobado: {0}.", money(it, request.approvedCurrency ?: request.approvalCurrency)) }.orEmpty()
        val reason = shownReason?.takeIf { it.isNotBlank() }?.let { " Motivo: $it" }.orEmpty()
        return tr("{0} por {1} el {2}.{3}{4}", verb, who, time(at), amount, reason)
    }

    private fun eventEntry(event: RequestEvent): UiTimelineEntry {
        val title = when (event.kind) {
            "created" -> tr("Solicitud creada")
            "edited" -> tr("Editada")
            "status" -> (event.fromStatus?.label?.let { "${tr(it)} -> " }.orEmpty()) + (event.toStatus?.label?.let { tr(it) } ?: "")
            "quote" -> tr("Cotizacion")
            "attachment" -> tr("Archivos")
            else -> event.kind
        }
        return UiTimelineEntry(title, event.detail, "${event.actorName} - ${time(event.at)}", event.toStatus?.tone ?: UiTone.Neutral)
    }

    fun detailScreen(actor: Actor, data: DetailData, notice: UiNotice? = null, submitted: Map<String, String>? = null): UiScreen {
        val request = data.request
        val context = ComprasFlow.contextOf(request, data.approver)
        val targets = ComprasFlow.targets(request.status, actor, context)
        val canEdit = ComprasFlow.canEdit(request.status, actor, request.requesterId)
        val id = mapOf("id" to request.id.toString())

        val header = UiCard(
            title = requestTitle(request),
            children = buildList {
                add(UiRow(listOf(UiStatus(tr(request.status.label), request.status.tone), UiStatus(tr(request.priority.label), request.priority.tone))))
                add(
                    UiGrid(
                        listOf(
                            UiMetric(tr("Monto a aprobar"), money(request.approvalAmount, request.approvalCurrency), caption = if (request.approvedAmount != null) tr("Aprobado") else ""),
                            UiMetric(tr("Departamento"), request.departmentName ?: tr(NoDepartment)),
                            UiMetric(tr("Solicitante"), request.requesterName, caption = time(request.createdAt)),
                            UiMetric(tr("Fecha requerida"), request.requiredDate?.toString() ?: tr("Sin fecha")),
                        ),
                        minItemWidth = 180,
                    ),
                )
                (data.texts?.text("description", request.description) ?: request.description).takeIf { it.isNotBlank() }?.let { add(UiText(it)) }
                decisionText(request, data.texts?.text("decision_reason", request.decisionReason.orEmpty()))?.let { add(UiText(it, tone = if (request.status == RequestStatus.Rejected) UiTone.Danger else UiTone.Success)) }
            },
        )

        val actions = buildList<UiNode> {
            val plain = targets.filter { it != RequestStatus.Approved && it != RequestStatus.Rejected }
            if (plain.isNotEmpty()) add(UiRow(plain.map { transitionButton(request, it) }))
            val decisions = targets.filter { it == RequestStatus.Approved || it == RequestStatus.Rejected }
            if (decisions.isNotEmpty()) {
                add(
                    UiCard(
                        title = tr("Decision"),
                        children = listOf(
                            UiForm("decision", listOf(UiField("reason", tr("Motivo o comentario"), type = "textarea", help = tr("Obligatorio al rechazar."))), minFieldWidth = 320),
                            UiRow(
                                decisions.map { to ->
                                    UiButton(
                                        transitionLabel(request.status, to),
                                        UiRequest("$UiRoute/request", params = id + mapOf("op" to "transition", "to" to to.id), formId = "decision"),
                                        style = if (to == RequestStatus.Rejected) "danger" else "primary",
                                    )
                                },
                            ),
                        ),
                    ),
                )
            }
        }

        val editCard = if (canEdit) {
            val values = submitted?.takeIf { it.containsKey("title") } ?: (valuesOf(request) + data.texts?.values(listOf("description")).orEmpty())
            listOf(
                UiCard(
                    title = tr("Datos de la solicitud"),
                    children = listOf(
                        UiForm(
                            "request", requestFields(data.departments, request.departmentName, withFiles = false).let { data.texts?.decorate(it) ?: it }, values,
                            submit = UiButton(tr("Guardar cambios"), UiRequest("$UiRoute/request", params = id + ("op" to "save") + data.texts?.params.orEmpty(), formId = "request")),
                        ),
                    ),
                ),
            )
        } else {
            emptyList()
        }

        val body = listOf<UiNode>(header) + actions + editCard + quotesCard(actor, data, canEdit, submitted) + filesCard(actor, data, context) +
            UiCard(listOf(UiTimeline(data.events.map(::eventEntry))), title = tr("Historial"))
        return frame(actor, "requests", requestTitle(request), notice, body)
    }

    private fun quotesCard(actor: Actor, data: DetailData, canEdit: Boolean, submitted: Map<String, String>?): UiNode {
        val request = data.request
        val id = mapOf("id" to request.id.toString())
        val table = UiTable(
            columns = listOf(
                UiTableColumn("supplier", tr("Proveedor")), UiTableColumn("amount", tr("Monto")), UiTableColumn("notes", tr("Notas")), UiTableColumn("chosen", tr("Elegida")),
            ),
            rows = data.quotes.map {
                mapOf("supplier" to it.supplier, "amount" to money(it.amount, it.currency), "notes" to (data.quoteNotes[it.id] ?: it.notes), "chosen" to if (it.selected) "Si" else "")
            },
            emptyText = tr("Sin cotizaciones (son opcionales)."),
        )
        val rows = if (canEdit) {
            data.quotes.map { quote ->
                UiRow(
                    listOfNotNull(
                        UiText(quote.supplier + Dot + money(quote.amount, quote.currency)),
                        if (quote.selected) {
                            UiButton(tr("Quitar eleccion"), UiRequest("$UiRoute/request", params = id + mapOf("op" to "quoteSelect", "quote" to "none")), style = "secondary")
                        } else {
                            UiButton(tr("Elegir"), UiRequest("$UiRoute/request", params = id + mapOf("op" to "quoteSelect", "quote" to quote.id.toString())))
                        },
                        UiButton(
                            tr("Quitar"),
                            UiRequest("$UiRoute/request", params = id + mapOf("op" to "quoteDelete", "quote" to quote.id.toString()), confirm = tr("Se quita la cotizacion de {0}. Continuar?", quote.supplier)),
                            style = "danger",
                        ),
                    ),
                )
            }
        } else {
            emptyList()
        }
        val form = if (canEdit && data.quotes.size < ComprasRepository.MaxQuotesPerRequest) {
            val values = submitted?.takeIf { it.containsKey("supplier") } ?: mapOf("quoteCurrency" to request.currency)
            listOf(
                UiForm(
                    "quote",
                    listOf(
                        UiField("supplier", tr("Proveedor"), required = true),
                        UiField("quoteAmount", tr("Monto"), type = "number", required = true),
                        UiField("quoteCurrency", tr("Moneda"), help = tr("Codigo de 3 letras.")),
                        UiField("quoteNotes", tr("Notas"), type = "textarea"),
                        UiField("quoteFiles", tr("Archivo de la cotizacion"), type = "files", files = Files),
                    ),
                    values,
                    submit = UiButton(tr("Agregar cotizacion"), UiRequest("$UiRoute/request", params = id + ("op" to "quoteAdd"), formId = "quote"), style = "secondary"),
                ),
            )
        } else {
            emptyList()
        }
        return UiCard(listOf<UiNode>(table) + rows + form, title = tr("Cotizaciones"))
    }

    private fun filesCard(actor: Actor, data: DetailData, context: FlowContext): List<UiNode> {
        val request = data.request
        val canAdd = ComprasFlow.canAddAttachment(request.status, actor, context)
        val canRemove = ComprasFlow.canRemoveAttachment(request.status, actor, request.requesterId)
        if (!canAdd && data.attachments.isEmpty()) return emptyList()
        val editable = canAdd || canRemove
        val form = UiForm(
            "files",
            listOf(
                UiField(
                    "files", tr("Archivos de respaldo"), type = "files", readOnly = !editable, files = Files,
                    help = if (canRemove) "Facturas, proformas, cotizaciones..." else tr("Puedes agregar archivos; quitarlos solo en borrador o cotizacion."),
                ),
            ),
            mapOf("files" to UiFieldValues.files(data.attachments.map { it.ref })),
            submit = if (editable) UiButton(tr("Guardar archivos"), UiRequest("$UiRoute/request", params = mapOf("id" to request.id.toString(), "op" to "saveFiles"), formId = "files"), style = "secondary") else null,
        )
        return listOf(UiCard(listOf(form), title = tr("Archivos")))
    }
}
