package com.ideasdeveloper.bms.app.features.shell.ui

import com.ideasdeveloper.bms.app.features.shell.data.SidebarQuery
import com.ideasdeveloper.bms.ui.UiSidebarOption

// Logica pura (sin Compose) del selector de empresa de la barra lateral: que hace cada opcion, un solo cambio en curso y descarte de
// respuestas obsoletas. La unica fuente de verdad de la empresa es la sesion; el selector solo le anade la vista «Todas».

/** Lo que hay que hacer al elegir [optionId] en el selector. */
internal sealed interface SelectorPick {
    // Ya es la vista actual.
    data object Same : SelectorPick

    // «Todas»: arbol y resumenes de todas las empresas, sin tocar la sesion.
    data object ShowAll : SelectorPick

    // Estando en «Todas», volver a la empresa que ya tiene la sesion: sin cambio de sesion.
    data object ShowSession : SelectorPick

    // Otra empresa (o el servidor): cambio de sesion real, con su verificacion en dos pasos.
    data class Switch(val step: SwitchStep) : SelectorPick
}

// Entrada del selector para volver al contexto «Servidor» (la pone la app, no el servidor de menus): solo para quien puede entrar a
// empresas y esta dentro de una. Hace el mismo cambio de sesion (destino nulo) que hacia el menu del titulo.
internal const val ServerOptionId = "@server"

internal fun selectorPick(optionId: String, viewingAll: Boolean, sessionCompany: String?, workspaceCompany: String?): SelectorPick {
    if (optionId == ServerOptionId) return if (sessionCompany == null) SelectorPick.Same else SelectorPick.Switch(SwitchStep.Server)
    if (optionId == UiSidebarOption.AllId) return if (viewingAll) SelectorPick.Same else SelectorPick.ShowAll
    // La sesion del servidor cuenta como estar en su espacio de trabajo.
    val inSession = optionId == sessionCompany || (sessionCompany == null && optionId == workspaceCompany)
    return when {
        inSession -> if (viewingAll) SelectorPick.ShowSession else SelectorPick.Same
        optionId == workspaceCompany -> SelectorPick.Switch(SwitchStep.Server)
        else -> SelectorPick.Switch(SwitchStep.Company(optionId))
    }
}

/**
 * Tras un cambio de sesion real (otra empresa o el servidor) la pantalla abierta es de la empresa anterior: puede no existir en la
 * nueva (el servidor no tiene modulos de empresa) o no estar activada. Se vuelve al inicio en cuanto la sesion cambia, sin esperar
 * a que llegue el menu nuevo (si no, la pantalla vieja se ve con la sesion nueva y dice que requiere una empresa). Elegir «Todas» o
 * volver a la empresa de la sesion no cambia la sesion: el inicio se abre al terminar de cargar la vista.
 */
internal fun homeRightAfterSessionSwitch(pick: SelectorPick): Boolean = pick is SelectorPick.Switch

/**
 * «Todas» solo cambia la vista (datos y resumenes), no la sesion: la identidad y el aviso de la empresa de la sesion no dicen nada de
 * lo que se ve. Con «Todas» el encabezado nombra todas las empresas y no muestra el aviso de entrada de dueno del servidor. Una
 * observacion («ver como») sigue mostrando la empresa observada.
 */
internal fun showsAllCompaniesHeader(viewingAll: Boolean, observing: Boolean): Boolean = viewingAll && !observing

/**
 * Lo recordado entre sesiones del selector. Solo «Todas» se recuerda (no toca la sesion): una empresa concreta ya la recuerda la
 * propia sesion, asi que al arrancar el selector muestra la de la sesion y nunca cambia de empresa por si solo. Cualquier otro
 * valor guardado (versiones anteriores guardaban el codigo de empresa) se ignora.
 */
internal fun restoredView(stored: String?): SidebarQuery? =
    if (stored == UiSidebarOption.AllId) SidebarQuery.All else null

internal fun storedView(query: SidebarQuery?): String = if (query == SidebarQuery.All) UiSidebarOption.AllId else ""

/** Un solo cambio de empresa en curso; el siguiente espera a que termine (quien lo pide recibe null y no lo lanza). */
internal class SwitchMachine {
    private var last = 0
    private var running: Int? = null

    val busy: Boolean get() = running != null

    /** Numero del cambio que empieza, o null si ya hay uno en curso. */
    fun begin(): Int? {
        if (running != null) return null
        last += 1
        running = last
        return last
    }

    /** Termina el cambio [ticket]; falso si ya no era el que estaba en curso. */
    fun finish(ticket: Int): Boolean {
        if (running != ticket) return false
        running = null
        return true
    }
}

/** Contador de generacion: el resultado de una carga solo se aplica si no empezo otra (o un cambio de empresa) despues. */
internal class LoadEpoch {
    var value: Int = 0
        private set

    fun bump(): Int {
        value += 1
        return value
    }

    fun isCurrent(ticket: Int): Boolean = ticket == value
}
