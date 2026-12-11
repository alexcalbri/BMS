package com.ideasdeveloper.bms.app.features.modules.ui

import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.layout.StickyScrollbarHost
import com.ideasdeveloper.bms.app.core.layout.showsHorizontalScrollbar
import com.ideasdeveloper.bms.app.core.theme.accentButtonColors
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.core.theme.webThemeQuery
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ideasdeveloper.bms.app.core.platform.EmbeddedWebView
import com.ideasdeveloper.bms.app.core.platform.prepareEmbeddedWebView
import com.ideasdeveloper.bms.app.core.platform.saveBinaryFile
import com.ideasdeveloper.bms.app.core.platform.saveTextFile
import com.ideasdeveloper.bms.app.core.platform.supportsEmbeddedWebView
import com.ideasdeveloper.bms.app.core.session.SessionStore
import com.ideasdeveloper.bms.app.features.viewas.viewAsReadOnly
import com.ideasdeveloper.bms.app.features.shell.ui.LocalSidebarShowsNavigation
import com.ideasdeveloper.bms.app.features.modules.data.ModuleApi
import com.ideasdeveloper.bms.app.features.modules.data.ModuleException
import com.ideasdeveloper.bms.app.features.modules.data.TablePrefsApi
import com.ideasdeveloper.bms.app.features.printing.PrintActionOutcome
import com.ideasdeveloper.bms.app.features.printing.runPrintAction
import com.ideasdeveloper.bms.ui.ModuleUiEntry
import com.ideasdeveloper.bms.ui.UiAction
import com.ideasdeveloper.bms.ui.UiDownload
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiNavigate
import com.ideasdeveloper.bms.ui.UiNavigation
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiOpenExtensions
import com.ideasdeveloper.bms.ui.UiOpenUrl
import com.ideasdeveloper.bms.ui.UiOpenModule
import com.ideasdeveloper.bms.ui.UiPrint
import com.ideasdeveloper.bms.ui.UiRequest
import com.ideasdeveloper.bms.ui.UiScreen
import com.ideasdeveloper.bms.ui.UiTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.decodeToImageBitmap

// Datos de sesion necesarios para llamar rutas de un modulo de empresa.
data class ModuleCallContext(val serverUrl: String, val accessToken: String, val companyCode: String)

// Tiempo maximo que se espera un guardado automatico al salir de un formulario (AUTOGUARDADO_CONTRATO.md §3).
private const val ExitFlushMillis = 5_000L

// Controladores de guardado automatico de la pantalla actual, por id de formulario. No es estado de Compose: show() lo reemplaza
// antes de publicar la pantalla nueva, y las lambdas del contexto lo leen al ejecutarse.
private class AutosaveControllers {
    var map: Map<String, FormAutosaveController> = emptyMap()

    // El host cambia de pantalla o se destruye: lo pendiente termina fuera del host y se avisa `done`.
    fun releaseAll() {
        val old = map
        map = emptyMap()
        old.values.forEach { it.release() }
    }
}

// Pregunta al salir de un formulario con guardado automatico: [discard] = «¿Descartar lo escrito?»; si no, «No se pudo guardar».
private class ExitPrompt(val discard: Boolean, val proceed: () -> Unit)

/**
 * Pantalla de otro modulo pedida por una accion UiOpenModule (por ejemplo el lead del CRM desde el
 * historial de un cliente): la app abre ese modulo y su host la muestra en lugar de su inicio.
 */
object ModuleDeepLinks {
    private var pending: Pair<String, UiNavigate>? = null

    fun open(action: UiOpenModule) {
        pending = action.moduleId to UiNavigate(action.screen, action.params)
    }

    // Al cerrar sesion no debe quedar una pantalla pedida por el usuario anterior.
    fun clear() {
        pending = null
    }

    // La pantalla pedida para [moduleId], una sola vez.
    fun take(moduleId: String): UiNavigate? = pending?.takeIf { it.first == moduleId }?.second?.also { pending = null }
}

/**
 * Dibuja la interfaz nativa de un modulo pidiendo cada pantalla al servidor. [initial] es la primera
 * pantalla (por defecto la de inicio del modulo); [onOpenModule] abre una pantalla de otro modulo.
 */
@Composable
fun NativeModuleHost(
    ui: ModuleUiEntry,
    context: ModuleCallContext,
    companyAccent: Color,
    modifier: Modifier = Modifier,
    initial: UiNavigate? = null,
    onOpenModule: (UiOpenModule) -> Unit = {},
    // Abre la pantalla nativa de extensiones filtrada a un modulo (UiOpenExtensions).
    onOpenExtensions: (String) -> Unit = {},
    // Abre «Impresoras de este equipo» desde el aviso de una impresión que no salió.
    onOpenPrinters: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    var screen by remember(ui.entry) { mutableStateOf<UiScreen?>(null) }
    var forms by remember(ui.entry) { mutableStateOf<Map<String, Map<String, String>>>(emptyMap()) }
    var busy by remember(ui.entry) { mutableStateOf(false) }
    var error by remember(ui.entry) { mutableStateOf<String?>(null) }
    var message by remember(ui.entry) { mutableStateOf<UiNotice?>(null) }
    var pendingConfirm by remember(ui.entry) { mutableStateOf<UiRequest?>(null) }
    // Impresión que no salió del todo: se avisa con un diálogo para que no pase desapercibida.
    var printAttention by remember(ui.entry) { mutableStateOf<PrintActionOutcome?>(null) }
    var lastNavigation by remember(ui.entry) { mutableStateOf(initial ?: UiNavigate(ui.home)) }
    val controllers = remember(ui.entry) { AutosaveControllers() }
    var exitPrompt by remember(ui.entry) { mutableStateOf<ExitPrompt?>(null) }
    val currentContext by rememberUpdatedState(context)

    // Un formulario con `autosave` guarda mientras se edita, salvo durante «ver como» (solo lectura: sigue el boton).
    fun autosaveControllersFor(next: UiScreen): Map<String, FormAutosaveController> {
        if (SessionStore.session.value?.viewAs != null) return emptyMap()
        return buildMap {
            collectForms(next.body) { form ->
                val autosave = form.autosave ?: return@collectForms
                put(
                    form.id,
                    FormAutosaveController(
                        form = form,
                        autosave = autosave,
                        values = { forms[form.id].orEmpty() },
                        applyValues = { merged -> forms = forms + (form.id to merged) },
                        applyLocation = { location -> lastNavigation = location },
                        call = { currentContext },
                        scope = scope,
                    ),
                )
            }
        }
    }

    fun show(next: UiScreen) {
        // Antes de cambiar los valores: lo pendiente de los formularios que se van se termina con los valores de ahora.
        controllers.releaseAll()
        controllers.map = autosaveControllersFor(next)
        screen = next
        // Cada pantalla trae los valores iniciales de sus formularios.
        forms = buildMap { collectForms(next.body) { form -> put(form.id, form.values) } }
    }

    fun run(block: suspend (ModuleApi) -> Unit) {
        busy = true
        error = null
        message = null
        scope.launch {
            try {
                val api = ModuleApi(context.serverUrl)
                try {
                    block(api)
                } finally {
                    api.close()
                }
            } catch (exception: ModuleException) {
                error = exception.message
            } finally {
                busy = false
            }
        }
    }

    fun perform(action: UiAction, confirmed: Boolean = false) {
        val formValues = action.formId?.let { forms[it] }
        when (action) {
            is UiNavigate -> {
                lastNavigation = action
                run { api -> show(api.screen(context.accessToken, context.companyCode, ui.entry, action.screen, action.params + formValues.orEmpty())) }
            }
            is UiRequest -> if (action.confirm != null && !confirmed) {
                pendingConfirm = action
            } else {
                run { api -> show(api.request(context.accessToken, context.companyCode, action, formValues)) }
            }
            is UiDownload -> run { api ->
                val text = api.download(context.accessToken, context.companyCode, action.route, action.params + formValues.orEmpty())
                message = UiNotice(saveTextFile(action.fileName, text, "text/csv;charset=utf-8"), UiTone.Success)
            }
            is UiPrint -> run { api ->
                val outcome = runPrintAction(api, context.serverUrl, context.accessToken, context.companyCode, action, formValues)
                outcome.screen?.let { show(it) }
                message = outcome.notice
                printAttention = outcome.takeIf { it.attention }
            }
            is UiOpenUrl -> runCatching { uriHandler.openUri(action.url) }
            is UiOpenModule -> onOpenModule(action)
            is UiOpenExtensions -> onOpenExtensions(action.moduleId)
            else -> Unit
        }
    }

    // Salir de formularios con guardado automatico: 1) lo pendiente o en vuelo se envia y se espera hasta 5 s; si falla, se pregunta si
    // se sale perdiendo los cambios; 2) si faltan requeridos y el usuario escribio algo, «¿Descartar?»; 3) se avisa `done` sin esperar.
    fun leaveForms(proceed: () -> Unit) {
        val active = controllers.map.values.toList()
        val pending = active.filter { it.needsExitCheck() }
        if (pending.isEmpty()) {
            active.forEach { it.finish() }
            proceed()
            return
        }
        busy = true
        scope.launch {
            val results = withTimeoutOrNull(ExitFlushMillis) { pending.map { it.flush() } }
            busy = false
            when {
                results == null || FlushResult.Failed in results -> exitPrompt = ExitPrompt(discard = false, proceed = proceed)
                FlushResult.Blocked in results -> exitPrompt = ExitPrompt(discard = true, proceed = proceed)
                else -> {
                    active.forEach { it.finish() }
                    proceed()
                }
            }
        }
    }

    fun execute(action: UiAction, confirmed: Boolean = false) {
        val leaves = action is UiNavigate || action is UiRequest || action is UiOpenModule || action is UiOpenExtensions
        // La pregunta de confirmar va primero; el guardado de salida corre al confirmar.
        val asksConfirmation = action is UiRequest && action.confirm != null && !confirmed
        if (!leaves || asksConfirmation || controllers.map.isEmpty()) {
            perform(action, confirmed)
        } else {
            leaveForms { perform(action, confirmed) }
        }
    }

    DisposableEffect(ui.entry) {
        onDispose { controllers.releaseAll() }
    }

    LaunchedEffect(ui.entry, context) { execute(initial ?: UiNavigate(ui.home)) }

    val appColors = AppTheme.colors
    val colors = remember(appColors) { ModuleColors.from(appColors) }
    // execute() es una funcion local que cambia en cada recomposicion: las lambdas estables del contexto
    // la llaman a traves de este estado para no quedarse con una version vieja.
    val currentExecute by rememberUpdatedState<(UiAction) -> Unit> { action -> execute(action) }
    // Se recrea solo si cambia algo que el contexto expone; las lambdas leen `forms` al ejecutarse, asi que
    // quienes llaman a formValue desde la composicion siguen observando los cambios.
    // «Ver como» (solo lectura): se calcula una vez aqui y solo reinicia el contexto si la observacion empieza o termina.
    val sessionState = SessionStore.session.collectAsState()
    val readOnlyObservation by remember { derivedStateOf { viewAsReadOnly(sessionState.value) } }
    val renderContext = remember(colors, busy, context, ui.entry, readOnlyObservation) {
        ModuleRenderContext(
            colors = colors,
            busy = busy,
            readOnlyObservation = readOnlyObservation,
            formValue = { formId, key -> forms[formId]?.get(key).orEmpty() },
            setFormValue = { formId, key, value ->
                val changed = forms[formId]?.get(key).orEmpty() != value
                forms = forms + (formId to (forms[formId].orEmpty() + (key to value)))
                if (changed) controllers.map[formId]?.onChanged(key)
            },
            onAction = { currentExecute(it) },
            loadImage = { url -> ModuleImageCache.load(context, url) },
            suggest = { route, params ->
                val api = ModuleApi(context.serverUrl)
                try {
                    api.suggestions(context.accessToken, context.companyCode, route, params)
                } finally {
                    api.close()
                }
            },
            uploadFile = { route, file ->
                val api = ModuleApi(context.serverUrl)
                try {
                    api.upload(context.accessToken, context.companyCode, route, file.name, file.path, file.mimeType, file.bytes ?: ByteArray(0))
                } finally {
                    api.close()
                }
            },
            saveTablePrefs = { prefsId, columns, groups ->
                val api = TablePrefsApi(context.serverUrl)
                try {
                    api.save(context.accessToken, context.companyCode, prefsId, columns, groups)
                    // El servidor ya devuelve las columnas y los grupos en el orden del usuario: se recarga la pantalla actual.
                    currentExecute(lastNavigation)
                    null
                } catch (exception: ModuleException) {
                    exception.message
                } finally {
                    api.close()
                }
            },
            autosave = { formId -> controllers.map[formId] },
            downloadFile = { route, file ->
                val api = ModuleApi(context.serverUrl)
                try {
                    saveBinaryFile(file.name, api.downloadFile(context.accessToken, context.companyCode, route, file.id), "application/octet-stream")
                } catch (exception: ModuleException) {
                    exception.message ?: tr("No se pudo descargar {0}.", file.name)
                } finally {
                    api.close()
                }
            },
        )
    }

    ModuleScreenLayout(
        screen = screen,
        context = renderContext,
        message = message,
        error = error,
        onRetry = { execute(lastNavigation) },
        modifier = modifier,
    )

    exitPrompt?.let { prompt ->
        AlertDialog(
            onDismissRequest = { exitPrompt = null },
            text = { Text(if (prompt.discard) tr("¿Descartar lo escrito?") else tr("No se pudo guardar. ¿Salir y perder los cambios?")) },
            confirmButton = {
                TextButton(onClick = {
                    exitPrompt = null
                    // Se sale a proposito: lo pendiente ya no se reintenta.
                    controllers.map.values.forEach { it.abandon() }
                    controllers.map.values.forEach { it.finish() }
                    prompt.proceed()
                }) { Text(if (prompt.discard) tr("Descartar") else tr("Salir sin guardar")) }
            },
            dismissButton = {
                TextButton(onClick = { exitPrompt = null }) { Text(if (prompt.discard) tr("Seguir editando") else tr("Quedarme")) }
            },
        )
    }

    printAttention?.let { outcome ->
        AlertDialog(
            onDismissRequest = { printAttention = null },
            title = { Text(tr("Impresión")) },
            text = { Text(outcome.notice?.text.orEmpty()) },
            confirmButton = {
                if (outcome.canConfigure) {
                    TextButton(onClick = {
                        printAttention = null
                        onOpenPrinters()
                    }) { Text(tr("Configurar impresoras")) }
                } else {
                    TextButton(onClick = { printAttention = null }) { Text(tr("Entendido")) }
                }
            },
            dismissButton = {
                if (outcome.canConfigure) TextButton(onClick = { printAttention = null }) { Text(tr("Cerrar")) }
            },
        )
    }

    pendingConfirm?.let { request ->
        AlertDialog(
            onDismissRequest = { pendingConfirm = null },
            text = { Text(request.confirm.orEmpty()) },
            confirmButton = {
                TextButton(onClick = {
                    pendingConfirm = null
                    execute(request, confirmed = true)
                }) { Text(tr("Continuar")) }
            },
            dismissButton = { TextButton(onClick = { pendingConfirm = null }) { Text(tr("Cancelar")) } },
        )
    }
}

/**
 * Diseno sin estado de una pantalla de modulo: menu lateral en pantallas anchas (>= 840dp)
 * y barra horizontal en telefonos.
 */
@Composable
fun ModuleScreenLayout(
    screen: UiScreen?,
    context: ModuleRenderContext,
    message: UiNotice?,
    error: String?,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = context.colors
    BoxWithConstraints(modifier = modifier.fillMaxSize().background(colors.background)) {
        val wide = maxWidth >= 840.dp
        // Con la barra lateral de la app, esas mismas funciones ya estan alli: no se duplica la navegacion del modulo.
        val navigation = screen?.navigation.takeUnless { LocalSidebarShowsNavigation.current }
        val verticalState = rememberScrollState()
        val content: @Composable (Modifier) -> Unit = { contentModifier ->
            // El host va fuera del scroll vertical: la barra horizontal del pipeline queda pegada abajo.
            StickyScrollbarHost(verticalState, modifier = contentModifier) {
            Column(
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(verticalState)
                    .padding(if (wide) 24.dp else 16.dp)
                    // Deja sitio a la barra superpuesta para que no tape el final del contenido.
                    .padding(bottom = if (showsHorizontalScrollbar) 20.dp else 0.dp),
            ) {
                if (context.busy) LinearProgressIndicator(color = colors.accent, trackColor = colors.surfaceAlt, modifier = Modifier.fillMaxWidth())
                screen?.notice?.let { ModuleNoticeBanner(it, colors) }
                message?.let { ModuleNoticeBanner(it, colors) }
                error?.let { failure ->
                    ModuleNoticeBanner(UiNotice(failure, UiTone.Danger), colors)
                    if (screen == null) {
                        Button(onClick = onRetry, colors = accentButtonColors()) { Text(tr("Reintentar")) }
                    }
                }
                when (screen) {
                    null -> if (context.busy) CircularProgressIndicator(color = colors.accent)
                    else -> {
                        val filters = remember(screen.body) { filterBlocks(screen.body) }
                        screen.body.forEach { ModuleNodeOrFilters(it, filters, context) }
                    }
                }
            }
            }
        }
        when {
            navigation == null -> content(Modifier.fillMaxSize())
            wide -> Row(modifier = Modifier.fillMaxSize()) {
                ModuleSidebar(navigation, colors, enabled = !context.busy, onAction = context.onAction)
                content(Modifier.weight(1f).fillMaxHeight())
            }
            else -> Column(modifier = Modifier.fillMaxSize()) {
                ModuleTopNavigation(navigation, colors, enabled = !context.busy, onAction = context.onAction)
                content(Modifier.weight(1f).fillMaxWidth())
            }
        }
    }
}

@Composable
private fun ModuleSidebar(navigation: UiNavigation, colors: ModuleColors, enabled: Boolean, onAction: (UiAction) -> Unit) {
    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .width(230.dp)
            .fillMaxHeight()
            .background(colors.surface)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 20.dp),
    ) {
        if (navigation.title.isNotBlank()) {
            Text(navigation.title.uppercase(), color = colors.text, fontWeight = FontWeight.ExtraBold, letterSpacing = 2.sp, modifier = Modifier.padding(bottom = 12.dp))
        }
        navigation.items.forEach { item ->
            val selected = item.id == navigation.selected
            Text(
                item.label,
                color = if (selected) colors.text else colors.muted,
                fontSize = 14.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (selected) colors.surfaceAlt else Color.Transparent, RoundedCornerShape(10.dp))
                    .clickable(enabled = enabled) { onAction(item.action) }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            )
        }
    }
}

@Composable
private fun ModuleTopNavigation(navigation: UiNavigation, colors: ModuleColors, enabled: Boolean, onAction: (UiAction) -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().background(colors.surface).padding(vertical = 10.dp)) {
        if (navigation.title.isNotBlank()) {
            Text(navigation.title.uppercase(), color = colors.text, fontWeight = FontWeight.ExtraBold, letterSpacing = 2.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        ) {
            navigation.items.forEach { item ->
                val selected = item.id == navigation.selected
                Text(
                    item.label,
                    color = if (selected) colors.text else colors.muted,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .background(if (selected) colors.surfaceAlt else Color.Transparent, RoundedCornerShape(10.dp))
                        .clickable(enabled = enabled) { onAction(item.action) }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
    }
}

/**
 * Abre la interfaz web propia de un modulo. La sesion se cambia por un enlace de un solo uso;
 * en Android se muestra dentro de la app y en las demas plataformas en el navegador.
 */
@Composable
fun WebModuleHost(moduleId: String, context: ModuleCallContext, companyAccent: Color, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    var url by remember(moduleId) { mutableStateOf<String?>(null) }
    var error by remember(moduleId) { mutableStateOf<String?>(null) }
    var openedOutside by remember(moduleId) { mutableStateOf(false) }
    var progress by remember(moduleId) { mutableStateOf<String?>(null) }
    val themeQuery = AppTheme.colors.webThemeQuery()

    fun open() {
        error = null
        scope.launch {
            try {
                // El enlace vence en 60 s: primero se prepara el navegador (puede descargar Chromium).
                val embedded = supportsEmbeddedWebView && prepareEmbeddedWebView { progress = it }
                progress = null
                val api = ModuleApi(context.serverUrl)
                val sessionUrl = try {
                    api.webSession(context.accessToken, context.companyCode, moduleId)
                } finally {
                    api.close()
                }
                // La sesion ya trae ?ticket=; el servidor reenvia el tema a la primera pagina del modulo.
                val themedUrl = sessionUrl + themeQuery
                if (embedded) {
                    url = themedUrl
                } else {
                    uriHandler.openUri(themedUrl)
                    openedOutside = true
                }
            } catch (exception: ModuleException) {
                error = exception.message
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Throwable) {
                error = tr("No se pudo abrir el módulo: {0}", exception.message)
            }
        }
    }

    LaunchedEffect(moduleId, context) { open() }

    val embedded = url
    if (embedded != null) {
        EmbeddedWebView(embedded, modifier.fillMaxSize())
        return
    }
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(24.dp)) {
            when {
                error != null -> Text(error.orEmpty(), color = AppTheme.colors.danger)
                openedOutside -> Text(tr("El módulo se abrió en tu navegador."), color = AppTheme.colors.onScreen)
                else -> {
                    CircularProgressIndicator(color = AppTheme.colors.onScreen)
                    progress?.let { Text(it, color = AppTheme.colors.onScreen) }
                }
            }
            if (error != null || openedOutside) {
                Button(onClick = { open() }, colors = ButtonDefaults.buttonColors(containerColor = companyAccent)) {
                    Text(if (openedOutside) tr("Abrir de nuevo") else tr("Reintentar"))
                }
            }
        }
    }
}

private fun collectForms(nodes: List<UiNode>, onForm: (UiForm) -> Unit) {
    nodes.forEach { node ->
        when (node) {
            is UiForm -> onForm(node)
            is com.ideasdeveloper.bms.ui.UiColumn -> collectForms(node.children, onForm)
            is com.ideasdeveloper.bms.ui.UiRow -> collectForms(node.children, onForm)
            is com.ideasdeveloper.bms.ui.UiGrid -> collectForms(node.children, onForm)
            is com.ideasdeveloper.bms.ui.UiCard -> {
                collectForms(node.children, onForm)
                collectForms(node.actions, onForm)
            }
            else -> Unit
        }
    }
}

// Cache en memoria de imagenes de modulos; evita descargarlas de nuevo al cambiar de pantalla.
private object ModuleImageCache {
    private const val MaxEntries = 40
    private val images = LinkedHashMap<String, ImageBitmap>()

    suspend fun load(context: ModuleCallContext, url: String): ImageBitmap? {
        // Las rutas de modulo dependen de la empresa; las URL externas no.
        val key = if (url.startsWith("/")) "${context.serverUrl}|${context.companyCode}|$url" else url
        images[key]?.let { return it }
        val bitmap = try {
            val api = ModuleApi(context.serverUrl)
            val bytes = try {
                api.image(context.accessToken, context.companyCode, url)
            } finally {
                api.close()
            }
            bytes.decodeToImageBitmap()
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Throwable) {
            return null
        }
        if (images.size >= MaxEntries) images.remove(images.keys.first())
        images[key] = bitmap
        return bitmap
    }
}
