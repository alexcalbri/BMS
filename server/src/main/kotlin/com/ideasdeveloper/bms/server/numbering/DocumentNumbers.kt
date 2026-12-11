// Numeracion de documentos de los modulos (recibos, comandas, turnos...): series por modulo en la tabla document_sequences de la empresa.
// `next` va dentro de la transaccion que guarda el documento: la fila de la serie queda bloqueada hasta el commit, asi que no hay duplicados,
// y si la transaccion se revierte el numero vuelve a quedar libre (sin huecos). Pedir el numero al final de la transaccion, para bloquear lo menos posible.

package com.ideasdeveloper.bms.server.numbering

import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.viewas.ViewAsContext
import java.sql.Connection
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

enum class ResetPolicy(val code: String) {
    Never("never"), Yearly("yearly"), Monthly("monthly"), Daily("daily");

    companion object {
        fun of(code: String): ResetPolicy = entries.first { it.code == code }
    }
}

/** Como se define una serie: [prefix] admite las marcas {YYYY}, {YY} y {MM}; [timeZone] decide cuando cambia el periodo. */
data class SeriesSpec(
    val key: String,
    val label: String,
    val prefix: String = "",
    val padding: Int = 6,
    val reset: ResetPolicy = ResetPolicy.Never,
    val timeZone: String = "UTC",
)

data class DocumentNumber(val seriesKey: String, val period: String?, val value: Long, val formatted: String)

data class DocumentSeries(val spec: SeriesSpec, val nextValue: Long, val currentPeriod: String?)

/** Un dato de serie no valido; el mensaje se puede mostrar a la persona. */
class DocumentNumberException(message: String) : RuntimeException(message)

/** El numerador de un modulo: solo ve y toca sus propias series. Se obtiene con `ModuleAccessService.documentNumbersFor(moduleId)`. */
class ModuleDocumentNumbers internal constructor(val moduleId: String) {
    init {
        require(ModuleIdPattern.matches(moduleId)) { "Modulo no valido para la numeracion: $moduleId" }
    }

    // ── Series ──

    /** Crea la serie si falta; si ya existe no pisa su configuracion (idempotente). */
    fun define(tenant: Connection, spec: SeriesSpec) {
        ViewAsContext.requireNotObserving("definir una serie de numeracion")
        validate(spec.key, spec.label, spec.prefix, spec.padding, spec.timeZone)
        tenant.prepareStatement(
            "INSERT INTO document_sequences (module_id, series_key, label, prefix, padding, reset_policy, time_zone) VALUES (?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT (module_id, series_key) DO NOTHING"
        ).use { insert ->
            insert.setString(1, moduleId); insert.setString(2, spec.key); insert.setString(3, spec.label); insert.setString(4, spec.prefix)
            insert.setInt(5, spec.padding); insert.setString(6, spec.reset.code); insert.setString(7, spec.timeZone)
            insert.executeUpdate()
        }
    }

    /** Las series de este modulo, por clave. */
    fun list(tenant: Connection): List<DocumentSeries> =
        tenant.prepareStatement(
            "SELECT series_key, label, prefix, padding, reset_policy, time_zone, current_period, next_value FROM document_sequences WHERE module_id = ? ORDER BY series_key"
        ).use { query ->
            query.setString(1, moduleId)
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(
                            DocumentSeries(
                                SeriesSpec(rows.getString(1), rows.getString(2), rows.getString(3), rows.getInt(4), ResetPolicy.of(rows.getString(5)), rows.getString(6)),
                                rows.getLong(8), rows.getString(7),
                            )
                        )
                    }
                }
            }
        }

    /**
     * Cambia el formato de una serie. [nextValue] solo puede subir: uno menor que el actual se rechaza (volver atras repetiria numeros).
     * Cambiar el reinicio o la zona horaria no reinicia el contador por si solo.
     */
    fun configure(tenant: Connection, key: String, prefix: String, padding: Int, reset: ResetPolicy, timeZone: String, nextValue: Long?) {
        ViewAsContext.requireNotObserving("cambiar una serie de numeracion")
        validate(key, "x", prefix, padding, timeZone)
        if (nextValue != null && nextValue !in 1..MaxNextValue) throw DocumentNumberException(tr("El siguiente número debe estar entre 1 y {0}.", MaxNextValue))
        val current = lockSeries(tenant, key)
        if (nextValue != null && nextValue < current.nextValue) {
            throw DocumentNumberException(tr("El siguiente número no puede ser menor que el actual ({0}).", current.nextValue))
        }
        tenant.prepareStatement(
            "UPDATE document_sequences SET prefix = ?, padding = ?, reset_policy = ?, time_zone = ?, next_value = ?, updated_at = CURRENT_TIMESTAMP WHERE module_id = ? AND series_key = ?"
        ).use { update ->
            update.setString(1, prefix); update.setInt(2, padding); update.setString(3, reset.code); update.setString(4, timeZone)
            update.setLong(5, nextValue ?: current.nextValue); update.setString(6, moduleId); update.setString(7, key)
            update.executeUpdate()
        }
    }

    // ── Numeros ──

    /**
     * El siguiente numero de la serie [key], en el periodo de [at] segun su zona horaria. Exige una transaccion abierta (autoCommit apagado):
     * el bloqueo de la fila dura hasta el commit de quien llama. Se rechaza mientras se ve la app como otro usuario.
     */
    fun next(tenant: Connection, key: String, at: Instant = Instant.now()): DocumentNumber {
        ViewAsContext.requireNotObserving("tomar un numero de documento")
        check(!tenant.autoCommit) { "Tomar un numero de documento exige una transaccion abierta (autoCommit apagado)." }
        val series = lockSeries(tenant, key)
        val moment = at.atZone(zoneOf(series.timeZone))
        val calendarPeriod = periodOf(series.reset, moment)
        // A clock that goes back never reopens an earlier period: the counter stays in the one it already reached.
        val period = if (calendarPeriod != null && series.currentPeriod != null && calendarPeriod < series.currentPeriod) series.currentPeriod else calendarPeriod
        // The first use of a period keeps a counter set ahead by hand; a change to another period starts again at 1.
        val value = if (period != null && series.currentPeriod != null && period != series.currentPeriod) 1L else series.nextValue
        tenant.prepareStatement("UPDATE document_sequences SET next_value = ?, current_period = ?, updated_at = CURRENT_TIMESTAMP WHERE module_id = ? AND series_key = ?").use { update ->
            update.setLong(1, value + 1); update.setString(2, period); update.setString(3, moduleId); update.setString(4, key)
            update.executeUpdate()
        }
        return DocumentNumber(key, period, value, series.prefix.let { render(it, moment) } + value.toString().padStart(series.padding, '0'))
    }

    // ── Ayudas privadas ──

    private class Locked(val prefix: String, val padding: Int, val reset: ResetPolicy, val timeZone: String, val currentPeriod: String?, val nextValue: Long)

    private fun lockSeries(tenant: Connection, key: String): Locked =
        tenant.prepareStatement(
            "SELECT prefix, padding, reset_policy, time_zone, current_period, next_value FROM document_sequences WHERE module_id = ? AND series_key = ? FOR UPDATE"
        ).use { query ->
            query.setString(1, moduleId); query.setString(2, key)
            query.executeQuery().use { rows ->
                if (!rows.next()) throw DocumentNumberException(tr("La serie de numeración '{0}' no existe.", key))
                Locked(rows.getString(1), rows.getInt(2), ResetPolicy.of(rows.getString(3)), rows.getString(4), rows.getString(5), rows.getLong(6))
            }
        }

    private fun validate(key: String, label: String, prefix: String, padding: Int, timeZone: String) {
        if (!KeyPattern.matches(key)) throw DocumentNumberException(tr("La clave de la serie no es válida."))
        if (label.length !in 1..60) throw DocumentNumberException(tr("El nombre de la serie debe tener entre 1 y 60 caracteres."))
        if (prefix.length > 16 || !PrefixPattern.matches(prefix)) throw DocumentNumberException(tr("El prefijo admite hasta 16 caracteres: letras, números, espacio y _ . / # - {YYYY} {YY} {MM}."))
        if (padding !in 1..12) throw DocumentNumberException(tr("El relleno debe estar entre 1 y 12."))
        zoneOf(timeZone)
    }

    private fun zoneOf(timeZone: String): ZoneId = try {
        if (timeZone.isBlank() || timeZone.length > 64) throw DateTimeException("empty")
        ZoneId.of(timeZone)
    } catch (_: DateTimeException) {
        throw DocumentNumberException(tr("La zona horaria '{0}' no es válida.", timeZone))
    }

    private fun periodOf(reset: ResetPolicy, moment: ZonedDateTime): String? = when (reset) {
        ResetPolicy.Never -> null
        ResetPolicy.Yearly -> "%04d".format(moment.year)
        ResetPolicy.Monthly -> "%04d-%02d".format(moment.year, moment.monthValue)
        ResetPolicy.Daily -> "%04d-%02d-%02d".format(moment.year, moment.monthValue, moment.dayOfMonth)
    }

    private fun render(prefix: String, moment: ZonedDateTime): String = prefix
        .replace("{YYYY}", "%04d".format(moment.year))
        .replace("{YY}", "%02d".format(moment.year % 100))
        .replace("{MM}", "%02d".format(moment.monthValue))

    private companion object {
        val ModuleIdPattern = Regex("^[a-z][a-z0-9_]{0,62}$")
        val KeyPattern = Regex("^[a-z][a-z0-9_]{0,39}$")
        val PrefixPattern = Regex("^[A-Za-z0-9 _./#{}-]*$")
        const val MaxNextValue = 999_999_999_999_999L
    }
}
