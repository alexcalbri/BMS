package com.ideasdeveloper.bms.server.extensions

import com.ideasdeveloper.bms.server.platform.health.PackageHealth
import org.slf4j.LoggerFactory

/**
 * How a module tells the server that an extension it hosts failed (CRM_EXTENSION_API.md C0.5). The CRM wraps each
 * extension provider; when one throws, it calls [report] and keeps serving the others, and the server panel marks that
 * extension as having a problem instead of the failure staying in a log nobody reads.
 *
 * Without a receiver (before startup, or in tests that do not set one) it does nothing.
 */
object ExtensionProblems {
    @Volatile
    private var receiver: PackageHealth? = null

    /**
     * A module reports that the extension [extensionId] failed in [part] (for example "mcpTools" or "screen").
     * Never pass data of a company: only the kind of the failure is kept, except for the name that a missing-class or missing-member error carries, which
     * only names classes and members.
     */
    fun report(extensionId: String, part: String, failure: Throwable) {
        val health = receiver ?: return
        val error = describe(failure)
        if (health.report("extension", extensionId, null, part, error)) {
            LoggerFactory.getLogger("ExtensionProblems").error("Extension '{}' fallo en {}: {}. El resto sigue funcionando.", extensionId, part, error.take(300))
        }
    }

    // Names of classes and members only: letters, digits and the punctuation of a descriptor ("'void a.B.c(int)'"), never a URL or a value.
    private val symbolPattern = Regex("[A-Za-z0-9_$./;()\\[<>,' -]{1,200}")
    private val symbolErrors = setOf(
        "NoSuchMethodError", "NoSuchFieldError", "NoClassDefFoundError", "AbstractMethodError", "IllegalAccessError", "InstantiationError",
    )

    /**
     * What is kept of a failure: its class and, only for the errors that name a missing class or member, that name (first line, cut before
     * the message of the exception that made a static initializer fail, which can hold data). The cause is never read.
     */
    internal fun describe(failure: Throwable): String {
        if (failure !is LinkageError) return failure.javaClass.name
        val name = failure.javaClass.simpleName
        if (name !in symbolErrors) return name
        val symbol = failure.message?.lineSequence()?.firstOrNull()?.substringBefore(" Exception ")?.substringBefore("Caused by")?.trim()
        return if (symbol != null && symbolPattern.matches(symbol)) "$name: $symbol" else name
    }

    /** Set by the application at startup (null removes it). Not for modules. */
    internal fun receiveInto(health: PackageHealth?) {
        receiver = health
    }
}
