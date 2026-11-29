package com.ideasdeveloper.bms.app.features.extensions.ui

import com.ideasdeveloper.bms.ModuleVersion
import com.ideasdeveloper.bms.app.core.i18n.tr
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.ideasdeveloper.bms.app.core.layout.AdaptiveGrid
import com.ideasdeveloper.bms.app.core.layout.ContentWidth
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.core.ui.CopyableCode
import com.ideasdeveloper.bms.app.features.extensions.data.ExtensionPackageInspection
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalUriHandler
import com.ideasdeveloper.bms.app.core.theme.appFieldColors
import com.ideasdeveloper.bms.app.core.theme.accentButtonColors
import com.ideasdeveloper.bms.app.features.auth.data.LoginResponse
import com.ideasdeveloper.bms.app.features.auth.data.ServerPermission
import com.ideasdeveloper.bms.app.features.auth.data.can
import com.ideasdeveloper.bms.app.features.auth.data.isServerOwner
import com.ideasdeveloper.bms.app.features.company.data.CompanyException
import com.ideasdeveloper.bms.app.features.extensions.data.ExtensionApi
import com.ideasdeveloper.bms.app.core.platform.PickedFile
import com.ideasdeveloper.bms.app.core.platform.rememberFilePicker
import com.ideasdeveloper.bms.app.features.extensions.data.ExtensionPackageEntry
import com.ideasdeveloper.bms.app.features.extensions.data.ExtensionPackageStagedInspection
import com.ideasdeveloper.bms.app.features.server.ui.PackageHealthNotice
import com.ideasdeveloper.bms.app.features.shell.ui.CollapsibleSection
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Una accion pendiente de confirmar sobre un paquete.
private sealed interface PackageDialog {
    data class Install(val entry: ExtensionPackageEntry) : PackageDialog
    data class Remove(val entry: ExtensionPackageEntry) : PackageDialog
    data class AuthorizeUnsigned(val entry: ExtensionPackageEntry) : PackageDialog
}

// Un paquete instalado cuya version del catalogo es estrictamente mas nueva que la instalada.
private fun ExtensionPackageEntry.updateAvailable(): Boolean {
    val current = installedVersion?.takeIf { it.isNotBlank() } ?: return false
    return (status == "installed" || status == "pending_restart") && version.isNotBlank() && ModuleVersion.isNewer(version, current)
}

// Estado de un paquete en palabras para el usuario.
private fun packageStatusLabel(entry: ExtensionPackageEntry): String = when (entry.status) {
    "installing" -> tr("Instalando")
    "error" -> tr("Error al instalar")
    "pending_restart" -> tr("Instalado, pendiente de reinicio")
    "installed" -> tr("Instalado")
    "removed" -> tr("Quitado")
    else -> tr("Disponible")
}

/**
 * Seccion "Paquetes de extensiones" del servidor (solo server owner): catalogo, instalar, quitar y
 * autorizar un paquete sin firma. Se carga al abrirse y consulta el estado mientras se compila.
 */
@Composable
fun ExtensionPackagesSection(
    serverUrl: String?,
    session: LoginResponse?,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    CollapsibleSection(
        title = tr("Paquetes de extensiones"),
        color = colors.accentText,
        modifier = modifier,
        subtitle = tr("Catalogo de extensiones externas del servidor"),
    ) {
        ExtensionPackagesContent(serverUrl, session)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExtensionPackagesContent(serverUrl: String?, session: LoginResponse?) {
    val colors = AppTheme.colors
    val scope = rememberCoroutineScope()
    val token = session?.accessToken
    var entries by remember { mutableStateOf<List<ExtensionPackageEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var dialog by remember { mutableStateOf<PackageDialog?>(null) }
    // Cambia para recargar el catalogo (boton Actualizar o tras una accion).
    var reloadTick by remember { mutableStateOf(0) }
    val canWork = serverUrl != null && !token.isNullOrBlank()
    // Instalar y quitar paquetes del catalogo y autorizar paquetes sin firma son permisos distintos; subir un ZIP o instalar desde una URL es solo del dueno.
    val canManage = session.can(ServerPermission.ExtensionsInstall)
    val canAuthorize = session.can(ServerPermission.ExtensionsAuthorizeUnsigned)
    val isOwner = session.isServerOwner
    val compiling = entries.any { it.status == "installing" }

    // Un solo cliente HTTP por seccion (tambien para el sondeo); se cierra al salir o si cambia el servidor.
    val api = remember(serverUrl) { runCatching { ExtensionApi(serverUrl.orEmpty()) }.getOrNull() }
    DisposableEffect(api) { onDispose { api?.close() } }

    // Ejecuta una llamada con el cliente compartido de la seccion.
    suspend fun <T> withApi(block: suspend ExtensionApi.(String) -> T): T = (api ?: error(tr("URL del servidor invalida"))).block(token.orEmpty())

    LaunchedEffect(serverUrl, token, reloadTick) {
        if (!canWork) return@LaunchedEffect
        loading = true
        try {
            entries = withApi { packageCatalog(it) }
            error = null
        } catch (exception: CompanyException) {
            error = exception.message
        } finally {
            loading = false
        }
    }

    // Mientras un paquete se compila se consulta cada pocos segundos; si el servidor se reinicia, se reintenta.
    LaunchedEffect(compiling, serverUrl, token) {
        if (!compiling || !canWork) return@LaunchedEffect
        repeat(120) {
            delay(4_000)
            try {
                val latest = withApi { packageCatalog(it) }
                entries = latest
                if (latest.none { it.status == "installing" }) return@LaunchedEffect
            } catch (_: CompanyException) {
                // El servidor puede estar reiniciandose para cargar el paquete.
            }
        }
    }

    fun act(id: String, success: String, block: suspend ExtensionApi.(String) -> Unit) {
        busyId = id
        error = null
        message = null
        scope.launch {
            try {
                withApi(block)
                message = success
                reloadTick += 1
            } catch (exception: CompanyException) {
                error = exception.message
            } finally {
                busyId = null
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            tr("Los paquetes vienen del catalogo de extensiones configurado en el servidor. Un paquete firmado se instala directamente; uno sin firma necesita tu autorizacion expresa."),
            color = colors.muted,
            modifier = Modifier.widthIn(max = ContentWidth.Form),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                enabled = canWork && !loading,
                onClick = { reloadTick += 1 },
                colors = ButtonDefaults.buttonColors(containerColor = colors.surfaceAlt, contentColor = colors.accentText),
            ) { Text(tr("Actualizar catalogo")) }
            if (loading) Text(tr("Cargando paquetes..."), color = colors.muted)
        }
        error?.let { Text(it, color = colors.danger) }
        message?.let { Text(it, color = colors.success) }
        // Instalar desde un ZIP o una URL, sin pasar por el catalogo.
        if (isOwner) ManualInstallPanel(
            canWork = canWork,
            stageZip = { id, file -> withApi { uploadPackage(it, id, file.name, file.bytes ?: ByteArray(0)) } },
            stageUrl = { id, url -> withApi { packageFromUrl(it, id, url) } },
            authorize = { stagingToken, text, sha -> withApi { authorizeStaged(it, stagingToken, text, sha) } },
            install = { stagingToken -> withApi { installStaged(it, stagingToken) } },
            onInstalled = { text ->
                message = text
                error = null
                reloadTick += 1
            },
        )
        if (!loading && entries.isEmpty() && error == null) Text(tr("El catalogo no tiene paquetes."), color = colors.muted)

        AdaptiveGrid(modifier = Modifier.fillMaxWidth(), minItemWidth = 420.dp, gap = 12.dp, equalHeight = false) {
            entries.forEach { entry ->
                key(entry.id) {
                    PackageCard(
                        entry = entry,
                        canWork = canWork,
                        canManage = canManage,
                        canAuthorize = canAuthorize,
                        busy = busyId == entry.id || entry.status == "installing",
                        onAuthorizeUnsigned = { dialog = PackageDialog.AuthorizeUnsigned(entry) },
                        onInstall = { dialog = PackageDialog.Install(entry) },
                        onRemove = { dialog = PackageDialog.Remove(entry) },
                        onRebuild = { act(entry.id, tr("Recompilando {0}: el servidor compila el paquete contra su Core y luego se reinicia.", entry.displayName)) { rebuildPackage(it, entry.id) } },
                    )
                }
            }
        }
    }

    when (val current = dialog) {
        is PackageDialog.Install -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = {
                Text(if (current.entry.updateAvailable()) tr("Actualizar {0} a {1}", current.entry.displayName, current.entry.version) else tr("Instalar {0}", current.entry.displayName))
            },
            text = { Text(tr("El servidor se reiniciara para cargar el paquete. Durante unos segundos nadie podra usar la app."), color = colors.text) },
            confirmButton = {
                TextButton(onClick = {
                    dialog = null
                    act(current.entry.id, tr("Instalando {0}: el servidor descarga y compila el paquete y luego se reinicia.", current.entry.displayName)) { installPackage(it, current.entry.id) }
                }) { Text(if (current.entry.updateAvailable()) tr("Actualizar a {0}", current.entry.version) else tr("Instalar")) }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text(tr("Cancelar")) } },
        )
        is PackageDialog.Remove -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(tr("Quitar {0}", current.entry.displayName)) },
            text = { Text(tr("El paquete deja de cargarse la proxima vez que arranque el servidor. Los datos de las empresas no se tocan."), color = colors.text) },
            confirmButton = {
                TextButton(onClick = {
                    dialog = null
                    act(current.entry.id, tr("{0} quitada del servidor.", current.entry.displayName)) { removePackage(it, current.entry.id) }
                }) { Text(tr("Quitar"), color = colors.danger) }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text(tr("Cancelar")) } },
        )
        is PackageDialog.AuthorizeUnsigned -> AuthorizeUnsignedDialog(
            entry = current.entry,
            inspect = { withApi { inspectPackage(it, current.entry.id) } },
            authorize = { text, sha, commit -> withApi { authorizeUnsigned(it, current.entry.id, text, sha, commit) } },
            onAuthorized = {
                dialog = null
                message = tr("Paquete {0} autorizado sin firma. Ya puedes instalarlo.", current.entry.displayName)
                error = null
                reloadTick += 1
            },
            onDismiss = { dialog = null },
        )
        null -> Unit
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
// Tarjeta de un paquete del catalogo con su estado y las acciones que admite.
private fun PackageCard(
    entry: ExtensionPackageEntry,
    canWork: Boolean,
    canManage: Boolean,
    canAuthorize: Boolean,
    busy: Boolean,
    onAuthorizeUnsigned: () -> Unit,
    onInstall: () -> Unit,
    onRemove: () -> Unit,
    onRebuild: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val installed = entry.status == "installed" || entry.status == "pending_restart"
    // Version nueva en el catalogo sobre un paquete ya instalado: se ofrece autorizar (si no esta firmado) y actualizar.
    val updatable = entry.updateAvailable()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.surfaceAlt, MaterialTheme.shapes.small)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(entry.displayName.ifBlank { entry.id }, style = MaterialTheme.typography.titleSmall, color = colors.accentText, modifier = Modifier.weight(1f))
            Surface(
                shape = RoundedCornerShape(50),
                color = colors.surface,
                border = BorderStroke(1.5.dp, if (entry.signed) colors.success else colors.warning),
            ) {
                Text(
                    if (entry.signed) tr("Firmado") else tr("Sin firma"),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.text,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
        Text(entry.description, color = colors.muted)
        Text(
            tr("Modulo {0} · Version {1}", entry.module, entry.version) + (entry.installedVersion?.let { tr(" · Instalada: {0}", it) } ?: ""),
            style = MaterialTheme.typography.bodySmall,
            color = colors.muted,
        )
        if (updatable) {
            Text(
                tr("Actualizacion disponible: {0} → {1}", entry.installedVersion.orEmpty(), entry.version),
                style = MaterialTheme.typography.bodySmall,
                color = colors.warning,
            )
        }
        if (entry.permissions.isNotEmpty()) {
            Text(tr("Permisos: {0}", entry.permissions.joinToString()), style = MaterialTheme.typography.bodySmall, color = colors.muted)
        }
        if (entry.commit.isNotBlank()) {
            Text(tr("Commit {0}", entry.commit.take(8)), style = MaterialTheme.typography.bodySmall, color = colors.muted)
        }
        Text(
            tr("Estado: {0}", packageStatusLabel(entry)) + (entry.message?.takeIf { it.isNotBlank() }?.let { " - $it" } ?: ""),
            style = MaterialTheme.typography.bodySmall,
            color = if (entry.status == "error") colors.danger else colors.text,
        )
        PackageHealthNotice(entry.health, canRebuild = canManage, enabled = canWork && !busy, onRebuild = onRebuild)
        if (entry.status == "pending_restart" || entry.restartRequired) {
            Text(tr("Reinicia el servidor para cargar el paquete."), style = MaterialTheme.typography.bodySmall, color = colors.warning)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            // El catalogo no dice si el hash de esta version ya esta autorizado: se ofrece siempre y el servidor responde.
            if (canAuthorize && !entry.signed && (!installed || updatable)) {
                Button(
                    enabled = canWork && !busy,
                    onClick = { onAuthorizeUnsigned() },
                    colors = ButtonDefaults.buttonColors(containerColor = colors.surface, contentColor = colors.warning),
                    border = BorderStroke(1.dp, colors.warning),
                ) { Text(tr("Autorizar paquete sin firma")) }
            }
            if (canManage && (!installed || updatable)) {
                Button(
                    enabled = canWork && !busy,
                    onClick = { onInstall() },
                    colors = accentButtonColors(),
                ) {
                    Text(
                        when {
                            entry.status == "installing" -> tr("Instalando...")
                            updatable -> tr("Actualizar a {0}", entry.version)
                            entry.status == "error" -> tr("Reintentar")
                            else -> tr("Instalar")
                        },
                    )
                }
            }
            if (canManage && installed) {
                Button(
                    enabled = canWork && !busy,
                    onClick = { onRemove() },
                    colors = ButtonDefaults.buttonColors(containerColor = colors.surface, contentColor = colors.danger),
                ) { Text(tr("Quitar")) }
            }
        }
    }
}

@Composable
/**
 * Autorizar un paquete sin firma: primero se descarga y se inspecciona (commit y hash reales), y la
 * frase de confirmacion lleva los primeros 8 caracteres del hash para que se confirme lo revisado.
 */
private fun AuthorizeUnsignedDialog(
    entry: ExtensionPackageEntry,
    inspect: suspend () -> ExtensionPackageInspection,
    authorize: suspend (text: String, sha256: String, commit: String) -> Unit,
    onAuthorized: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = AppTheme.colors
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    var inspection by remember(entry.id) { mutableStateOf<ExtensionPackageInspection?>(null) }
    var loading by remember(entry.id) { mutableStateOf(true) }
    var busy by remember(entry.id) { mutableStateOf(false) }
    var error by remember(entry.id) { mutableStateOf<String?>(null) }
    var notice by remember(entry.id) { mutableStateOf<String?>(null) }
    var typed by remember(entry.id) { mutableStateOf("") }
    // Cambia para volver a inspeccionar (al abrir y cuando el paquete cambio).
    var inspectTick by remember(entry.id) { mutableStateOf(0) }

    LaunchedEffect(entry.id, inspectTick) {
        loading = true
        inspection = null
        typed = ""
        try {
            inspection = inspect()
            error = null
        } catch (exception: CompanyException) {
            error = exception.message
        } finally {
            loading = false
        }
    }

    val current = inspection
    val phrase = current?.let { "autorizar ${entry.id} ${it.packageSha256.take(8).lowercase()}" }.orEmpty()
    val blocked = current == null || current.signatureProblem != null || current.signed
    val matches = !blocked && typed.trim().equals(phrase, ignoreCase = true)

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(tr("Autorizar paquete sin firma")) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    tr("{0} no tiene una firma valida, asi que nadie garantiza su origen. Una vez instalado, su codigo corre con los privilegios del servidor: puede leer y escribir datos de todas las empresas.", entry.displayName),
                    color = colors.text,
                )
                Text(tr("Autoriza solo paquetes que hayas revisado y de una fuente de confianza."), color = colors.warning)
                if (loading) Text(tr("Descargando y revisando el paquete..."), color = colors.muted)
                if (current != null) {
                    Text(tr("Esto es lo que se descargo ahora:"), color = colors.text, style = MaterialTheme.typography.titleSmall)
                    (current.version ?: entry.version).takeIf { it.isNotBlank() }?.let { version ->
                        Text(
                            tr("Version {0}", version) + (current.installedVersion?.let { tr(" · Instalada: {0}", it) } ?: ""),
                            color = colors.text,
                        )
                    }
                    Text(tr("Commit {0}", current.commit.take(8)), color = colors.text)
                    if (current.commitUrl.isNotBlank()) {
                        TextButton(onClick = { runCatching { uriHandler.openUri(current.commitUrl) } }) {
                            Text(tr("Abrir el commit en el navegador"), color = colors.accentText)
                        }
                        CopyableCode(label = tr("Enlace"), code = current.commitUrl)
                    }
                    Text(tr("Hash {0}...", current.packageSha256.take(12)), color = colors.text)
                    CopyableCode(label = tr("Hash completo"), code = current.packageSha256)
                    if (current.signed) {
                        Text(tr("El paquete esta firmado: no necesita autorizacion."), color = colors.success)
                    }
                    current.signatureProblem?.let {
                        Text(tr("El paquete trae una firma que no vale ({0}). No se puede autorizar.", it), color = colors.danger)
                    }
                    if (!blocked) {
                        Text(tr("Para confirmar escribe: {0}", phrase), color = colors.text)
                        OutlinedTextField(
                            value = typed,
                            onValueChange = { typed = it },
                            label = { Text(tr("Texto de confirmacion")) },
                            singleLine = true,
                            enabled = !busy,
                            colors = appFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                notice?.let { Text(it, color = colors.warning) }
                error?.let { Text(it, color = colors.danger) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = matches && !busy,
                onClick = {
                    val reviewed = current ?: return@TextButton
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            authorize(typed.trim(), reviewed.packageSha256, reviewed.commit)
                            onAuthorized()
                        } catch (exception: CompanyException) {
                            if (exception.status == 409) {
                                // PACKAGE_CHANGED: lo descargado ya no es lo revisado; se inspecciona otra vez.
                                notice = tr("El paquete cambio desde que lo revisaste; revisalo de nuevo.")
                                inspectTick += 1
                            } else {
                                error = exception.message
                            }
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) tr("Autorizando...") else tr("Autorizar"), color = if (matches) colors.danger else colors.muted) }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text(tr("Cancelar")) } },
    )
}

// Limite del servidor para un ZIP de extension; se avisa en el cliente antes de leerlo y subirlo.
private const val MaxZipBytes = 50L * 1024 * 1024

// Mensaje claro segun el codigo HTTP del servidor; en los demas casos, el mensaje del propio servidor.
private fun stagedErrorMessage(exception: CompanyException): String = when (exception.status) {
    413 -> tr("El archivo es demasiado grande: el limite es de 50 MB.")
    502 -> tr("No se pudo descargar el paquete desde esa URL (el servidor no respondio, o la direccion es interna o no esta permitida).")
    409 -> tr("El paquete cambio desde que lo revisaste. Vuelve a subirlo o descargarlo para revisarlo de nuevo.")
    404 -> tr("La sesion de instalacion caduco (dura 30 minutos). Vuelve a subir o descargar el paquete.")
    else -> exception.message ?: tr("No se pudo completar la operacion.")
}

/**
 * Instalar una extension desde un ZIP o una URL (solo server owner). El servidor deja el paquete en
 * preparacion y devuelve su inspeccion; si no esta firmado el dueno lo autoriza revisando el hash y
 * despues lo instala. La preparacion caduca a los 30 minutos.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ManualInstallPanel(
    canWork: Boolean,
    stageZip: suspend (id: String, file: PickedFile) -> ExtensionPackageStagedInspection,
    stageUrl: suspend (id: String, url: String) -> ExtensionPackageStagedInspection,
    authorize: suspend (stagingToken: String, text: String, sha256: String) -> Unit,
    install: suspend (stagingToken: String) -> Unit,
    onInstalled: (String) -> Unit,
) {
    val colors = AppTheme.colors
    val scope = rememberCoroutineScope()
    var id by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var zip by remember { mutableStateOf<PickedFile?>(null) }
    var staged by remember { mutableStateOf<ExtensionPackageStagedInspection?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var authorizing by remember { mutableStateOf(false) }

    val picker = rememberFilePicker(MaxZipBytes) { picked ->
        val file = picked.firstOrNull() ?: return@rememberFilePicker
        zip = null
        error = null
        when {
            !file.name.endsWith(".zip", ignoreCase = true) -> error = tr("Elige un archivo .zip.")
            file.bytes == null -> error = tr("El archivo pesa {0} MB y supera el limite de 50 MB.", file.size / (1024 * 1024))
            else -> zip = file
        }
    }

    // Prepara el paquete en el servidor (subida o descarga) y muestra su inspeccion.
    fun stage(block: suspend () -> ExtensionPackageStagedInspection) {
        busy = true
        error = null
        notice = null
        staged = null
        scope.launch {
            try {
                staged = block()
            } catch (exception: CompanyException) {
                error = stagedErrorMessage(exception)
            } finally {
                busy = false
            }
        }
    }

    // Una sesion caducada (404) o un paquete cambiado (409) obligan a empezar de nuevo.
    fun fail(exception: CompanyException) {
        error = stagedErrorMessage(exception)
        if (exception.status == 404 || exception.status == 409) staged = null
    }

    Column(
        modifier = Modifier.fillMaxWidth().background(colors.surfaceAlt, MaterialTheme.shapes.small).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(tr("Instalar desde archivo o URL"), style = MaterialTheme.typography.titleSmall, color = colors.accentText)
        Text(
            tr("Sube un ZIP (hasta 50 MB) o indica una URL de descarga. Antes de instalar veras el hash del paquete; uno sin firma necesita tu autorizacion expresa."),
            color = colors.muted,
            modifier = Modifier.widthIn(max = ContentWidth.Form),
        )
        OutlinedTextField(
            value = id,
            onValueChange = { id = it },
            label = { Text(tr("Id de la extension")) },
            singleLine = true,
            enabled = !busy,
            colors = appFieldColors(),
            modifier = Modifier.fillMaxWidth().widthIn(max = ContentWidth.Form),
        )
        Text(tr("Desde archivo (ZIP)"), style = MaterialTheme.typography.labelLarge, color = colors.text)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = canWork && !busy && picker.supported,
                onClick = { picker.pickFiles() },
                colors = ButtonDefaults.buttonColors(containerColor = colors.surface, contentColor = colors.accentText),
            ) { Text(tr("Elegir ZIP")) }
            Button(
                enabled = canWork && !busy && zip != null && id.isNotBlank(),
                onClick = { zip?.let { file -> stage { stageZip(id.trim(), file) } } },
                colors = accentButtonColors(),
            ) { Text(tr("Subir y revisar")) }
        }
        Text(zip?.let { tr("{0} ({1} KB)", it.name, it.size / 1024) } ?: tr("Ningun archivo elegido"), color = colors.muted)
        if (!picker.supported) Text(tr("Esta plataforma aun no permite elegir archivos."), color = colors.warning)
        Text(tr("Desde URL"), style = MaterialTheme.typography.labelLarge, color = colors.text)
        OutlinedTextField(
            value = url,
            onValueChange = { url = it },
            label = { Text(tr("URL del paquete (https://...)")) },
            singleLine = true,
            enabled = !busy,
            colors = appFieldColors(),
            modifier = Modifier.fillMaxWidth().widthIn(max = ContentWidth.Form),
        )
        Button(
            enabled = canWork && !busy && url.isNotBlank() && id.isNotBlank(),
            onClick = { stage { stageUrl(id.trim(), url.trim()) } },
            colors = accentButtonColors(),
        ) { Text(tr("Descargar y revisar")) }
        if (busy) Text(tr("Trabajando..."), color = colors.muted)
        error?.let { Text(it, color = colors.danger) }
        notice?.let { Text(it, color = colors.success) }

        staged?.let { current ->
            Column(
                modifier = Modifier.fillMaxWidth().background(colors.surface, MaterialTheme.shapes.small).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(tr("Paquete listo para revisar: {0}", current.id), style = MaterialTheme.typography.titleSmall, color = colors.accentText)
                Text(
                    tr("Origen: ") + (if (current.source == "url") tr("URL") else tr("archivo ZIP")) + (current.sourceUrl?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.muted,
                )
                Text(
                    if (current.signed) tr("Firmado") + (current.keyId?.let { tr(" con la clave {0}", it) } ?: "") else tr("Sin firma"),
                    color = if (current.signed) colors.success else colors.warning,
                )
                current.signatureProblem?.let {
                    Text(tr("La firma del paquete no vale ({0}). No se puede autorizar ni instalar.", it), color = colors.danger)
                }
                CopyableCode(label = tr("Hash del paquete"), code = current.packageSha256)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    TextButton(enabled = !busy, onClick = { staged = null }) { Text(tr("Descartar")) }
                    if (current.installable) {
                        Button(
                            enabled = canWork && !busy,
                            colors = accentButtonColors(),
                            onClick = {
                                busy = true
                                error = null
                                scope.launch {
                                    try {
                                        install(current.stagingToken)
                                        staged = null
                                        id = ""
                                        url = ""
                                        zip = null
                                        notice = null
                                        onInstalled(tr("Instalando {0}: el servidor compila el paquete y luego se reinicia.", current.id))
                                    } catch (exception: CompanyException) {
                                        fail(exception)
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        ) { Text(tr("Instalar")) }
                    } else if (current.signatureProblem == null) {
                        Button(
                            enabled = canWork && !busy,
                            onClick = { authorizing = true },
                            colors = ButtonDefaults.buttonColors(containerColor = colors.surface, contentColor = colors.warning),
                            border = BorderStroke(1.dp, colors.warning),
                        ) { Text(tr("Autorizar paquete sin firma")) }
                    }
                }
            }
        }
    }

    val reviewed = staged
    if (authorizing && reviewed != null) {
        AuthorizeStagedDialog(
            inspection = reviewed,
            authorize = { text -> authorize(reviewed.stagingToken, text, reviewed.packageSha256) },
            onAuthorized = {
                authorizing = false
                // Autorizado el hash, el paquete ya se puede instalar con el boton Instalar.
                staged = reviewed.copy(installable = true)
                notice = tr("Paquete autorizado sin firma. Pulsa Instalar para continuar.")
                error = null
            },
            onFailed = { exception ->
                authorizing = false
                fail(exception)
            },
            onDismiss = { authorizing = false },
        )
    }
}

@Composable
/**
 * Autorizar un paquete sin firma ya inspeccionado: se muestra el hash y la frase de confirmacion lleva
 * sus primeros 8 caracteres, para que se confirme exactamente lo revisado.
 */
private fun AuthorizeStagedDialog(
    inspection: ExtensionPackageStagedInspection,
    authorize: suspend (text: String) -> Unit,
    onAuthorized: () -> Unit,
    onFailed: (CompanyException) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = AppTheme.colors
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var typed by remember { mutableStateOf("") }
    val phrase = "autorizar ${inspection.id} ${inspection.packageSha256.take(8).lowercase()}"
    val matches = typed.trim().equals(phrase, ignoreCase = true)

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(tr("Autorizar paquete sin firma")) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    tr("{0} no tiene una firma valida, asi que nadie garantiza su origen. Una vez instalado, su codigo corre con los privilegios del servidor: puede leer y escribir datos de todas las empresas.", inspection.id),
                    color = colors.text,
                )
                Text(tr("Autoriza solo paquetes que hayas revisado y de una fuente de confianza."), color = colors.warning)
                Text(tr("Hash {0}...", inspection.packageSha256.take(12)), color = colors.text)
                CopyableCode(label = tr("Hash completo"), code = inspection.packageSha256)
                Text(tr("Para confirmar escribe: {0}", phrase), color = colors.text)
                OutlinedTextField(
                    value = typed,
                    onValueChange = { typed = it },
                    label = { Text(tr("Texto de confirmacion")) },
                    singleLine = true,
                    enabled = !busy,
                    colors = appFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { Text(it, color = colors.danger) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = matches && !busy,
                onClick = {
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            authorize(typed.trim())
                            onAuthorized()
                        } catch (exception: CompanyException) {
                            // 404 y 409 invalidan la preparacion: se cierra el dialogo y se explica fuera.
                            if (exception.status == 404 || exception.status == 409) onFailed(exception) else error = exception.message
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) tr("Autorizando...") else tr("Autorizar"), color = if (matches) colors.danger else colors.muted) }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text(tr("Cancelar")) } },
    )
}
