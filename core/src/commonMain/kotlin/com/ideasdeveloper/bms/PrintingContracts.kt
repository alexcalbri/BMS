package com.ideasdeveloper.bms

/**
 * Contrato compartido de la impresión desde la app (Core 0.29.0): el permiso con que se configuran las impresoras de un equipo
 * y la regla de las claves de destino. Lo declara el módulo Empresa y lo lee el Core; ningún otro módulo se nombra.
 */
object PrintingIds {
    /** Permiso de la empresa: «Configurar las impresoras de este equipo» (Ajustes > Impresoras de este equipo en la app). */
    const val ManagePrinters = "empresa.printers.manage"

    /** Forma de la clave de un destino de impresión dentro de su módulo; la app la guarda como `<moduleId>.<clave>`. */
    const val TargetKeyPattern = "[a-z][a-z0-9_:-]{0,60}"

    /** Copias que puede pedir un trabajo de impresión. */
    const val MaxCopies = 3
}
