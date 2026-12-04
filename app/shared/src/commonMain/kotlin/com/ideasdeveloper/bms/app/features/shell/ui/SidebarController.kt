package com.ideasdeveloper.bms.app.features.shell.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.theme.PersistentPreferences
import com.ideasdeveloper.bms.app.features.shell.data.SidebarApi
import com.ideasdeveloper.bms.app.features.shell.data.SidebarLoad
import com.ideasdeveloper.bms.app.features.shell.data.SidebarQuery
import com.ideasdeveloper.bms.ui.UiSidebar
import com.ideasdeveloper.bms.ui.UiSidebarNode
import com.ideasdeveloper.bms.ui.UiSidebarOption
import com.ideasdeveloper.bms.ui.UiSidebarSelector

internal enum class SidebarPhase {
    // Pidiendo la barra por primera vez.
    Loading,

    // Hay barra lateral: sustituye a la rejilla de inicio.
    Ready,

    // El servidor es anterior al Core 0.19.0 (404): la app sigue con la rejilla.
    Unsupported,

    // El servidor no pudo darla (red, 5xx): se ofrece reintentar y la rejilla sigue a la vista.
    Failed,
}

// Datos de la sesion con los que se piden los menus.
internal class SidebarConnection(val serverUrl: String, val accessToken: String, val companyCode: String?)

/**
 * Estado de la barra lateral: el arbol que dio el servidor, que esta plegado (se recuerda por usuario y dispositivo, con el
 * id del nodo como clave), la opcion del selector y la funcion marcada. Vive por encima de la navegacion para no volver a pedir
 * el arbol en cada pantalla.
 */
@Stable
internal class SidebarController(userId: String) {
    private val foldKey = "sidebar.fold.$userId"
    private val selectionKey = "sidebar.selection.$userId"
    private var foldStored: Boolean
    private var connection: SidebarConnection? = null

    var phase by mutableStateOf(SidebarPhase.Loading)
        private set
    var nodes by mutableStateOf<List<UiSidebarNode>>(emptyList())
        private set
    var selector by mutableStateOf<UiSidebarSelector?>(null)
        private set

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
    var switching by mutableStateOf(false)
    var loadingCompanies by mutableStateOf<Set<String>>(emptySet())
        private set
    var companyErrors by mutableStateOf<Map<String, String>>(emptyMap())
        private set

    // Lo que eligio el usuario en el selector; nulo = la empresa de la sesion.
    var chosen by mutableStateOf<SidebarQuery?>(null)
        private set

    init {
        val saved = decodeFold(PersistentPreferences.get(foldKey))
        foldStored = saved != null
        expanded = saved.orEmpty()
        // La opcion del selector tambien se recuerda: "*" = Todas, otro valor = codigo de empresa, vacio = la de la sesion.
        chosen = PersistentPreferences.get(selectionKey)?.takeIf { it.isNotBlank() }?.let { id ->
            if (id == UiSidebarOption.AllId) SidebarQuery.All else SidebarQuery.Company(id)
        }
    }

    fun connect(connection: SidebarConnection) {
        this.connection = connection
    }

    fun isExpanded(id: String): Boolean = id in expanded

    fun toggle(id: String) {
        expanded = if (id in expanded) expanded - id else expanded + id
        foldStored = true
        PersistentPreferences.set(foldKey, encodeFold(expanded))
    }

    /** Pide el arbol de la opcion elegida (o de la empresa de la sesion). Con los nodos ya a la vista no los quita mientras llega. */
    suspend fun load() {
        val link = connection ?: return
        if (nodes.isEmpty()) phase = SidebarPhase.Loading
        val query = chosen ?: SidebarQuery.Default
        var result = fetch(link, query)
        if (result is SidebarLoad.NotFound && query != SidebarQuery.Default) {
            // La empresa elegida ya no esta disponible: se vuelve a la de la sesion.
            saveSelection(null)
            result = fetch(link, SidebarQuery.Default)
        }
        // La opcion guardada ya no se ofrece (perdio acceso a esa empresa o al selector): se vuelve a la de la sesion sin avisar.
        val loaded = (result as? SidebarLoad.Loaded)?.sidebar
        val saved = chosen
        if (loaded != null && saved != null && query == saved) {
            val options = loaded.selector?.options
            val known = options != null && (saved is SidebarQuery.All || options.any { it.id == (saved as? SidebarQuery.Company)?.code })
            if (!known) {
                saveSelection(null)
                result = fetch(link, SidebarQuery.Default)
            }
        }
        when (result) {
            is SidebarLoad.Loaded -> apply(result.sidebar)
            SidebarLoad.NotFound -> phase = SidebarPhase.Unsupported
            is SidebarLoad.Failed -> if (phase != SidebarPhase.Ready) {
                phase = SidebarPhase.Failed
                errorMessage = result.message
            }
        }
    }

    // Guarda la opcion elegida (nula = la empresa de la sesion) por usuario y dispositivo.
    private fun saveSelection(query: SidebarQuery?) {
        chosen = query
        PersistentPreferences.set(
            selectionKey,
            when (query) {
                null, SidebarQuery.Default -> ""
                SidebarQuery.All -> UiSidebarOption.AllId
                is SidebarQuery.Company -> query.code
            },
        )
    }

    /** El usuario elige una opcion del selector: una empresa o «Todas». */
    suspend fun choose(optionId: String) {
        saveSelection(if (optionId == UiSidebarOption.AllId) SidebarQuery.All else SidebarQuery.Company(optionId))
        load()
    }

    /** Pide los modulos de una empresa que llego con loaded = false, al desplegarla. */
    suspend fun loadCompany(company: UiSidebarNode) {
        val link = connection ?: return
        val code = company.companyCode ?: return
        if (company.id in loadingCompanies) return
        loadingCompanies = loadingCompanies + company.id
        companyErrors = companyErrors - company.id
        when (val result = fetch(link, SidebarQuery.Company(code))) {
            is SidebarLoad.Loaded -> nodes = withCompanyModules(nodes, company.id, sanitizeSidebar(result.sidebar.nodes))
            // La empresa ya no esta disponible: se quita sin avisar.
            SidebarLoad.NotFound -> nodes = withoutSidebarNode(nodes, company.id)
            is SidebarLoad.Failed -> companyErrors = companyErrors + (company.id to result.message)
        }
        loadingCompanies = loadingCompanies - company.id
    }

    private fun apply(sidebar: UiSidebar) {
        val tree = sanitizeSidebar(sidebar.nodes)
        nodes = tree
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
            return SidebarLoad.Failed(tr("No se pudo cargar el menu."))
        }
        return try {
            api.load(link.accessToken, link.companyCode, query)
        } finally {
            api.close()
        }
    }
}
