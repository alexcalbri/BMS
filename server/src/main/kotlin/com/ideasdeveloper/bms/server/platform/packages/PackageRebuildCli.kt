package com.ideasdeveloper.bms.server.platform.packages

import com.ideasdeveloper.bms.ModuleVersion
import com.ideasdeveloper.bms.server.extensions.packages.BuiltExtension
import com.ideasdeveloper.bms.server.extensions.packages.ExtensionManifestValidator
import com.ideasdeveloper.bms.server.extensions.packages.ExtensionPackageBuilder
import com.ideasdeveloper.bms.server.extensions.packages.ExtensionSignatureVerifier
import com.ideasdeveloper.bms.server.extensions.packages.UnsignedAuthorizationStore
import com.ideasdeveloper.bms.server.modules.BuiltModule
import com.ideasdeveloper.bms.server.modules.GitHubLocation
import com.ideasdeveloper.bms.server.modules.ModulePackageBuilder
import com.ideasdeveloper.bms.server.modules.ModulePackageLoader
import com.ideasdeveloper.bms.server.modules.ModuleUnsignedAuthorizationStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.ConsoleAppender
import org.slf4j.LoggerFactory
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

/**
 * Rebuilds every installed module and extension package against the Core in a distribution, without the service
 * running and without a database (CRM_EXTENSION_API.md C0.8). `update.sh` runs it before stopping the service, so a
 * package that no longer compiles stops the update instead of failing after the restart.
 *
 * It never opens the database, never reads server.env and needs no secret: root writes a plan with ids, versions, URLs
 * and hashes only. Packages are compiled one after another, modules first and extensions against the new module jar.
 *
 * ```
 * java -cp "<dist>/lib/(every jar)" com.ideasdeveloper.bms.server.platform.packages.PackageRebuildCliKt \
 *     --plan plan.json --out <staging> --dist <dist> --mode installed|release [--tree <repo tree>] [--check]
 * ```
 * - `--mode installed`: downloads the code pinned in the plan (codeload.github.com / github.com) and builds the same version.
 * - `--mode release`: builds modules/<id> and extensions/<id> of `--tree` (required); a version below the installed one fails.
 * - `--check`: builds, reports and deletes every jar.
 *
 * Stdout: one line per package, `PASS paquete <kind>/<id> <old>-><new>` or `FAIL paquete <kind>/<id> — <error>`.
 * Jars go to `<out>/modules/<id>/` and `<out>/extensions/<id>/`. `<out>/result.json`: an array with one object per package (kind, id, oldVersion, newVersion, ok, jar, sha256, signed,
 * keyId, packageSha256, manifest, error). Exit code: 0 when every package built, 1 when any failed, 2 on a usage error.
 */
fun main(args: Array<String>) {
    PackageRebuildLogging.toStandardError()
    exitProcess(PackageRebuildCli.run(args, System.out, System.err))
}

/** What the builders need from a distribution; tests give their own. */
class RebuildEnvironment(val compilerDir: Path, val classpath: String, val javaExecutable: String) {
    companion object {
        fun ofDistribution(dist: Path): RebuildEnvironment {
            val lib = dist.resolve("lib")
            val jars = if (Files.isDirectory(lib)) Files.list(lib).use { files -> files.filter { it.toString().endsWith(".jar") }.sorted().toList() } else emptyList()
            return RebuildEnvironment(
                compilerDir = dist.resolve("compiler"),
                classpath = jars.joinToString(File.pathSeparator),
                javaExecutable = ProcessHandle.current().info().command().orElse("java"),
            )
        }
    }
}

object PackageRebuildCli {
    /** Heap of the Kotlin compiler child: a package after another, so the VPS never holds two compilers. */
    const val CompilerHeap = "-Xmx768m"

    fun run(args: Array<String>, stdout: PrintStream, stderr: PrintStream, environment: ((Path) -> RebuildEnvironment) = RebuildEnvironment.Companion::ofDistribution): Int {
        val options: RebuildOptions
        val plan: RebuildPlan
        try {
            options = RebuildOptions.parse(args)
            plan = RebuildPlan.read(options.plan)
        } catch (failure: RebuildUsageException) {
            stderr.println("PackageRebuildCli: ${failure.message}")
            stderr.println(Usage)
            return 2
        }
        val outcomes = try {
            Rebuild(options, plan, environment(options.dist), stdout, stderr).run()
        } catch (failure: RebuildUsageException) {
            stderr.println("PackageRebuildCli: ${failure.message}")
            return 2
        }
        return if (outcomes.all { it.ok }) 0 else 1
    }

    const val Usage = "Uso: PackageRebuildCli --plan plan.json --out <staging> --dist <dist> --mode installed|release [--tree <arbol>] [--check]"
}

class RebuildUsageException(message: String) : Exception(message)

internal data class RebuildOptions(val plan: Path, val out: Path, val dist: Path, val mode: String, val tree: Path?, val check: Boolean) {
    companion object {
        fun parse(args: Array<String>): RebuildOptions {
            val values = mutableMapOf<String, String>()
            var check = false
            var index = 0
            while (index < args.size) {
                val name = args[index]
                when (name) {
                    "--check" -> check = true
                    "--plan", "--out", "--dist", "--mode", "--tree" -> {
                        if (name in values) throw RebuildUsageException("$name se repite.")
                        values[name] = args.getOrNull(++index)?.takeIf { !it.startsWith("--") } ?: throw RebuildUsageException("$name necesita un valor.")
                    }
                    else -> throw RebuildUsageException("argumento desconocido: $name")
                }
                index++
            }
            val mode = values["--mode"] ?: throw RebuildUsageException("falta --mode.")
            if (mode != "installed" && mode != "release") throw RebuildUsageException("--mode debe ser installed o release.")
            val tree = values["--tree"]?.let { Path.of(it) }
            if (mode == "release" && tree == null) throw RebuildUsageException("--mode release necesita --tree.")
            if (tree != null && !Files.isDirectory(tree)) throw RebuildUsageException("--tree no es una carpeta: $tree")
            val plan = Path.of(values["--plan"] ?: throw RebuildUsageException("falta --plan."))
            if (!Files.isRegularFile(plan)) throw RebuildUsageException("--plan no es un archivo: $plan")
            val dist = Path.of(values["--dist"] ?: throw RebuildUsageException("falta --dist."))
            if (!Files.isDirectory(dist)) throw RebuildUsageException("--dist no es una carpeta: $dist")
            return RebuildOptions(plan, Path.of(values["--out"] ?: throw RebuildUsageException("falta --out.")), dist, mode, tree, check)
        }
    }
}

internal data class PlannedModule(val id: String, val version: String, val owner: String, val repo: String, val commit: String, val catalogPath: String)

internal data class PlannedExtension(val id: String, val module: String, val version: String, val sourceType: String, val sourceUrl: String)

/** The plan root writes with psql: identifiers only (ids, versions, pinned URLs and hashes), validated here before anything runs. */
internal data class RebuildPlan(
    val core: String,
    val signatureEnforced: Boolean,
    val moduleHashes: Set<String>,
    val extensionHashes: Set<String>,
    val modules: List<PlannedModule>,
    val extensions: List<PlannedExtension>,
) {
    companion object {
        private val IdPattern = Regex("[a-z][a-z0-9_]{0,62}")
        private val VersionPattern = Regex("[0-9]+\\.[0-9]+\\.[0-9]+")
        private val ShaPattern = Regex("[0-9a-f]{64}")
        private val NamePart = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")
        private val PathPart = Regex("[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*")
        private val PackageUrl = Regex("https://codeload\\.github\\.com/([^/]+)/([^/]+)/zip/([0-9a-f]{40})")
        private val SourceUrl = Regex("https://github\\.com/([^/]+)/([^/]+)/tree/([0-9a-f]{40})/(.+)")
        private val json = Json { ignoreUnknownKeys = true }

        fun read(file: Path): RebuildPlan {
            val root = try {
                json.parseToJsonElement(Files.readString(file)).jsonObject
            } catch (failure: Exception) {
                throw RebuildUsageException("el plan no es un JSON valido.")
            }
            fun text(source: JsonObject, key: String, pattern: Regex? = null, label: String = key): String {
                val value = (source[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw RebuildUsageException("el plan necesita '$key' como texto.")
                if (pattern != null && !pattern.matches(value)) throw RebuildUsageException("el plan trae un '$label' no valido.")
                return value
            }
            fun list(source: JsonObject, key: String): List<JsonObject> =
                (source[key] as? JsonArray)?.map { it as? JsonObject ?: throw RebuildUsageException("'$key' solo admite objetos.") } ?: emptyList()
            fun hashes(key: String): Set<String> {
                val group = root["authorizedHashes"] as? JsonObject ?: return emptySet()
                return (group[key] as? JsonArray).orEmpty().map {
                    (it as? JsonPrimitive)?.contentOrNull?.takeIf { value -> ShaPattern.matches(value) } ?: throw RebuildUsageException("authorizedHashes.$key trae un hash no valido.")
                }.toSet()
            }

            val modules = list(root, "modules").map { entry ->
                val id = text(entry, "id", IdPattern)
                val url = text(entry, "packageUrl")
                val match = PackageUrl.matchEntire(url)?.takeIf { NamePart.matches(it.groupValues[1]) && NamePart.matches(it.groupValues[2]) }
                    ?: throw RebuildUsageException("el modulo '$id' trae un packageUrl que no es de codeload.github.com con un commit.")
                val catalogPath = text(entry, "catalogPath", PathPart, "catalogPath").trim('/')
                if (catalogPath.split('/').any { it == "." || it == ".." }) throw RebuildUsageException("el modulo '$id' trae un catalogPath no valido.")
                PlannedModule(id, text(entry, "version", VersionPattern), match.groupValues[1], match.groupValues[2], match.groupValues[3], catalogPath)
            }
            val extensions = list(root, "extensions").map { entry ->
                val id = text(entry, "id", IdPattern)
                val sourceType = text(entry, "sourceType")
                if (sourceType !in setOf("github", "zip", "url")) throw RebuildUsageException("la extension '$id' trae un sourceType no valido.")
                val sourceUrl = text(entry, "sourceUrl")
                if (sourceUrl.length > 500 || sourceUrl.any { it.isISOControl() }) throw RebuildUsageException("la extension '$id' trae un sourceUrl no valido.")
                if (sourceType == "github") {
                    val match = SourceUrl.matchEntire(sourceUrl)
                    val path = match?.groupValues?.get(4)
                    if (match == null || !NamePart.matches(match.groupValues[1]) || !NamePart.matches(match.groupValues[2]) ||
                        path == null || !PathPart.matches(path) || path.split('/').any { it == "." || it == ".." } || path.substringAfterLast('/') != id
                    ) {
                        throw RebuildUsageException("la extension '$id' trae un sourceUrl que no es de github.com/.../tree/<commit>/.../$id.")
                    }
                }
                PlannedExtension(id, text(entry, "module", IdPattern), text(entry, "version", VersionPattern), sourceType, sourceUrl)
            }
            (modules.map { it.id } + extensions.map { "ext:" + it.id }).groupBy { it }.filterValues { it.size > 1 }.keys.firstOrNull()
                ?.let { throw RebuildUsageException("el plan repite '${it.removePrefix("ext:")}'.") }
            return RebuildPlan(
                core = text(root, "core", VersionPattern),
                signatureEnforced = (root["signatureEnforced"] as? JsonPrimitive)?.contentOrNull == "true",
                moduleHashes = hashes("modules"),
                extensionHashes = hashes("extensions"),
                modules = modules,
                extensions = extensions,
            )
        }
    }
}

internal class RebuildOutcome(
    val kind: String,
    val id: String,
    val oldVersion: String,
    val newVersion: String?,
    val ok: Boolean,
    val jar: Path?,
    val sha256: String?,
    val signed: Boolean,
    val keyId: String?,
    val manifest: JsonElement?,
    val error: String?,
    // Extensions only: SHA-256 of the source tree (what server_extensions.package_sha256 holds); sha256 is the jar's.
    val packageSha256: String? = null,
) {
    fun toJson(keepJar: Boolean): JsonObject = buildJsonObject {
        put("kind", kind)
        put("id", id)
        put("oldVersion", oldVersion)
        put("newVersion", newVersion?.let { JsonPrimitive(it) } ?: JsonNull)
        put("ok", ok)
        put("jar", if (keepJar && jar != null) JsonPrimitive(jar.toString()) else JsonNull)
        put("sha256", sha256?.let { JsonPrimitive(it) } ?: JsonNull)
        put("signed", signed)
        put("keyId", keyId?.let { JsonPrimitive(it) } ?: JsonNull)
        put("packageSha256", packageSha256?.let { JsonPrimitive(it) } ?: JsonNull)
        put("manifest", manifest ?: JsonNull)
        put("error", error?.let { JsonPrimitive(it) } ?: JsonNull)
    }
}

// The hashes root read from the database: read only, so the signature gate is the one of an install.
private class ModuleHashAuthorizations(private val hashes: Set<String>) : ModuleUnsignedAuthorizationStore {
    override fun isAuthorized(packageSha256: String) = packageSha256.lowercase() in hashes
    override fun authorize(packageSha256: String, moduleId: String, commit: String, actor: String, acknowledgement: String) =
        throw UnsupportedOperationException("Solo lectura.")
}

private class ExtensionHashAuthorizations(private val hashes: Set<String>) : UnsignedAuthorizationStore {
    override fun isAuthorized(packageSha256: String) = packageSha256.lowercase() in hashes
    override fun authorize(packageSha256: String, extensionId: String, sourceUrl: String, actor: String, acknowledgement: String) =
        throw UnsupportedOperationException("Solo lectura.")
}

private class Rebuild(
    private val options: RebuildOptions,
    private val plan: RebuildPlan,
    private val environment: RebuildEnvironment,
    private val stdout: PrintStream,
    private val stderr: PrintStream,
) {
    private val release = options.mode == "release"
    private val out = options.out.toAbsolutePath().normalize()
    private val moduleJars = mutableMapOf<String, Path>()
    // What the extension validator needs of a module. Nothing of a package is run: version and extensionPermissions come from
    // the module.json the builder validated and stored in the jar (A1). permissions is null when it is not declared there.
    private class ModuleFacts(val version: String, val permissions: List<String>?)

    private val moduleDefinitions = mutableMapOf<String, ModuleFacts>()
    private val outcomes = mutableListOf<RebuildOutcome>()
    // Modules and extensions have their own folder: an extension may share its id with a module.
    private val modulesRoot = out.resolve("modules")
    private val extensionsRoot = out.resolve("extensions")

    fun run(): List<RebuildOutcome> {
        if (plan.core != com.ideasdeveloper.bms.server.app.BMSVersion) {
            throw RebuildUsageException("el plan es para el Core ${plan.core} y esta distribucion es ${com.ideasdeveloper.bms.server.app.BMSVersion}.")
        }
        Files.createDirectories(out)
        val moduleBuilder = ModulePackageBuilder(
            modulesRoot, environment.compilerDir, environment.classpath, environment.javaExecutable,
            authorizations = ModuleHashAuthorizations(plan.moduleHashes), signatureEnforced = plan.signatureEnforced,
            compilerHeap = PackageRebuildCli.CompilerHeap,
        )
        val extensionBuilder = ExtensionPackageBuilder(
            extensionsRoot, environment.compilerDir, environment.classpath, environment.javaExecutable,
            validator = ExtensionManifestValidator(
                installedModuleVersion = { id -> definitionOf(id)?.version },
                modulePermissions = { id -> definitionOf(id)?.permissions.orEmpty() },
                modulePermissionsKnown = { id -> definitionOf(id)?.permissions != null },
            ),
            verifier = ExtensionSignatureVerifier(),
            authorizations = ExtensionHashAuthorizations(plan.extensionHashes),
            moduleJar = { id -> moduleJars[id] },
            compilerHeap = PackageRebuildCli.CompilerHeap,
        )
        plan.modules.forEach { module -> record(buildModule(moduleBuilder, module)) }
        plan.extensions.forEach { extension -> record(buildExtension(extensionBuilder, extension)) }

        val results = JsonArray(outcomes.map { it.toJson(keepJar = !options.check) })
        Files.writeString(out.resolve("result.json"), Json { prettyPrint = true }.encodeToString(JsonElement.serializer(), results) + "\n")
        if (options.check) {
            modulesRoot.toFile().deleteRecursively()
            extensionsRoot.toFile().deleteRecursively()
        }
        return outcomes
    }

    private fun record(outcome: RebuildOutcome) {
        outcomes += outcome
        stdout.println(
            if (outcome.ok) "PASS paquete ${outcome.kind}/${outcome.id} ${outcome.oldVersion}->${outcome.newVersion}"
            else "FAIL paquete ${outcome.kind}/${outcome.id} — ${outcome.error}",
        )
        stdout.flush()
    }

    private fun fail(kind: String, id: String, old: String, failure: Throwable, newVersion: String? = null) =
        RebuildOutcome(kind, id, old, newVersion, false, null, null, false, null, null, firstLine(failure.message ?: failure.javaClass.simpleName))

    private fun firstLine(text: String) = text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim().take(300)

    private fun progress(label: String): (String) -> Unit = { step -> stderr.println("[$label] $step") }

    // A module compiled into the distribution (not a package): its definition comes from the classpath of --dist, which root
    // delivers read-only. That is Core code, not package code.
    private val coreModules: Map<String, ModuleFacts> by lazy {
        runCatching {
            com.ideasdeveloper.bms.server.app.loadServerModules().associate { it.definition.id to ModuleFacts(it.definition.version, it.definition.extensionPermissions) }
        }.getOrDefault(emptyMap())
    }

    private fun definitionOf(moduleId: String): ModuleFacts? = moduleDefinitions[moduleId] ?: coreModules[moduleId]

    private fun buildModule(builder: ModulePackageBuilder, module: PlannedModule): RebuildOutcome {
        val work = modulesRoot.resolve(module.id).resolve("work-${System.nanoTime()}")
        return try {
            Files.createDirectories(work)
            val built: BuiltModule = if (release) {
                val dir = options.tree!!.resolve("modules").resolve(module.id)
                if (!Files.isDirectory(dir)) throw IllegalStateException("el arbol no tiene modules/${module.id}.")
                checkTreeVersion(dir.resolve("module.json"), module.version, "modulo")
                // Same gate as an install by the server owner (requireAuthorization = false): a package without a signature or an authorized
                // hash is built with a warning only when MODULE_SIGNATURE_ENFORCED is not on (plan.signatureEnforced), and refused when it is.
                // Neither laxer nor stricter than the install the panel does; the tree is root's verified mirror (C0.9).
                builder.buildFromDirectory(module.id, dir, work, requireAuthorization = false, progress = progress("modulo/${module.id}"))
            } else {
                builder.build(module.id, GitHubLocation(module.owner, module.repo, module.commit, module.catalogPath), false, progress("modulo/${module.id}"))
            }
            if (!release && built.version != module.version) {
                throw IllegalStateException("el codigo fijado es la version ${built.version} y esta instalada la ${module.version}.")
            }
            moduleJars[module.id] = built.jar
            // The package is never loaded here: it is third-party code that would run as the build user. Its module.json says what is needed.
            moduleDefinitions[module.id] = ModuleFacts(built.version, ModulePackageLoader.readDeclaredExtensionPermissions(built.jar, module.id))
            RebuildOutcome("module", module.id, module.version, built.version, true, built.jar, built.sha256, built.signed, built.keyId, null, null)
        } catch (failure: Exception) {
            fail("module", module.id, module.version, failure)
        } finally {
            work.toFile().deleteRecursively()
        }
    }

    private fun buildExtension(builder: ExtensionPackageBuilder, extension: PlannedExtension): RebuildOutcome {
        val work = extensionsRoot.resolve(extension.id).resolve("work-${System.nanoTime()}")
        return try {
            if (extension.sourceType != "github") throw IllegalStateException("no se puede recompilar sin el ZIP.")
            if (extension.module in plan.modules.map { it.id } && extension.module !in moduleJars) {
                throw IllegalStateException("el modulo ${extension.module} no se compilo.")
            }
            Files.createDirectories(work)
            val built: BuiltExtension
            var manifest: JsonElement? = null
            if (release) {
                val dir = options.tree!!.resolve("extensions").resolve(extension.id)
                if (!Files.isDirectory(dir)) throw IllegalStateException("el arbol no tiene extensions/${extension.id}.")
                checkTreeVersion(dir.resolve("extension.json"), extension.version, "extension")
                built = builder.buildFromDirectory(extension.id, dir, work, extension.sourceUrl, progress("extension/${extension.id}"))
                manifest = Json.parseToJsonElement(Files.readString(dir.resolve("extension.json")))
            } else {
                val match = Regex("https://github\\.com/([^/]+)/([^/]+)/tree/([0-9a-f]{40})/(.+)").matchEntire(extension.sourceUrl)!!
                val folder = match.groupValues[4].removeSuffix("/" + extension.id)
                built = builder.build(extension.id, GitHubLocation(match.groupValues[1], match.groupValues[2], match.groupValues[3], folder), progress("extension/${extension.id}"))
                if (built.manifest.version != extension.version) {
                    throw IllegalStateException("el codigo fijado es la version ${built.manifest.version} y esta instalada la ${extension.version}.")
                }
            }
            RebuildOutcome("extension", extension.id, extension.version, built.manifest.version, true, built.jar, built.jarSha256, built.signed, built.keyId, manifest, null, built.packageSha256)
        } catch (failure: Exception) {
            fail("extension", extension.id, extension.version, failure)
        } finally {
            work.toFile().deleteRecursively()
        }
    }

    // In release mode the tree's version must not be lower than the installed one: that would be a downgrade.
    private fun checkTreeVersion(manifestFile: Path, installed: String, label: String) {
        val version = runCatching { Json.parseToJsonElement(Files.readString(manifestFile)).jsonObject["version"]?.jsonPrimitive?.contentOrNull }.getOrNull()
            ?: throw IllegalStateException("el $label del arbol no tiene un ${manifestFile.fileName} con version.")
        if (ModuleVersion.compare(version, installed) < 0) {
            throw IllegalStateException("la version del arbol ($version) es menor que la instalada ($installed).")
        }
    }
}

/** Logs go to stderr: stdout is only the PASS/FAIL line of each package, which update.sh reads. */
internal object PackageRebuildLogging {
    fun toStandardError() {
        val context = LoggerFactory.getILoggerFactory() as? LoggerContext ?: return
        context.reset()
        val encoder = PatternLayoutEncoder().apply {
            this.context = context
            pattern = "%-5level %logger{20} - %msg%n"
            start()
        }
        val appender = ConsoleAppender<ILoggingEvent>().apply {
            this.context = context
            target = "System.err"
            this.encoder = encoder
            start()
        }
        context.getLogger(Logger.ROOT_LOGGER_NAME).apply {
            level = Level.INFO
            addAppender(appender)
        }
    }
}
