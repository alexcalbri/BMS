package com.ideasdeveloper.bms.ui

import kotlinx.serialization.Serializable

/*
 * Destinos de impresión que declaran los módulos (GET /modules/print-targets, Core 0.29.0). La app los agrupa por módulo y deja
 * asignar una impresora del equipo a cada uno; guarda la asignación con la clave global `<moduleId>.<clave>`.
 */

/** Un destino de un módulo: [key] (`PrintingIds.TargetKeyPattern`) y el nombre que ve la persona ("Recibos", "Cocina"). */
@Serializable
data class UiPrintTarget(val key: String, val label: String)

@Serializable
data class UiPrintTargetGroup(val moduleId: String, val moduleName: String, val targets: List<UiPrintTarget>)

/**
 * La respuesta de la ruta. [canConfigure]: el usuario tiene `empresa.printers.manage` ahora mismo (lo calcula el servidor con los
 * permisos en vivo); sin él la app imprime con lo ya configurado pero no deja cambiar las impresoras del equipo.
 */
@Serializable
data class UiPrintTargets(val groups: List<UiPrintTargetGroup> = emptyList(), val canConfigure: Boolean = false)
