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

internal fun selectorPick(optionId: String, viewingAll: Boolean, sessionCompany: String?, workspaceCompany: String?): SelectorPick {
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
