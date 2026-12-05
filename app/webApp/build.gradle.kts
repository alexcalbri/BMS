
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    js {
        browser {
            // Sin source maps en el empaquetado: generarlos hacia que webpack se quedara sin memoria
            // en el servidor (limite de 2 GB de update.sh) y ademas publicaba el codigo fuente.
            // El servidor de desarrollo (jsBrowserDevelopmentRun) los conserva.
            webpackTask {
                sourceMaps = false
            }
        }
        binaries.executable()
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":app:shared"))

            implementation(libs.compose.ui)
        }
        jsMain.dependencies {
            implementation(libs.wrappers.browser)
        }
    }
}

// Precarga del WebAssembly de Skia en la distribucion de produccion. El navegador solo pedia el .wasm (nombre con
// hash, distinto en cada build) cuando webApp.js ya estaba descargado y ejecutado; con un <link rel="preload"> en
// index.html empieza a bajarlo a la vez que el script. El hash no puede escribirse a mano en el index.html de fuentes,
// asi que se inserta aqui, al final de la propia tarea que produce la distribucion (la usan CI y update.sh).
// Robusto: solo inserta si hay exactamente UN .wasm con hash que webApp.js nombra y el HTML aun no lo precarga; en
// cualquier otro caso (o ante cualquier error) deja el index.html intacto y no hace fallar el build.
// El fetch real de Skiko es fetch(url, {credentials: "same-origin"}) (modo cors): equivale a crossorigin="anonymous"
// en el preload, que asi comparte peticion con el fetch (con otro modo de credenciales se bajaria dos veces).
// La URL es relativa, como la de webApp.js (webpack deduce su ruta publica del src del script).
tasks.named("jsBrowserDistribution") {
    val distDir = layout.buildDirectory.dir("dist/js/productionExecutable").get().asFile
    doLast {
        try {
            val index = distDir.resolve("index.html")
            val script = distDir.resolve("webApp.js")
            if (!index.isFile || !script.isFile) return@doLast
            val hashed = Regex("[0-9a-f]{8,}\\.wasm")
            val wasms = distDir.listFiles { f -> f.isFile && hashed.matches(f.name) }.orEmpty()
            if (wasms.size != 1) {
                logger.lifecycle("Precarga del wasm omitida: ${wasms.size} .wasm con hash (se esperaba 1)")
                return@doLast
            }
            val wasm = wasms[0].name
            val html = index.readText()
            if (!script.readText().contains(wasm) || html.contains(wasm)) return@doLast
            val at = Regex("<script\\b").find(html)?.range?.first ?: return@doLast
            val link = "<link rel=\"preload\" href=\"$wasm\" as=\"fetch\" type=\"application/wasm\" crossorigin>\n"
            index.writeText(html.substring(0, at) + link + html.substring(at))
            logger.lifecycle("Precarga del wasm insertada en index.html: $wasm")
        } catch (e: Exception) {
            logger.warn("Precarga del wasm omitida: ${e.message}")
        }
    }
}
