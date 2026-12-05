package com.ideasdeveloper.bms.app.features.shell.ui

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import com.ideasdeveloper.bms.ui.UiAction

/**
 * Abre el menu lateral en pantallas estrechas (cajon). Es nulo donde la barra lateral va fija o no hay: la barra superior solo
 * dibuja el boton del menu cuando hay algo que abrir.
 */
val LocalSidebarToggle = staticCompositionLocalOf<(() -> Unit)?> { null }

/**
 * Verdadero cuando la barra lateral de la app ya muestra la navegacion de los modulos: el modulo oculta la suya
 * (UiNavigation de la pantalla) para no duplicarla. Falso con servidores anteriores, mientras carga o si fallo.
 */
val LocalSidebarShowsNavigation = compositionLocalOf { false }

/**
 * Abre el destino de una tarjeta de resumen con el mismo mecanismo que una funcion de la barra lateral (cambia de empresa con la
 * verificacion de siempre y luego abre el modulo con la accion): (moduleId, accion, switchToCompany, empresa del destino, su nombre).
 * Nulo fuera de la vista principal con barra lateral.
 */
internal val LocalSummaryOpener = staticCompositionLocalOf<SummaryOpener?> { null }

internal fun interface SummaryOpener {
    fun open(moduleId: String, action: UiAction?, switchToCompany: String?, companyCode: String?, companyName: String?)
}
