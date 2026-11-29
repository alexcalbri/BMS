package com.ideasdeveloper.bms.modules.hotspot

import com.ideasdeveloper.bms.modules.hotspot.api.HotspotControllerValidation
import com.ideasdeveloper.bms.modules.hotspot.api.NetworkControllerException
import com.ideasdeveloper.bms.server.extensions.ExtensionProblems
import java.util.concurrent.ConcurrentHashMap

/**
 * Lo que el hotspot hace cuando el codigo de una extension de controlador falla (BOUNDARY_CLEANUP.md 2.1.1; igual que la guarda del CRM).
 * Cada llamada del hotspot a un gancho de una extension pasa por aqui: un [LinkageError] (la extension se compilo contra otra version del
 * hotspot o del Core) y una [Exception] se aislan por extension y el resto del hotspot sigue. Cualquier otro [Throwable] no se toca.
 * [NetworkControllerException] y [HotspotControllerValidation] no son fallos: son la respuesta normal de un controlador que no pudo hacer
 * lo pedido, y pasan intactas a quien llamo.
 *
 * El fallo se registra UNA vez por extension y parte, solo con la clase del error (nunca con ajustes, claves ni datos de visitantes), y
 * avisa a Core con [ExtensionProblems.report] para que el panel del servidor marque la extension.
 */
internal object HotspotProviderGuard {
    private val log = org.slf4j.LoggerFactory.getLogger("HotspotProviderGuard")

    // "<extension>/<parte>" ya avisados: el aviso sale una vez, no en cada lectura.
    private val warned = ConcurrentHashMap.newKeySet<String>()

    fun isolates(failure: Throwable): Boolean =
        (failure is Exception || failure is LinkageError) && failure !is NetworkControllerException && failure !is HotspotControllerValidation

    /** [block] de la extension [extensionId], o el valor neutro [fallback] (con un aviso la primera vez) si falla; solo omite a esa extension. */
    inline fun <T> call(extensionId: String, part: String, fallback: T, block: () -> T): T = callOr(extensionId, part, { fallback }, block)

    /** Como [call], pero el valor neutro se calcula solo si hace falta (puede lanzar la excepcion que el llamador espera). */
    inline fun <T> callOr(extensionId: String, part: String, fallback: () -> T, block: () -> T): T = try {
        block()
    } catch (failure: Throwable) {
        if (!isolates(failure)) throw failure
        report(extensionId, part, failure)
        fallback()
    }

    /**
     * Como [call] para un gancho que recibe la conexion de la empresa: dentro de un SAVEPOINT, para que un fallo SQL de la extension no deje
     * abortada la transaccion de PostgreSQL del hotspot (lo que ya escribio, p. ej. el registro de actividad, se conserva). Sin transaccion
     * abierta (autoCommit) no hay savepoint y funciona como [call].
     */
    inline fun callIn(connection: java.sql.Connection, extensionId: String, part: String, block: () -> Unit) {
        val savepoint = try {
            if (connection.autoCommit) null else connection.setSavepoint()
        } catch (failure: java.sql.SQLException) {
            null
        }
        var failed = false
        try {
            block()
        } catch (failure: Throwable) {
            if (!isolates(failure)) throw failure
            failed = true
            report(extensionId, part, failure)
        }
        if (savepoint != null) {
            try {
                if (failed) connection.rollback(savepoint)
                connection.releaseSavepoint(savepoint)
            } catch (ignored: java.sql.SQLException) {
                // Nada que deshacer: si la conexion esta rota, el commit del hotspot lo dira.
            }
        }
    }

    /** Registra el fallo de [part] de la extension: un aviso por extension y parte. */
    fun report(extensionId: String, part: String, failure: Throwable) {
        if (warned.add("$extensionId/$part")) log.warn("Extension {}: {} fallo ({})", extensionId, part, failure.javaClass.name)
        // Core lo apunta una sola vez por extension y parte; informar nunca debe romper la llamada que ya fallo.
        try {
            ExtensionProblems.report(extensionId, part, failure)
        } catch (reporting: Throwable) {
            if (reporting !is Exception && reporting !is LinkageError) throw reporting
        }
    }
}
