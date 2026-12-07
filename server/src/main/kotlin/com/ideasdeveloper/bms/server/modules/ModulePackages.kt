package com.ideasdeveloper.bms.server.modules

import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.app.BMSVersion
import com.ideasdeveloper.bms.server.extensions.ExtensionSignatureFile
import com.ideasdeveloper.bms.server.extensions.packages.ExtensionPackageException
import com.ideasdeveloper.bms.server.extensions.packages.ExtensionSignatureVerifier
import com.ideasdeveloper.bms.server.extensions.packages.ExtensionTreeHash
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.io.File
import java.net.URI
import java.net.URLClassLoader
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.ServiceLoader
import java.util.concurrent.TimeUnit
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipInputStream
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.io.path.walk

/**
 * Optional GitHub token of the server owner (MODULE_GITHUB_TOKEN in server.env). It raises the API
 * limit from 60 to 5000 requests per hour and allows private catalogs. It is a credential: it is set
 * only in the server's configuration file and sent only to GitHub hosts over HTTPS.
 */
object GitHubAuth {
    private val hosts = setOf("api.github.com", "codeload.github.com", "github.com", "raw.githubusercontent.com")

    /** true si [url] es https a uno de los hosts de GitHub (los unicos a los que se sigue una redireccion de descarga). */
    fun isGitHubHttps(url: String): Boolean {
        val uri = runCatching { URI.create(url) }.getOrNull() ?: return false
        return uri.scheme == "https" && uri.rawUserInfo == null && (uri.port == -1 || uri.port == 443) && uri.host?.lowercase() in hosts
    }

    // Hosts a package download may follow a redirect to: codeload serves the zip (the first hop is already codeload).
    // api.github.com and raw.githubusercontent.com get a token (isGitHubHttps) but are never a place the zip is served from.
    private val downloadHosts = setOf("codeload.github.com", "github.com")

    /** true si [url] es https a un host al que una descarga de codigo de modulo puede redirigir (codeload.github.com, github.com). */
    fun isDownloadHop(url: String): Boolean {
        val uri = runCatching { URI.create(url) }.getOrNull() ?: return false
        return uri.scheme == "https" && uri.rawUserInfo == null && (uri.port == -1 || uri.port == 443) && uri.host?.lowercase() in downloadHosts
    }

    // Header value for [url], or null when there is no token or the URL is not GitHub over HTTPS.
    fun header(token: String?, url: String): String? {
        val value = token?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = runCatching { URI.create(url) }.getOrNull() ?: return null
        return "Bearer $value".takeIf { uri.scheme == "https" && uri.host?.lowercase() in hosts }
    }
}

/**
 * Folder of a GitHub repository that holds the module catalog, e.g. .../tree/develop/modules. The catalog
 * resolves [ref] to its commit ([pinned]) before reading it, so what is listed is what is downloaded.
 */
data class GitHubLocation(val owner: String, val repo: String, val ref: String, val path: String) {
    // One request downloads the whole commit (or branch); only the module's folder is extracted.
    val archiveUrl: String
        get() = "https://codeload.github.com/$owner/$repo/zip/$ref"

    /** true when [ref] is already a full commit sha (40 hex). */
    val pinned: Boolean
        get() = CommitSha.matches(ref)

    companion object {
        private val treeUrl = Regex("""^https://github\.com/([^/]+)/([^/]+)/tree/([^/]+)/(.+?)/?$""")
        private val contentsUrl = Regex("""^https://api\.github\.com/repos/([^/]+)/([^/]+)/contents/([^?]+?)/?(\?(.*))?$""")
        // Every part ends up in a fixed GitHub URL: only plain names, so no part can change the host or the query.
        private val namePart = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")
        private val refPart = Regex("[A-Za-z0-9][A-Za-z0-9._/-]{0,100}")
        private val pathPart = Regex("[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*")
        val CommitSha = Regex("[0-9a-f]{40}")

        fun parse(url: String): GitHubLocation? {
            val value = url.trim()
            treeUrl.matchEntire(value)?.let { match ->
                val (owner, repo, ref, path) = match.destructured
                return valid(GitHubLocation(owner, repo.removeSuffix(".git"), ref, path.trim('/')))
            }
            contentsUrl.matchEntire(value)?.let { match ->
                val ref = match.groupValues[5].split('&')
                    .firstOrNull { it.startsWith("ref=") }?.removePrefix("ref=")?.takeIf { it.isNotBlank() } ?: "HEAD"
                return valid(GitHubLocation(match.groupValues[1], match.groupValues[2], ref, match.groupValues[3].trim('/')))
            }
            return null
        }

        private fun valid(location: GitHubLocation): GitHubLocation? = location.takeIf {
            namePart.matches(it.owner) && namePart.matches(it.repo) && refPart.matches(it.ref) && ".." !in it.ref &&
                pathPart.matches(it.path) && it.path.split('/').none { segment -> segment == "." || segment == ".." }
        }
    }
}

/**
 * Whether module packages need a signature or an authorized hash (MODULE_SIGNATURE_ENFORCED). An explicit
 * "true" or "false" wins; when it is not set the gate is on exactly when a package signing key is installed
 * ([com.ideasdeveloper.bms.server.extensions.packages.BMSPublicKeys.installed]), so the live server keeps
 * installing unsigned modules until the owner installs a key (SIGNING.md).
 */
object ModuleSignaturePolicy {
    fun enforced(setting: String? = System.getenv("MODULE_SIGNATURE_ENFORCED"), keyInstalled: () -> Boolean = { com.ideasdeveloper.bms.server.extensions.packages.BMSPublicKeys.installed }): Boolean =
        when (setting?.trim()?.lowercase()) {
            "true" -> true
            "false" -> false
            else -> keyInstalled()
        }
}

class ModuleBuildException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class BuiltModule(
    val jar: Path,
    val version: String,
    val sha256: String,
    val signed: Boolean = false,
    val keyId: String? = null,
    /** The names the module declares for the activity log (reserved when it is installed, not when it is compiled). */
    val actorNames: List<String> = emptyList(),
)

/**
 * Builds an optional module from source into a package (.jar) that the server loads at startup.
 *
 * The module is compiled with the Kotlin compiler shipped in the distribution (compiler/) against
 * the classpath of the running server, so it uses exactly the installed core API. A module that
 * does not fit the installed core fails to compile and nothing is changed.
 *
 * Compilar y cargar un paquete ejecuta codigo en el servidor, asi que [verify] aplica antes de
 * compilar la misma compuerta que las extensiones: firma Ed25519 valida de BMS, o hash del
 * arbol autorizado por el dueno del servidor para los paquetes sin firma.
 */
class ModulePackageBuilder(
    private val packagesRoot: Path,
    private val compilerDir: Path,
    private val compileClasspath: String,
    private val javaExecutable: String,
    private val githubToken: String? = null,
    // Core instalado: un paquete que pide un Core mayor no se compila.
    private val coreVersion: String = BMSVersion,
    // Mismas llaves publicas que las extensiones.
    private val verifier: ExtensionSignatureVerifier = ExtensionSignatureVerifier(),
    // Sin autorizaciones, un paquete sin firma se rechaza.
    private val authorizations: ModuleUnsignedAuthorizationStore = DenyAllModuleAuthorizations,
    // Compuerta de firma: false (por defecto; develop/pruebas) permite modulos sin firma con aviso;
    // true (produccion/master, MODULE_SIGNATURE_ENFORCED=true) exige firma Ed25519 o hash autorizado.
    private val signatureEnforced: Boolean = false,
    // Heap of the Kotlin compiler child (the package rebuild tool uses less than the running server).
    private val compilerHeap: String = "-Xmx1g",
) {
    private val log = LoggerFactory.getLogger(ModulePackageBuilder::class.java)
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        // Redirects are followed by hand so the token is never sent to a host other than GitHub.
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    /**
     * Downloads [moduleId] from the catalog [source], builds it and returns the installed package.
     * With [requireAuthorization] (an administrator asked for it) an unsigned package needs its
     * hash authorized whatever MODULE_SIGNATURE_ENFORCED says: administrators always get the
     * enforced gate.
     */
    fun build(moduleId: String, source: GitHubLocation, requireAuthorization: Boolean = false, progress: (String) -> Unit): BuiltModule {
        val work = Files.createDirectories(packagesRoot.resolve(moduleId)).resolve("build-${System.currentTimeMillis()}")
        Files.createDirectories(work)
        try {
            progress("Descargando el codigo de ${source.ref}")
            val archive = download(source.archiveUrl, work.resolve("source.zip"))
            val moduleDir = extractModule(archive, "${source.path}/$moduleId", work.resolve("source"))
            return buildFromDirectory(moduleId, moduleDir, work, requireAuthorization, progress)
        } finally {
            work.toFile().deleteRecursively()
        }
    }

    /** Validates, compiles and packages a module folder that follows the modules/<id>/ layout. */
    fun buildFromDirectory(moduleId: String, moduleDir: Path, work: Path, requireAuthorization: Boolean = false, progress: (String) -> Unit): BuiltModule {
        progress(msg("Validando la estructura del módulo"))
        val manifest = validate(moduleId, moduleDir)
        val version = manifest["version"]!!.jsonPrimitive.content

        // Nada se compila ni se carga hasta que el paquete esta firmado o autorizado por hash.
        progress(msg("Verificando la firma del paquete"))
        val verified = verifyPackage(moduleId, moduleDir, requireAuthorization)

        progress(msg("Compilando contra el núcleo instalado"))
        val classes = Files.createDirectories(work.resolve("classes"))
        compile(moduleDir.resolve("server/src/main/kotlin"), classes, work)

        progress("Empaquetando")
        val moduleFolder = Files.createDirectories(packagesRoot.resolve(moduleId))
        val temporary = work.resolve("$moduleId.jar")
        writeJar(moduleId, moduleDir, classes, temporary)
        val target = moduleFolder.resolve("$moduleId-$version.jar")
        Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
        // Keep only the package that will be loaded.
        Files.list(moduleFolder).use { files ->
            files.filter { it.isRegularFile() && it.extension == "jar" && it != target }.forEach(Files::deleteIfExists)
        }
        val actorNames = runCatching { com.ideasdeveloper.bms.server.activity.ActivityActorDeclarations.names(moduleDir.resolve("module.json").readText()) }.getOrDefault(emptyList())
        return BuiltModule(target, version, sha256(target), verified.signed, verified.keyId, actorNames)
    }

    /**
     * Comprueba el hash del arbol del modulo contra extension.sig.json y su firma Ed25519. Sin firma
     * exige una autorizacion del dueno del servidor para ese hash. Devuelve el hash verificado y
     * lanza [ModuleBuildException] si el paquete no pasa la compuerta. Con [requireAuthorization] la
     * compuerta es estricta aunque MODULE_SIGNATURE_ENFORCED sea false (lo pidio un administrador).
     */
    fun verify(moduleId: String, moduleDir: Path, requireAuthorization: Boolean = false): String =
        verifyPackage(moduleId, moduleDir, requireAuthorization).packageSha256

    private class VerifiedModule(val packageSha256: String, val signed: Boolean, val keyId: String?)

    private fun verifyPackage(moduleId: String, moduleDir: Path, requireAuthorization: Boolean): VerifiedModule {
        val actual = try {
            ExtensionTreeHash.compute(moduleDir)
        } catch (failure: ExtensionPackageException) {
            throw ModuleBuildException(failure.message.orEmpty(), failure)
        }
        val signatureFile = moduleDir.resolve(ExtensionTreeHash.SignatureFileName).takeIf { Files.isRegularFile(it) }
            ?.let {
                try {
                    signatureJson.decodeFromString(ExtensionSignatureFile.serializer(), it.readText())
                } catch (failure: Exception) {
                    throw ModuleBuildException("${ExtensionTreeHash.SignatureFileName} no es valido.", failure)
                }
            }
        val signature = signatureFile?.signature
        if (signature != null) {
            if (!signatureFile.packageSha256.equals(actual, ignoreCase = true)) {
                throw ModuleBuildException("El hash del paquete no coincide con ${ExtensionTreeHash.SignatureFileName}: el contenido cambio despues de firmarlo.")
            }
            verifier.verify(actual, signature)?.let { throw ModuleBuildException("Firma rechazada: $it.") }
            return VerifiedModule(actual, true, signature.keyId)
        }
        if (signatureFile != null && !signatureFile.packageSha256.equals(actual, ignoreCase = true)) {
            throw ModuleBuildException("El hash del paquete no coincide con ${ExtensionTreeHash.SignatureFileName}.")
        }
        if (!authorizations.isAuthorized(actual)) {
            if (signatureEnforced || requireAuthorization) {
                throw ModuleBuildException(
                    "El modulo '$moduleId' no esta firmado. El dueno del servidor debe autorizar el hash $actual antes de instalarlo.",
                )
            }
            log.warn("Instalando el modulo sin firma {} (hash {}) con la compuerta de firma en modo permisivo (MODULE_SIGNATURE_ENFORCED=false).", moduleId, actual)
            return VerifiedModule(actual, false, null)
        }
        log.warn("Instalando el modulo sin firma {} (hash {}) por autorizacion del dueno del servidor.", moduleId, actual)
        return VerifiedModule(actual, false, null)
    }

    /**
     * Descarga el modulo del catalogo y calcula su hash sin exigir firma ni autorizacion: sirve para
     * saber que hash y commit tendria que autorizar el dueno del servidor.
     */
    fun inspect(moduleId: String, source: GitHubLocation): ModulePackageInspection {
        val work = Files.createDirectories(packagesRoot.resolve(moduleId)).resolve("inspect-${System.currentTimeMillis()}")
        Files.createDirectories(work)
        try {
            val commit = resolveCommit(source)
            val archive = download(source.archiveUrl, work.resolve("source.zip"))
            val moduleDir = extractModule(archive, "${source.path}/$moduleId", work.resolve("source"))
            val hash = try {
                ExtensionTreeHash.compute(moduleDir)
            } catch (failure: ExtensionPackageException) {
                throw ModuleBuildException(failure.message.orEmpty(), failure)
            }
            val signature = moduleDir.resolve(ExtensionTreeHash.SignatureFileName).takeIf { Files.isRegularFile(it) }
                ?.let { runCatching { signatureJson.decodeFromString(ExtensionSignatureFile.serializer(), it.readText()) }.getOrNull() }
                ?.takeIf { it.signature != null }
            val problem = when {
                signature == null -> null
                !signature.packageSha256.equals(hash, ignoreCase = true) -> "el hash de extension.sig.json no coincide con el contenido"
                else -> verifier.verify(hash, signature.signature!!)
            }
            return ModulePackageInspection(
                id = moduleId,
                commit = commit,
                commitUrl = "https://github.com/${source.owner}/${source.repo}/tree/$commit/${source.path.trim('/')}/$moduleId",
                packageSha256 = hash,
                signed = signature != null && problem == null,
                keyId = signature?.signature?.keyId,
                signatureProblem = problem,
            )
        } finally {
            work.toFile().deleteRecursively()
        }
    }

    /** Guarda la autorizacion del dueno del servidor para un paquete sin firma (hash y commit revisados). */
    fun authorizeUnsigned(packageSha256: String, moduleId: String, commit: String, actor: String, acknowledgement: String) =
        authorizations.authorize(packageSha256, moduleId, commit, actor, acknowledgement)

    // Commit de 40 hex al que apunta hoy la rama del catalogo (API de GitHub, respuesta de solo el sha).
    private fun resolveCommit(source: GitHubLocation): String {
        // The catalog already pinned its reading to this commit: inspect and build use the same code.
        if (source.pinned) return source.ref
        if (!RefPattern.matches(source.ref)) throw ModuleBuildException("La rama del catalogo no es valida.")
        val url = "https://api.github.com/repos/${source.owner}/${source.repo}/commits/${source.ref}"
        val request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).GET()
            .header("Accept", "application/vnd.github.sha")
        GitHubAuth.header(githubToken, url)?.let { request.header("Authorization", it) }
        val response = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        val commit = response.body().trim().lowercase()
        if (response.statusCode() != 200 || !CommitPattern.matches(commit)) {
            throw ModuleBuildException("No se pudo resolver el commit de ${source.ref} (HTTP ${response.statusCode()}).")
        }
        return commit
    }

    private fun download(url: String, target: Path): Path {
        var current = url
        var response: HttpResponse<Path>
        var redirects = 0
        while (true) {
            val request = HttpRequest.newBuilder(URI.create(current)).timeout(Duration.ofMinutes(5)).GET()
            GitHubAuth.header(githubToken, current)?.let { request.header("Authorization", it) }
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofFile(target))
            val location = response.headers().firstValue("Location").orElse(null)
            if (response.statusCode() !in 300..399 || location == null) break
            if (++redirects > 5) throw ModuleBuildException("Demasiadas redirecciones al descargar el modulo.")
            current = URI.create(current).resolve(location).toString()
            // The code only comes from GitHub over https, also after a redirect.
            if (!GitHubAuth.isDownloadHop(current)) throw ModuleBuildException("La descarga del modulo redirige fuera de GitHub.")
        }
        if (response.statusCode() != 200) throw ModuleBuildException("No se pudo descargar el codigo del modulo (HTTP ${response.statusCode()}).")
        if (Files.size(target) > MaxArchiveBytes) throw ModuleBuildException("El repositorio descargado es demasiado grande.")
        return target
    }

    // GitHub archives contain a single top folder (<repo>-<ref>/); only <path>/<id>/ is extracted.
    private fun extractModule(archive: Path, modulePath: String, target: Path): Path {
        val prefix = modulePath.trim('/') + "/"
        val root = Files.createDirectories(target).toAbsolutePath().normalize()
        var extracted = 0L
        var found = false
        ZipInputStream(Files.newInputStream(archive)).use { zip ->
            generateSequence { zip.nextEntry }.forEach { entry ->
                val relative = entry.name.substringAfter('/', "")
                if (!relative.startsWith(prefix)) return@forEach
                found = true
                val destination = root.resolve(relative.removePrefix(prefix)).normalize()
                // Rejects "../" entries that would write outside the build folder.
                if (!destination.startsWith(root)) throw ModuleBuildException("El paquete contiene rutas invalidas.")
                if (entry.isDirectory) {
                    Files.createDirectories(destination)
                } else {
                    Files.createDirectories(destination.parent)
                    extracted += Files.copy(zip, destination, StandardCopyOption.REPLACE_EXISTING)
                    if (extracted > MaxModuleBytes) throw ModuleBuildException("El modulo es demasiado grande.")
                }
            }
        }
        if (!found) throw ModuleBuildException("La rama no contiene la carpeta $modulePath.")
        return root
    }

    private fun validate(moduleId: String, moduleDir: Path): JsonObject {
        val problems = mutableListOf<String>()
        val manifestFile = moduleDir.resolve("module.json")
        val manifest = runCatching { Json.parseToJsonElement(manifestFile.readText()).jsonObject }.getOrNull()
            ?: throw ModuleBuildException("El modulo no tiene un module.json valido.")
        if (manifest["id"]?.jsonPrimitive?.contentOrNull != moduleId) problems += "module.json debe tener id '$moduleId'."
        // The version names the jar (<id>-<version>.jar): only digits and dots, so it can never leave the module's folder.
        if (manifest["version"]?.jsonPrimitive?.contentOrNull?.let { VersionPattern.matches(it) } != true) problems += "module.json requiere version con la forma MAYOR.MENOR.PARCHE (solo cifras)."
        if (manifest["bundled"]?.jsonPrimitive?.booleanOrNull == true) problems += "es un modulo base; ya viene con el servidor."
        manifest["placement"]?.let { placement ->
            val value = (placement as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            if (value !in ModulePlacement.all) problems += "module.json 'placement' debe ser \"sidebar\" o \"settings\"."
            if (value == ModulePlacement.Settings && sourcesDeclareNavigation(moduleDir)) {
                problems += "un modulo con placement \"settings\" abre una sola pantalla (su inicio): no puede declarar navigation."
            }
        }
        // El catalogo y el paquete pueden no coincidir: el module.json del paquete tambien se revisa.
        ModuleRequirementGate.coreProblem(manifest["minCoreVersion"]?.jsonPrimitive?.contentOrNull, coreVersion)
            ?.let { throw ModuleBuildException(it.message) }
        // The display names the module writes to the activity log as (BOUNDARY_CLEANUP.md 5.1).
        problems += com.ideasdeveloper.bms.server.activity.ActivityActorDeclarations.problems(manifestFile.readText())

        val kotlinRoot = moduleDir.resolve("server/src/main/kotlin")
        val packagePath = "com/ideasdeveloper/bms/modules/$moduleId/"
        val sources = if (Files.isDirectory(kotlinRoot)) kotlinRoot.walk().filter { it.isRegularFile() && it.extension == "kt" }.toList() else emptyList()
        if (sources.isEmpty()) problems += "no tiene codigo en server/src/main/kotlin."
        sources.forEach { file ->
            if (!file.relativeTo(kotlinRoot).invariantSeparatorsPathString.startsWith(packagePath)) {
                problems += "${file.name} debe estar en server/src/main/kotlin/$packagePath."
            }
        }
        val provider = providerClassName(moduleId)
        if (sources.none { it.readText().contains("class ${provider.substringAfterLast('.')}") }) {
            problems += "no declara ${provider.substringAfterLast('.')}."
        }
        moduleDir.resolve("migrations").takeIf { Files.isDirectory(it) }?.let { migrations ->
            Files.list(migrations).use { files ->
                files.filter { it.name != "README.md" }.forEach { file ->
                    val sql = file.readText().trim()
                    if (!MigrationName.matches(file.name)) problems += "migrations/${file.name} debe llamarse VNNN__descripcion.sql."
                    else if (!sql.startsWith("BEGIN;") || !sql.endsWith("COMMIT;")) problems += "migrations/${file.name} debe ir entre BEGIN; y COMMIT;."
                }
            }
        }
        if (problems.isNotEmpty()) throw ModuleBuildException("El modulo no cumple la estructura: " + problems.joinToString(" "))
        return manifest
    }

    // Whether the module's sources give it its own navigation (`override val navigation`): several functions, not one screen.
    private fun sourcesDeclareNavigation(moduleDir: Path): Boolean {
        val kotlinRoot = moduleDir.resolve("server/src/main/kotlin")
        if (!Files.isDirectory(kotlinRoot)) return false
        return Files.walk(kotlinRoot).use { files ->
            files.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.anyMatch { NavigationOverride.containsMatchIn(Files.readString(it)) }
        }
    }

    private fun compile(sources: Path, classes: Path, work: Path) {
        val compilerJars = Files.list(compilerDir).use { files -> files.filter { it.extension == "jar" }.toList() }
        val serializationPlugin = compilerJars.firstOrNull { it.name.startsWith("kotlin-serialization-compiler-plugin") }
            ?: throw ModuleBuildException("Falta el plugin de serializacion en ${compilerDir}.")
        // An argument file keeps the long server classpath out of the command line.
        val arguments = work.resolve("kotlinc.args")
        Files.write(
            arguments,
            listOf(
                "-no-stdlib", "-no-reflect", "-jvm-target", "17",
                "-Xplugin=${quote(serializationPlugin.toString())}",
                "-classpath", quote(compileClasspath),
                "-d", quote(classes.toString()),
                quote(sources.toString()),
            ),
        )
        val output = work.resolve("kotlinc.log").toFile()
        // The service runs with ProtectSystem=strict: keep the compiler's home and temp files in the build folder.
        // A minimal environment: the code being compiled comes from the catalog (no service secrets in the child).
        val process = com.ideasdeveloper.bms.server.security.ChildProcesses.startKotlinCompiler(javaExecutable, compilerJars, arguments, work, output, maxHeap = compilerHeap)
        if (!process.waitFor(10, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            throw ModuleBuildException("La compilacion tardo demasiado.")
        }
        if (process.exitValue() != 0) {
            // Paths relative to the module's Kotlin folder keep the message readable.
            val errors = output.readLines().filter { it.contains("error:") }.take(5)
                .joinToString(" | ") { it.replace(sources.toString() + File.separator, "").replace('\\', '/') }
            log.warn("Module compilation failed:\n{}", output.readText())
            throw ModuleBuildException("El modulo no es compatible con este servidor: ${errors.ifBlank { "error de compilacion" }}")
        }
    }

    private fun writeJar(moduleId: String, moduleDir: Path, classes: Path, target: Path) {
        val manifest = Manifest().apply { mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0" }
        JarOutputStream(Files.newOutputStream(target), manifest).use { jar ->
            fun add(name: String, file: Path) {
                jar.putNextEntry(JarEntry(name))
                Files.copy(file, jar)
                jar.closeEntry()
            }
            classes.walk().filter { it.isRegularFile() }.forEach { add(it.relativeTo(classes).invariantSeparatorsPathString, it) }
            moduleDir.resolve("server/src/main/resources").takeIf { Files.isDirectory(it) }?.let { resources ->
                resources.walk().filter { it.isRegularFile() }.forEach { add(it.relativeTo(resources).invariantSeparatorsPathString, it) }
            }
            // Migrations keep the path used in migrationPaths so the server finds them in the package.
            moduleDir.resolve("migrations").takeIf { Files.isDirectory(it) }?.let { migrations ->
                Files.list(migrations).use { files ->
                    files.filter { it.extension == "sql" }.forEach { add("modules/$moduleId/migrations/${it.name}", it) }
                }
            }
            add("modules/$moduleId/module.json", moduleDir.resolve("module.json"))
            jar.putNextEntry(JarEntry(com.ideasdeveloper.bms.server.platform.health.PackageBuildMetadata.EntryName))
            jar.write(com.ideasdeveloper.bms.server.platform.health.PackageBuildMetadata.render(coreVersion, com.ideasdeveloper.bms.server.platform.health.CoreApiSince))
            jar.closeEntry()
            jar.putNextEntry(JarEntry("META-INF/services/${ServerModuleProvider::class.java.name}"))
            jar.write((providerClassName(moduleId) + "\n").toByteArray())
            jar.closeEntry()
        }
    }

    private fun quote(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun sha256(file: Path): String = Files.newInputStream(file).use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        HexFormat.of().formatHex(digest.digest())
    }

    companion object {
        private const val MaxArchiveBytes = 300L * 1024 * 1024
        private const val MaxModuleBytes = 50L * 1024 * 1024
        private val MigrationName = Regex("V[0-9]{3}__[a-z0-9_]+\\.sql")
        private val signatureJson = Json { ignoreUnknownKeys = true }
        private val CommitPattern = Regex("[a-f0-9]{40}")
        private val VersionPattern = Regex("[0-9]{1,9}\\.[0-9]{1,9}\\.[0-9]{1,9}")
        // `override val navigation` (ServerModule.navigation) in a module's sources.
        private val NavigationOverride = Regex("override\\s+val\\s+navigation\\b")
        private val RefPattern = Regex("[A-Za-z0-9._/-]+")

        fun providerClassName(moduleId: String): String =
            "com.ideasdeveloper.bms.modules.$moduleId." +
                moduleId.split('_').joinToString("") { part -> part.replaceFirstChar { it.uppercase() } } + "ServerModuleProvider"

        /**
         * Builder for the installed server: compiler/ next to lib/ in the distribution and the
         * running server's classpath. Returns null outside an installed distribution (e.g. :server:run).
         */
        fun forRunningServer(
            packagesRoot: Path,
            githubToken: String? = null,
            authorizations: ModuleUnsignedAuthorizationStore = DenyAllModuleAuthorizations,
            signatureEnforced: Boolean = false,
        ): ModulePackageBuilder? {
            val location = runCatching { Path.of(ModulePackageBuilder::class.java.protectionDomain.codeSource.location.toURI()) }.getOrNull()
                ?: return null
            val compilerDir = location.parent?.parent?.resolve("compiler")?.takeIf { Files.isDirectory(it) } ?: return null
            val java = ProcessHandle.current().info().command().orElse("java")
            return ModulePackageBuilder(packagesRoot, compilerDir, System.getProperty("java.class.path"), java, githubToken, authorizations = authorizations, signatureEnforced = signatureEnforced)
        }
    }
}

/** Loads module packages, each in its own class loader on top of the server's. */
object ModulePackageLoader {
    private val log = LoggerFactory.getLogger(ModulePackageLoader::class.java)

    /** Minimos de Core y app del module.json guardado dentro del paquete; vacios si no lo trae. */
    fun readRequirements(jar: Path, moduleId: String): ModuleRequirements = runCatching {
        java.util.jar.JarFile(jar.toFile()).use { file ->
            val entry = file.getJarEntry("modules/$moduleId/module.json") ?: return@use ModuleRequirements()
            val manifest = Json.parseToJsonElement(file.getInputStream(entry).readBytes().decodeToString()).jsonObject
            ModuleRequirements(
                minCoreVersion = manifest["minCoreVersion"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
                minAppVersion = manifest["minAppVersion"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
                extensionApiSince = manifest["extensionApiSince"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
                placement = manifest["placement"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it in ModulePlacement.all },
            )
        }
    }.getOrDefault(ModuleRequirements())

    /**
     * `extensionPermissions` declared in the module.json stored inside the package, or null when it does not declare them.
     * Reads the file only: nothing of the package runs (the rebuild tool needs the list without loading the module, A1).
     */
    fun readDeclaredExtensionPermissions(jar: Path, moduleId: String): List<String>? = runCatching {
        java.util.jar.JarFile(jar.toFile()).use { file ->
            val entry = file.getJarEntry("modules/$moduleId/module.json") ?: return@use null
            val declared = Json.parseToJsonElement(file.getInputStream(entry).readBytes().decodeToString()).jsonObject["extensionPermissions"]
                as? kotlinx.serialization.json.JsonArray ?: return@use null
            declared.map { (it as kotlinx.serialization.json.JsonPrimitive).takeIf { value -> value.isString }?.content ?: return@use null }
        }
    }.getOrNull()

    fun load(jar: Path, parent: ClassLoader = ModulePackageLoader::class.java.classLoader): List<ServerModule> {
        val loader = URLClassLoader(arrayOf(jar.toUri().toURL()), parent)
        // The child loader also sees the server's own providers; keep only the package's.
        return ServiceLoader.load(ServerModuleProvider::class.java, loader).stream()
            .filter { it.type().classLoader == loader }
            .map { it.get().create() }
            .toList()
            .also { modules -> log.info("Loaded module package {}: {}", jar, modules.map { it.definition.id }) }
    }
}
