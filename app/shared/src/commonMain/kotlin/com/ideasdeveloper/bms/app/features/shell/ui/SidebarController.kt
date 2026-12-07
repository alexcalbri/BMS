package com.ideasdeveloper.bms.app.features.shell.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.theme.PersistentPreferences
import com.ideasdeveloper.bms.app.features.company.data.OwnedCompany
import com.ideasdeveloper.bms.app.features.shell.data.SidebarApi
import com.ideasdeveloper.bms.app.features.shell.data.SidebarLoad
import com.ideasdeveloper.bms.app.features.shell.data.SidebarQuery
import com.ideasdeveloper.bms.ui.UiSidebar
import com.ideasdeveloper.bms.ui.UiSidebarNode
import com.ideasdeveloper.bms.ui.UiSidebarSelector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

internal enum class SidebarPhase {
    // Pidiendo la barra por primera vez.
    Loading,

    // Hay barra lateral.
    Ready,

    // El servidor es anterior al Core 0.19.0 (404): sin barra; el inicio pide actualizar el servidor.
    Unsupported,

    // El servidor no pudo darla (red, 5xx): el inicio lo muestra con «Reintentar».
    Failed,
}

// Datos de la sesion con los que se piden los menus; [observing] es verdadero durante «ver como» (el arbol es el del usuario observado).
internal data class SidebarConnection(val serverUrl: String, val accessToken: String, val companyCode: String?, val observing: Boolean = false)

/**
 * Estado de la barra lateral: el arbol que dio el servidor, que esta plegado (se recuerda por usuario y dispositivo, con el
 * id del nodo como clave), la opcion del selector y la funcion marcada. Vive por encima de la navegacion para no volver a pedir
 * el arbol en cada pantalla.
 *
 * Dura lo que un inicio de sesion (App lo recrea con login, sesion restaurada o cierre), no lo que un userId: al cambiar de empresa el
 * servidor da otro userId y el controlador sigue siendo el mismo. [userId] es el de la sesion con la que se inicio y solo sirve de
 * clave de las preferencias locales, asi plegado y vista elegida persisten durante la sesion y cada persona tiene las suyas.
 *
 * La empresa real es la de la sesion; el selector solo la refleja (o «Todas», que no cambia la sesion). Elegir otra empresa es un
 * cambio de sesion real ([runSwitch]): uno solo a la vez, se espera su respuesta y solo entonces se pide el arbol de la nueva.
 * Las cargas de una empresa anterior se descartan con un contador de generacion ([LoadEpoch]).
 */
@Stable
internal class SidebarController(userId: String) {
    private val foldKey = "sidebar.fold.$userId"
    private val selectionKey = "sidebar.selection.$userId"
    private var foldStored: Boolean

    // Datos de la sesion con los que se piden los menus y los resumenes de inicio; es estado para que el inicio recargue al cambiar de empresa.
    var connection by mutableStateOf<SidebarConnection?>(null)
        private set

    // Resumenes del inicio: se piden desde AppShellLayout en cuanto hay conexion, en paralelo con el arbol de la barra, y SidebarHome solo los muestra.
    val home = HomeSummariesController()

    // Sube para volver a pedir los resumenes (reintentar, tras guardar la eleccion).
    var homeReload by mutableStateOf(0)

    var phase by mutableStateOf(SidebarPhase.Loading)
        private set
    var nodes by mutableStateOf<List<UiSidebarNode>>(emptyList())
        private set
    var selector by mutableStateOf<UiSidebarSelector?>(null)
        private set

    // Modulos que el servidor manda al menu de ajustes y no a la barra (UiSidebar.settings, Core 0.28.3); vacio con un servidor anterior.
    var settings by mutableStateOf<List<UiSidebarNode>>(emptyList())
        private set

    // Rotulo de la entrada «Servidor» (nombre del servidor o «Servidor») si el selector debe ofrecer volver a el (dueno o administrador dentro de una empresa); nulo = sin entrada.
    var serverEntry by mutableStateOf<String?>(null)

    // Opcion mostrada en el selector (la que contesto el servidor).
    var selected by mutableStateOf<String?>(null)
        private set
    var expanded by mutableStateOf<Set<String>>(emptySet())
        private set
    var errorMessage by mutableStateOf<String?>(null)
        private set

    // Aviso de la ultima accion (entrando a otra empresa, o por que no se pudo).
    var notice by mutableStateOf<String?>(null)
    var activeId by mutableStateOf<String?>(null)

    // Hay un cambio de empresa en curso: el selector y las funciones quedan deshabilitados.
    var switching by mutableStateOf(false)
        private set
    var loadingCompanies by mutableStateOf<Set<String>>(emptySet())
        private set
    var companyErrors by mutableStateOf<Map<String, String>>(emptyMap())
        private set

    // Vista elegida en el selector: nulo = la empresa de la sesion, All = «Todas». Nunca una empresa concreta (esa es la sesion).
    var chosen by mutableStateOf<SidebarQuery?>(null)
        private set

    // Empresa de la sesion para la que es el arbol cargado (con «Todas» el arbol vale para cualquiera) y si era el de una observacion.
    private var treeCompany: String? = null
    private var treeObserving = false
    private val machine = SwitchMachine()
    private val epoch = LoadEpoch()

    val viewingAll: Boolean get() = chosen == SidebarQuery.All

    init {
        val saved = decodeFold(PersistentPreferences.get(foldKey))
        foldStored = saved != null
        expanded = saved.orEmpty()
        // Solo «Todas» se recuerda entre sesiones (no cambia la sesion). Al arrancar nunca se cambia de empresa por si solo: el selector
        // muestra la de la sesion aunque antes se hubiera elegido otra; un valor antiguo con una empresa se borra.
        val stored = PersistentPreferences.get(selectionKey)
        chosen = restoredView(stored)
        if (!stored.isNullOrEmpty() && chosen == null) PersistentPreferences.set(selectionKey, "")
    }

    fun connect(link: SidebarConnection) {
        if (link != connection) connection = link
    }

    fun isExpanded(id: String): Boolean = id in expanded

    fun toggle(id: String) {
        expanded = if (id in expanded) expanded - id else expanded + id
        foldStored = true
        PersistentPreferences.set(foldKey, encodeFold(expanded))
    }

    // Cargas del arbol en curso: si una se cancela a medias (la pantalla que la lanzo salio de composicion) la barra se queda en
    // Loading sin nadie que la pida; AppShellLayout lo detecta con [needsTree] y la vuelve a pedir.
    private var treeLoads by mutableStateOf(0)

    /** Verdadero si la barra espera su arbol y no hay ninguna carga ni cambio en curso: hay que pedirlo. */
    val needsTree: Boolean get() = connection != null && phase == SidebarPhase.Loading && treeLoads == 0 && !switching

    /** Tras agotar los reintentos automaticos: la barra pasa a su estado de error (con «Reintentar» manual) en vez de quedar cargando. */
    fun giveUpTree() {
        if (!needsTree) return
        errorMessage = tr("No se pudo cargar el menú.")
        phase = SidebarPhase.Failed
    }

    /** Pide el arbol de la vista elegida (o de la empresa de la sesion). Con los nodos ya a la vista no los quita mientras llega. */
    suspend fun load() {
        treeLoads++
        try {
            loadTree()
        } finally {
            treeLoads--
        }
    }

    private suspend fun loadTree() {
        val link = connection ?: return
        val ticket = epoch.bump()
        if (nodes.isEmpty()) phase = SidebarPhase.Loading
        var query = chosen ?: SidebarQuery.Default
        var result = fetch(link, query)
        if (!epoch.isCurrent(ticket)) return
        if (result is SidebarLoad.NotFound && query != SidebarQuery.Default) {
            // «Todas» ya no esta disponible: se vuelve a la empresa de la sesion.
            saveSelection(null)
            query = SidebarQuery.Default
            result = fetch(link, query)
            if (!epoch.isCurrent(ticket)) return
        }
        // «Todas» recordada pero el servidor ya no da el selector (perdio acceso): se vuelve a la de la sesion sin avisar.
        val loaded = (result as? SidebarLoad.Loaded)?.sidebar
        if (loaded != null && query == SidebarQuery.All && loaded.selector?.options.isNullOrEmpty()) {
            saveSelection(null)
            query = SidebarQuery.Default
            result = fetch(link, query)
            if (!epoch.isCurrent(ticket)) return
        }
        when (result) {
            is SidebarLoad.Loaded -> {
                treeCompany = link.companyCode
                treeObserving = link.observing
                apply(result.sidebar)
            }
            SidebarLoad.NotFound -> phase = SidebarPhase.Unsupported
            is SidebarLoad.Failed -> if (phase != SidebarPhase.Ready) {
                phase = SidebarPhase.Failed
                errorMessage = result.message
            }
        }
    }

    /**
     * Pide el arbol solo si el que hay no vale para la sesion actual (primera vez o la sesion paso a otra empresa por otro camino).
     * Mientras hay un cambio en curso no hace nada: [runSwitch] pide el arbol al terminar. Como el controlador sobrevive al cambio de
     * empresa, si el arbol a la vista es de otra empresa (o de otra observacion) se quita antes de pedir el nuevo: nada de la sesion
     * anterior queda a la vista bajo la nueva.
     */
    suspend fun loadForSession() {
        if (switching) return
        val link = connection ?: return
        val ready = phase == SidebarPhase.Ready
        if (ready && treeObserving == link.observing && (viewingAll || treeCompany == link.companyCode)) return
        if (ready) {
            nodes = emptyList()
            phase = SidebarPhase.Loading
            home.clear()
            // Los resumenes quitados se piden de nuevo junto con el arbol (si ya se habian pedido con esta conexion no se repetirian solos).
            homeRequest = null
            loadTreeAndHome()
            return
        }
        load()
    }

    /** Pide los resumenes del inicio de la vista elegida. Durante un cambio de empresa no pide nada (seria de la anterior); al terminar se vuelve a pedir. */
    suspend fun loadHome() {
        if (switching) return
        val current = connection ?: return
        requestHome(current)
    }

    // Lo que identifica una peticion de resumenes: la conexion, la vista elegida y el contador de recargas.
    private data class HomeRequest(val link: SidebarConnection, val query: SidebarQuery, val reload: Int)

    // La ultima peticion de resumenes empezada (en curso o terminada).
    private var homeRequest: HomeRequest? = null

    /**
     * Pide los resumenes de la vista elegida con [link], salvo que ya se hayan pedido con exactamente lo mismo (conexion, vista y
     * recarga): asi el cambio de empresa, que los pide en paralelo con el arbol, no los repite al terminar, y una recomposicion que
     * reinicia el efecto de AppShellLayout tampoco. Si la peticion se cancela se olvida, para que la siguiente la haga.
     */
    private suspend fun requestHome(link: SidebarConnection) {
        val request = HomeRequest(link, summariesQuery(chosen), homeReload)
        if (homeRequest == request) return
        homeRequest = request
        var finished = false
        try {
            home.load(request.link, request.query)
            finished = true
        } finally {
            if (!finished && homeRequest == request) homeRequest = null
        }
    }

    /** Pide a la vez el arbol de la barra y los resumenes del inicio (con [switching] verdadero, que [loadHome] no pide por si solo). */
    private suspend fun loadTreeAndHome() = coroutineScope {
        connection?.let { link ->
            launch {
                try {
                    requestHome(link)
                } catch (exception: CancellationException) {
                    throw exception
                } catch (_: Throwable) {
                    // Los resumenes no pueden cancelar la carga del arbol: tienen su propio estado de error y reintento.
                }
            }
        }
        load()
    }

    // Guarda la vista elegida (nula = la empresa de la sesion) por usuario y dispositivo.
    private fun saveSelection(query: SidebarQuery?) {
        chosen = query
        PersistentPreferences.set(selectionKey, storedView(query))
    }

    /**
     * Elige una opcion del selector. [perform] hace el cambio de sesion real (con su verificacion en dos pasos) y devuelve el
     * mensaje de error o nulo. Devuelve verdadero si la vista cambio y hay que llevar el contenido a la vista principal; falso si no
     * hubo nada que hacer, ya habia otro cambio en curso o el cambio fallo (el selector sigue en la empresa real de la sesion y
     * [notice] dice por que).
     */
    suspend fun choose(
        pick: SelectorPick,
        targetName: String,
        freshLink: () -> SidebarConnection?,
        perform: suspend (OwnedCompany?) -> String?,
    ): Boolean = when (pick) {
        SelectorPick.Same -> false
        SelectorPick.ShowAll, SelectorPick.ShowSession -> {
            val ticket = machine.begin()
            if (ticket == null) {
                false
            } else {
                switching = true
                try {
                    notice = null
                    saveSelection(if (pick == SelectorPick.ShowAll) SidebarQuery.All else null)
                    // El arbol de la vista anterior no se queda a la vista mientras llega el nuevo.
                    nodes = emptyList()
                    phase = SidebarPhase.Loading
                    loadTreeAndHome()
                    true
                } finally {
                    machine.finish(ticket)
                    switching = machine.busy
                }
            }
        }
        is SelectorPick.Switch -> {
            val target = (pick.step as? SwitchStep.Company)?.let { OwnedCompany(it.code, targetName) }
            runSwitch(target, targetName, showSession = true, freshLink, perform)
        }
    }

    /**
     * Cambio de sesion a [target] (nulo = el servidor): uno solo a la vez, se espera la respuesta y solo entonces se pide el arbol de
     * la empresa nueva con el token nuevo ([freshLink]). Si falla, la sesion no cambio y el aviso dice por que. Con [showSession] la
     * vista pasa a la empresa de la sesion; sin el, «Todas» se mantiene (abrir una funcion de otra empresa desde su arbol).
     */
    suspend fun runSwitch(
        target: OwnedCompany?,
        targetName: String,
        showSession: Boolean,
        freshLink: () -> SidebarConnection?,
        perform: suspend (OwnedCompany?) -> String?,
    ): Boolean {
        val ticket = machine.begin() ?: return false
        // Lo que estuviera cargandose de la empresa anterior ya no se aplica.
        epoch.bump()
        switching = true
        notice = tr("Entrando a {0}...", targetName)
        try {
            val failure = perform(target)
            if (failure != null) {
                notice = failure
                return false
            }
            notice = null
            freshLink()?.let { connection = it }
            if (showSession) saveSelection(null)
            if (!viewingAll) {
                // Nada de la empresa anterior queda a la vista bajo el nombre de la nueva.
                nodes = emptyList()
                phase = SidebarPhase.Loading
                home.clear()
                // Al entrar al servidor la empresa anterior deja de estar marcada mientras llega su arbol.
                selected = target?.code
                // Los resumenes de la empresa nueva salen a la vez que su arbol, sin esperar a que termine el cambio.
                loadTreeAndHome()
            }
            return true
        } finally {
            machine.finish(ticket)
            switching = machine.busy
        }
    }

    /** Pide los modulos de una empresa que llego con loaded = false, al desplegarla. */
    suspend fun loadCompany(company: UiSidebarNode) {
        val link = connection ?: return
        val code = company.companyCode ?: return
        if (company.id in loadingCompanies) return
        val ticket = epoch.value
        loadingCompanies = loadingCompanies + company.id
        companyErrors = companyErrors - company.id
        try {
            val result = fetch(link, SidebarQuery.Company(code))
            // Respuesta de antes de un cambio de empresa o de otra carga del arbol: se descarta.
            if (!epoch.isCurrent(ticket)) return
            when (result) {
                is SidebarLoad.Loaded -> nodes = withCompanyModules(nodes, company.id, sanitizeSidebar(result.sidebar.nodes))
                // La empresa ya no esta disponible: se quita sin avisar (y sus modulos de ajustes, si los hubiera).
                SidebarLoad.NotFound -> {
                    nodes = withoutSidebarNode(nodes, company.id)
                    settings = settings.filter { it.companyCode != code }
                }
                is SidebarLoad.Failed -> companyErrors = companyErrors + (company.id to result.message)
            }
        } finally {
            // Tambien si la carga se cancela (la empresa se pliega o la pantalla sale): si no, quedaria cargando para siempre.
            loadingCompanies = loadingCompanies - company.id
        }
    }

    private fun apply(sidebar: UiSidebar) {
        val tree = sanitizeSidebar(sidebar.nodes)
        nodes = tree
        settings = sanitizeSidebar(sidebar.settings.orEmpty())
        selector = sidebar.selector?.takeIf { it.options.isNotEmpty() }
        selected = sidebar.selected
        // La primera vez todo va plegado (salvo una empresa con un modulo); despues manda lo que dejo el usuario.
        if (!foldStored) expanded = defaultExpandedIds(tree)
        loadingCompanies = emptySet()
        companyErrors = emptyMap()
        errorMessage = null
        phase = SidebarPhase.Ready
    }

    private suspend fun fetch(link: SidebarConnection, query: SidebarQuery): SidebarLoad {
        val api = try {
            SidebarApi(link.serverUrl)
        } catch (_: IllegalArgumentException) {
            return SidebarLoad.Failed(tr("No se pudo cargar el menú."))
        }
        return try {
            api.load(link.accessToken, link.companyCode, query)
        } finally {
            api.close()
        }
    }
}
