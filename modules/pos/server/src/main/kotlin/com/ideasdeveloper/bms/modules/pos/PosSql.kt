// Ayudas de SQL del Punto de venta: transacciones y marcadores de LIKE. Todo el SQL del modulo va parametrizado.

package com.ideasdeveloper.bms.modules.pos

import java.sql.Connection

internal object PosSql {
    /**
     * Ejecuta [block] en una transaccion: commit si termina, rollback si falla, y restaura el autoCommit.
     * Si la conexion ya esta dentro de una transaccion (autoCommit apagado) se une a ella y su dueno decide.
     */
    fun <T> transaction(connection: Connection, block: () -> T): T {
        if (!connection.autoCommit) return block()
        connection.autoCommit = false
        try {
            val result = block()
            connection.commit()
            return result
        } catch (failure: Throwable) {
            runCatching { connection.rollback() }
            throw failure
        } finally {
            runCatching { connection.autoCommit = true }
        }
    }

    /**
     * Bloqueo de la empresa dentro de la transaccion actual: serializa las escrituras que cuentan algo y luego insertan (limites, solapes, tasa por defecto).
     * Se toma sobre la fila unica de pos_settings y se suelta al terminar la transaccion.
     */
    fun lockCompany(connection: Connection) {
        connection.createStatement().use { it.executeQuery("SELECT 1 FROM pos_settings WHERE id = 1 FOR UPDATE").use { rows -> rows.next() } }
    }

    /** Escapa `\`, `%` y `_` para un LIKE ... ESCAPE '\'. */
    fun escapeLike(text: String): String = text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
}
