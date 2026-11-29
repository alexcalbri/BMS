package com.ideasdeveloper.bms.server.platform.health

import com.ideasdeveloper.bms.ModuleVersion
import java.nio.file.Path
import java.util.Properties
import java.util.jar.JarFile

/**
 * What every module and extension jar says about the Core it was compiled with (CRM_EXTENSION_API.md C0.6): the entry
 * `META-INF/bms-build.properties`, with no date so the jar stays reproducible. It lets the server refuse a package
 * built for an older binary API before it fails inside a request, and lets the panel show which Core built it.
 */
object PackageBuildMetadata {
    const val EntryName = "META-INF/bms-build.properties"

    /** [coreVersion] is the Core that compiled the jar; [coreApiSince] the binary API baseline that Core declared (blank when none). */
    data class BuildInfo(val coreVersion: String, val coreApiSince: String?)

    fun render(coreVersion: String, coreApiSince: String?): ByteArray =
        "coreVersion=$coreVersion\ncoreApiSince=${coreApiSince.orEmpty()}\n".toByteArray()

    /** The build info inside [jar], or null when it has none (a package built before Core 0.16.0) or cannot be read. */
    fun read(jar: Path): BuildInfo? = runCatching {
        JarFile(jar.toFile()).use { file ->
            val entry = file.getJarEntry(EntryName) ?: return@use null
            val properties = Properties().apply { file.getInputStream(entry).use { load(it) } }
            val version = properties.getProperty("coreVersion")?.trim()?.takeIf { it.isNotEmpty() } ?: return@use null
            BuildInfo(version, properties.getProperty("coreApiSince")?.trim()?.takeIf { it.isNotEmpty() })
        }
    }.getOrNull()

    /**
     * Why a jar with [info] must not be loaded by a Core whose binary API baseline is [baseline], or null when it can.
     * A jar without metadata or built by a Core below the baseline was compiled against a binary API that no longer exists.
     */
    fun loadProblem(info: BuildInfo?, baseline: String? = CoreApiSince): String? {
        val required = baseline?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val built = info?.coreVersion
        if (built != null && ModuleVersion.compare(built, required) >= 0) return null
        return "compilado para Core ${built ?: "anterior a 0.16.0"}; este Core exige ≥ $required"
    }
}
