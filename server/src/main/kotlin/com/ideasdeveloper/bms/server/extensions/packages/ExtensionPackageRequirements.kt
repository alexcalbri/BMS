package com.ideasdeveloper.bms.server.extensions.packages

import com.ideasdeveloper.bms.ModuleVersion
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModuleRequirementProblem
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What extension.json says beyond [com.ideasdeveloper.bms.server.extensions.ExtensionManifest], read apart so the
 * manifest (frozen) never gains a parameter (CRM_EXTENSION_API.md 1.6 and C0.6).
 */
@Serializable
data class ExtensionPackageRequirements(val minCoreVersion: String? = null) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** The requirements in an extension.json text; none when it cannot be read (the manifest decoder reports that). */
        fun parse(extensionJson: String): ExtensionPackageRequirements =
            runCatching { json.decodeFromString(serializer(), extensionJson) }.getOrDefault(ExtensionPackageRequirements())
    }
}

/** The minimum Core an extension asks for, checked when it is offered and when it is built. */
object ExtensionRequirementGate {
    const val NeedsCore = "EXTENSION_NEEDS_CORE"

    /** Problem when [coreVersion] is below [minCoreVersion]; no minimum, no problem. */
    fun coreProblem(minCoreVersion: String?, coreVersion: String): ModuleRequirementProblem? {
        val minimum = minCoreVersion?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (ModuleVersion.compare(coreVersion, minimum) >= 0) return null
        return ModuleRequirementProblem(
            NeedsCore,
            tr("Esta extension necesita el Core {0} o superior; el servidor tiene {1}. Actualiza el servidor primero.", minimum, coreVersion),
        )
    }
}
