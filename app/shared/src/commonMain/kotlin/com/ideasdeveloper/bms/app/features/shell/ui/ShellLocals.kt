package com.ideasdeveloper.bms.app.features.shell.ui

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf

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
