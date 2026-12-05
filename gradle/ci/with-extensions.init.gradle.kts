allprojects {
    if (path == ":server") {
        afterEvaluate {
            val ext = rootProject.layout.projectDirectory.dir("extensions").asFile
            val sets = extensions.getByType(org.gradle.api.tasks.SourceSetContainer::class.java)
            fun dirs(name: String) = sets.getByName(name).extensions.getByName("kotlin") as org.gradle.api.file.SourceDirectorySet
            fun hasKotlin(dir: java.io.File) = dir.isDirectory && dir.walkTopDown().any { it.isFile && it.extension == "kt" }

            // Pruebas propias del arbol (Core, modulos y extensiones), antes de anadir el codigo de las extensiones: ese codigo entra al classpath
            // de pruebas como fuente, pero no son pruebas.
            val ownTests = dirs("test").srcDirs.any(::hasKotlin) ||
                ext.listFiles().orEmpty().filter { it.isDirectory }.any { hasKotlin(java.io.File(it, "server/src/test/kotlin")) }

            ext.listFiles().orEmpty().filter { it.isDirectory }.forEach { e ->
                dirs("test").srcDir(java.io.File(e, "server/src/main/kotlin"))
                dirs("test").srcDir(java.io.File(e, "server/src/test/kotlin"))
                sets.getByName("test").resources.srcDir(java.io.File(e, "server/src/main/resources"))
            }

            // Un arbol sin ninguna prueba (master) tiene fuentes de prueba solo por el codigo de las extensiones: Gradle fallaba con "did not
            // discover any tests". Con pruebas presentes se conserva el comportamiento por defecto (fallar si no se descubre ninguna).
            if (!ownTests) {
                tasks.withType(org.gradle.api.tasks.testing.Test::class.java).configureEach { failOnNoDiscoveredTests.set(false) }
            }
        }
    }
}
