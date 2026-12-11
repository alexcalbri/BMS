// Ayudas de SQL comunes de la extension Inmobiliaria: transacciones, bloqueos, enlace de parametros y lectura de columnas.

package com.ideasdeveloper.bms.extensions.inmobiliaria

import com.ideasdeveloper.bms.server.i18n.tr
import java.math.BigDecimal
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Types
import java.time.LocalDate
import java.util.UUID

/** Ayudas de SQL que comparten [InmobiliariaPropiedadesStore] y [InmobiliariaTransaccionesStore]; no tocan tablas. */
internal object InmobiliariaSql {
    const val MaxPageSize = 200

    // ── Transacciones de base de datos ──

    /**
     * Corre [block] de forma atomica: si la conexion esta en autocommit abre y cierra la transaccion aqui; si el llamador
     * ya abrio una (la desinstalacion, otra operacion mayor) solo corre [block] y deja que el llamador confirme o deshaga.
     */
    fun <T> inTransaction(tenant: Connection, block: () -> T): T {
        if (!tenant.autoCommit) return block()
        tenant.autoCommit = false
        try {
            val result = block()
            tenant.commit()
            return result
        } catch (failure: Throwable) {
            runCatching { tenant.rollback() }
            throw failure
        } finally {
            tenant.autoCommit = true
        }
    }

    // ── Auxiliares de SQL ──

    internal fun PreparedStatement.uuid(index: Int, value: UUID?) = if (value == null) setNull(index, Types.OTHER) else setObject(index, value)

    internal fun PreparedStatement.decimal(index: Int, value: BigDecimal?) = if (value == null) setNull(index, Types.NUMERIC) else setBigDecimal(index, value)

    internal fun PreparedStatement.date(index: Int, value: LocalDate?) = if (value == null) setNull(index, Types.DATE) else setObject(index, value)

    internal fun PreparedStatement.int(index: Int, value: Int?) = if (value == null) setNull(index, Types.INTEGER) else setInt(index, value)

    internal fun PreparedStatement.long(index: Int, value: Long?) = if (value == null) setNull(index, Types.BIGINT) else setLong(index, value)

    // Parametros de las busquedas dinamicas: solo valores no nulos.
    internal fun PreparedStatement.bindAll(params: List<Any>) {
        params.forEachIndexed { offset, value ->
            val index = offset + 1
            when (value) {
                is UUID -> setObject(index, value)
                is String -> setString(index, value)
                is BigDecimal -> setBigDecimal(index, value)
                is LocalDate -> setObject(index, value)
                is Int -> setInt(index, value)
                else -> throw IllegalArgumentException("Tipo de parametro no soportado: ${value.javaClass.name}")
            }
        }
    }

    internal fun likePattern(text: String): String =
        "%" + text.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

    internal fun uuidArray(tenant: Connection, ids: Collection<UUID>) = tenant.createArrayOf("uuid", ids.toTypedArray())

    internal fun ResultSet.uuidOrNull(column: String): UUID? = getObject(column, UUID::class.java)

    internal fun ResultSet.dateOrNull(column: String): LocalDate? = getObject(column, LocalDate::class.java)

    // ── Bloqueos ──

    internal fun advisoryLock(tenant: Connection, key: Long) {
        tenant.prepareStatement("SELECT pg_advisory_xact_lock(?)").use { query ->
            query.setLong(1, key)
            query.execute()
        }
    }

}
