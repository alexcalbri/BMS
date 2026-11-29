package com.ideasdeveloper.bms.modules.crm.providers

import com.ideasdeveloper.bms.server.extensions.ExtensionProblems
import java.util.concurrent.ConcurrentHashMap

/**
 * Lo que el CRM hace cuando el codigo de una extension falla (CRM_EXTENSION_API.md 2.2). Cada llamada del CRM a un gancho de una
 * extension pasa por aqui: un [LinkageError] (la extension se compilo contra otra version del CRM o del Core: NoSuchMethodError,
 * NoClassDefFoundError...) y una [Exception] se tratan igual, se aislan por extension y el resto del CRM sigue. Cualquier otro
 * [Throwable] (OutOfMemoryError...) no se toca.
 *
 * El fallo se registra UNA vez por extension y parte, solo con la clase del error: nunca con argumentos de herramientas, textos de
 * mensajes ni datos de clientes.
 *
 * Ademas avisa a Core con [ExtensionProblems.report] (C0.5) para que el panel del servidor marque la extension: solo recibe la
 * extension, la parte y el propio error. Core guarda la clase del error y, solo si es un LinkageError, su texto, que nombra clases y
 * miembros y nunca datos de una empresa; el de cualquier otra excepcion no se guarda.
 */
internal object CrmProviderGuard {
    private val log = org.slf4j.LoggerFactory.getLogger("CrmScreenProviders")

    // "<extension>/<parte>" ya avisados: el aviso sale una vez, no en cada lectura.
    private val warned = ConcurrentHashMap.newKeySet<String>()

    fun isolates(failure: Throwable): Boolean = failure is Exception || failure is LinkageError

    /** [block] de la extension [extensionId], o el valor neutro [fallback] (con un aviso la primera vez) si falla; solo omite a esa extension. */
    inline fun <T> call(extensionId: String, part: String, fallback: T, block: () -> T): T = try {
        block()
    } catch (failure: Throwable) {
        if (!isolates(failure)) throw failure
        report(extensionId, part, failure)
        fallback
    }

    /** Como [call], pero el valor neutro se calcula solo si hace falta (por ejemplo, un aviso para la pantalla). */
    inline fun <T> callOr(extensionId: String, part: String, fallback: () -> T, block: () -> T): T = try {
        block()
    } catch (failure: Throwable) {
        if (!isolates(failure)) throw failure
        report(extensionId, part, failure)
        fallback()
    }

    /** Ejecuta [block]; devuelve null si fue bien, o el fallo aislado (ya registrado) si lanzo una excepcion o un [LinkageError]. */
    inline fun attempt(extensionId: String, part: String, block: () -> Unit): Throwable? = try {
        block()
        null
    } catch (failure: Throwable) {
        if (!isolates(failure)) throw failure
        report(extensionId, part, failure)
        failure
    }

    /**
     * Como [attempt], pero dentro de un SAVEPOINT de [connection]: si el gancho falla, se deshace SOLO lo que el gancho escribio. Sin esto, un
     * fallo SQL de una extension deja abortada la transaccion de PostgreSQL y el CRM pierde lo que ya llevaba escrito (el mensaje entrante).
     * Sin transaccion abierta (autoCommit) no hay savepoint y funciona como [attempt].
     */
    inline fun attemptIn(connection: java.sql.Connection, extensionId: String, part: String, block: () -> Unit): Throwable? {
        val savepoint = try {
            if (connection.autoCommit) null else connection.setSavepoint()
        } catch (failure: java.sql.SQLException) {
            null
        }
        val failure = attempt(extensionId, part, block)
        if (savepoint != null) {
            try {
                if (failure != null) connection.rollback(savepoint)
                connection.releaseSavepoint(savepoint)
            } catch (ignored: java.sql.SQLException) {
                // Nada que deshacer: si la conexion esta rota, el commit del CRM lo dira.
            }
        }
        return failure
    }

    /** Registra el fallo de [part] de la extension: un aviso por extension y parte. */
    fun report(extensionId: String, part: String, failure: Throwable) {
        if (warned.add("$extensionId/$part")) log.warn("Extension {}: {} fallo ({})", extensionId, part, failure.javaClass.name)
        // Core lo apunta una sola vez por extension y parte; informar nunca debe romper la llamada que ya fallo.
        try {
            ExtensionProblems.report(extensionId, part, failure)
        } catch (reporting: Throwable) {
            if (!isolates(reporting)) throw reporting
        }
    }
}
