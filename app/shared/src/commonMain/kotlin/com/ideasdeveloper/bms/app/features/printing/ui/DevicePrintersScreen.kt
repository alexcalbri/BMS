package com.ideasdeveloper.bms.app.features.printing.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ideasdeveloper.bms.app.core.config.ClientConfiguration
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.layout.AdaptiveGrid
import com.ideasdeveloper.bms.app.core.layout.AdaptiveLayout
import com.ideasdeveloper.bms.app.core.layout.ContentWidth
import com.ideasdeveloper.bms.app.core.layout.contentWidth
import com.ideasdeveloper.bms.app.core.platform.supportedPrinterKinds
import com.ideasdeveloper.bms.app.core.platform.supportsBrowserPrint
import com.ideasdeveloper.bms.app.core.platform.systemPrinters
import com.ideasdeveloper.bms.app.core.printing.DevicePrinter
import com.ideasdeveloper.bms.app.core.printing.DevicePrinterConfig
import com.ideasdeveloper.bms.app.core.printing.DevicePrinters
import com.ideasdeveloper.bms.app.core.printing.PrinterCodepages
import com.ideasdeveloper.bms.app.core.printing.PrinterColumns
import com.ideasdeveloper.bms.app.core.printing.PrinterIssue
import com.ideasdeveloper.bms.app.core.printing.PrinterKinds
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.core.theme.accentButtonColors
import com.ideasdeveloper.bms.app.core.theme.appFieldColors
import com.ideasdeveloper.bms.app.features.auth.data.LoginResponse
import com.ideasdeveloper.bms.app.features.printing.PrintRunner
import com.ideasdeveloper.bms.app.features.printing.data.PrintTargetsCache
import com.ideasdeveloper.bms.app.features.shell.ui.AuthenticatedScreen
import com.ideasdeveloper.bms.app.features.shell.ui.AuthenticatedTopBar
import com.ideasdeveloper.bms.app.features.shell.ui.ClosableView
import com.ideasdeveloper.bms.app.features.shell.ui.ConfirmDialog
import com.ideasdeveloper.bms.printing.TicketAlign
import com.ideasdeveloper.bms.printing.TicketColumns
import com.ideasdeveloper.bms.printing.TicketDocument
import com.ideasdeveloper.bms.printing.TicketFeed
import com.ideasdeveloper.bms.printing.TicketSeparator
import com.ideasdeveloper.bms.printing.TicketSize
import com.ideasdeveloper.bms.printing.TicketText
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiPrintJob
import com.ideasdeveloper.bms.ui.UiPrintTargets
import com.ideasdeveloper.bms.ui.UiTone
import kotlinx.coroutines.launch

// «Ajustes > Impresoras de este equipo»: alta, edición y baja de las impresoras del equipo, la de por defecto, la impresora de cada
// destino que declaran los módulos y una prueba de impresión. Lo guardado vive en este dispositivo (DevicePrinters).

// ── Pantalla ──

@Composable
fun DevicePrintersScreen(
    configuration: ClientConfiguration?,
    session: LoginResponse?,
    onSettings: () -> Unit,
    onLogout: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    val scope = rememberCoroutineScope()
    val serverUrl = configuration?.serverUrl
    val companyCode = session?.companyCode ?: session?.workspaceCompanyCode
    val token = session?.accessToken
    var targets by remember { mutableStateOf<UiPrintTargets?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var config by remember(serverUrl, companyCode) { mutableStateOf(if (serverUrl != null && companyCode != null) DevicePrinters.load(serverUrl, companyCode) else DevicePrinterConfig()) }
    var editing by remember { mutableStateOf<EditingPrinter?>(null) }
    var removing by remember { mutableStateOf<DevicePrinter?>(null) }
    var testing by remember { mutableStateOf(false) }
    var testNotice by remember { mutableStateOf<UiNotice?>(null) }
    val kinds = supportedPrinterKinds

    LaunchedEffect(serverUrl, companyCode, token) {
        if (serverUrl != null && companyCode != null && token != null) targets = PrintTargetsCache.get(serverUrl, token, companyCode, force = true)
        loaded = true
    }

    fun change(next: DevicePrinterConfig) {
        config = next
        if (serverUrl != null && companyCode != null) DevicePrinters.save(serverUrl, companyCode, next)
    }

    // La prueba usa lo mismo que una impresión real: la impresora asignada al destino, o la de por defecto.
    fun runTest(testConfig: DevicePrinterConfig, moduleId: String, targetKey: String, label: String) {
        if (testing) return
        testing = true
        testNotice = null
        scope.launch {
            val job = UiPrintJob(id = "test", target = targetKey, document = testDocument(label))
            val summary = PrintRunner.execute(listOf(job), moduleId, testConfig)
            testNotice = PrintRunner.notice(summary) { label }
            testing = false
        }
    }

    AuthenticatedScreen(
        modifier = modifier.background(colors.screenBrush),
        topBar = {
            AuthenticatedTopBar(
                title = tr("Impresoras de este equipo"),
                subtitle = tr("Ajustes"),
                primaryColor = colors.accent,
                onReturnToDashboard = onClose,
                onSettings = onSettings,
                onLogout = onLogout,
            )
        },
    ) {
        ClosableView(
            onClose = onClose,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(bottom = 16.dp)
                .contentWidth(ContentWidth.Wide, 0.9f),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(AdaptiveLayout.gap),
            ) {
                val current = targets
                when {
                    !loaded -> PrintCard { CircularProgressIndicator(color = colors.accent) }
                    current == null -> PrintCard { Muted(tr("No se pudo consultar al servidor qué impresiones hay disponibles. Vuelve a intentarlo más tarde.")) }
                    !current.canConfigure -> PrintCard { Muted(tr("No tienes permiso para configurar las impresoras de este equipo.")) }
                    kinds.isEmpty() -> UnsupportedPrinting(onTest = { runTest(DevicePrinterConfig(), "device", "test", tr("Prueba")) }, testing = testing)
                    else -> AdaptiveGrid(minItemWidth = 440.dp, gap = AdaptiveLayout.gap, equalHeight = false) {
                        PrintersCard(
                            config = config,
                            testing = testing,
                            onAdd = { editing = EditingPrinter(null) },
                            onEdit = { editing = EditingPrinter(it) },
                            onRemove = { removing = it },
                            onDefault = { change(DevicePrinters.withDefault(config, it.id)) },
                            onTest = { printer -> runTest(DevicePrinterConfig(listOf(printer), printer.id), "device", "test", printer.name) },
                        )
                        TargetsCard(
                            targets = current,
                            config = config,
                            testing = testing,
                            onAssign = { key, printerId -> change(DevicePrinters.withAssignment(config, key, printerId)) },
                            onTest = { moduleId, key, label -> runTest(config, moduleId, key, label) },
                        )
                    }
                }
                testNotice?.let { notice ->
                    PrintCard { Text(notice.text, color = toneColor(notice.tone)) }
                }
            }
        }
    }

    editing?.let { state ->
        PrinterEditDialog(
            initial = state.printer,
            kinds = kinds,
            onSave = { printer ->
                change(DevicePrinters.withPrinter(config, printer))
                editing = null
            },
            onDismiss = { editing = null },
        )
    }

    removing?.let { printer ->
        ConfirmDialog(
            title = tr("Quitar impresora"),
            message = tr("Se quitará «{0}» de este equipo. Los destinos que la usaban pasarán a la impresora por defecto.", printer.name),
            confirmLabel = tr("Quitar"),
            onConfirm = {
                change(DevicePrinters.withoutPrinter(config, printer.id))
                removing = null
            },
            onDismiss = { removing = null },
        )
    }
}

// Impresora en edición: null es una nueva.
private class EditingPrinter(val printer: DevicePrinter?)

// ── Tarjetas ──

@Composable
private fun PrintersCard(
    config: DevicePrinterConfig,
    testing: Boolean,
    onAdd: () -> Unit,
    onEdit: (DevicePrinter) -> Unit,
    onRemove: (DevicePrinter) -> Unit,
    onDefault: (DevicePrinter) -> Unit,
    onTest: (DevicePrinter) -> Unit,
) {
    PrintCard {
        Text(tr("Impresoras"), fontWeight = FontWeight.Bold, color = AppTheme.colors.accentText)
        Muted(tr("Las impresoras se guardan en este equipo. Si un destino no tiene impresora propia, usa la de por defecto."))
        if (config.printers.isEmpty()) Muted(tr("Todavía no hay impresoras en este equipo."))
        config.printers.forEach { printer ->
            PrinterRow(printer, isDefault = printer.id == config.defaultPrinterId, testing, onEdit, onRemove, onDefault, onTest)
        }
        Button(onClick = onAdd, colors = accentButtonColors()) { Text(tr("Agregar impresora")) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PrinterRow(
    printer: DevicePrinter,
    isDefault: Boolean,
    testing: Boolean,
    onEdit: (DevicePrinter) -> Unit,
    onRemove: (DevicePrinter) -> Unit,
    onDefault: (DevicePrinter) -> Unit,
    onTest: (DevicePrinter) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().background(AppTheme.colors.surfaceAlt, MaterialTheme.shapes.small).padding(10.dp)) {
        Text(
            if (isDefault) tr("{0} (por defecto)", printer.name) else printer.name,
            fontWeight = FontWeight.SemiBold,
            color = AppTheme.colors.text,
        )
        Text(
            tr("{0} · {1} columnas · {2}", printer.addressLabel(), printer.columns, printer.codepage),
            color = AppTheme.colors.muted,
            style = MaterialTheme.typography.bodySmall,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { onTest(printer) }, enabled = !testing) { Text(tr("Probar")) }
            TextButton(onClick = { onEdit(printer) }) { Text(tr("Editar")) }
            if (!isDefault) TextButton(onClick = { onDefault(printer) }) { Text(tr("Usar por defecto")) }
            TextButton(onClick = { onRemove(printer) }) { Text(tr("Quitar"), color = AppTheme.colors.danger) }
        }
    }
}

@Composable
private fun TargetsCard(
    targets: UiPrintTargets,
    config: DevicePrinterConfig,
    testing: Boolean,
    onAssign: (String, String?) -> Unit,
    onTest: (String, String, String) -> Unit,
) {
    PrintCard {
        Text(tr("Destinos de impresión"), fontWeight = FontWeight.Bold, color = AppTheme.colors.accentText)
        Muted(tr("Elige la impresora de cada destino. «Por defecto» usa la impresora por defecto de este equipo."))
        if (targets.groups.all { it.targets.isEmpty() }) Muted(tr("Los módulos activos no tienen destinos de impresión."))
        val defaultName = config.printers.firstOrNull { it.id == config.defaultPrinterId }?.name
        targets.groups.filter { it.targets.isNotEmpty() }.forEach { group ->
            Text(group.moduleName, fontWeight = FontWeight.SemiBold, color = AppTheme.colors.text, modifier = Modifier.padding(top = 6.dp))
            group.targets.forEach { target ->
                val globalKey = DevicePrinters.globalKey(group.moduleId, target.key)
                val assigned = config.assignments[globalKey]?.let { id -> config.printers.firstOrNull { it.id == id } }
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(target.label, color = AppTheme.colors.text)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ChoiceMenu(
                            selectedText = assigned?.name ?: defaultText(defaultName),
                            options = listOf("" to defaultText(defaultName)) + config.printers.map { it.id to it.name },
                            onSelect = { id -> onAssign(globalKey, id.ifEmpty { null }) },
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(onClick = { onTest(group.moduleId, target.key, target.label) }, enabled = !testing) { Text(tr("Probar")) }
                    }
                }
            }
        }
    }
}

// Web y iOS: sin impresoras propias; se explica qué pasa en este equipo.
@Composable
private fun UnsupportedPrinting(onTest: () -> Unit, testing: Boolean) {
    PrintCard {
        Text(tr("Impresoras"), fontWeight = FontWeight.Bold, color = AppTheme.colors.accentText)
        if (supportsBrowserPrint) {
            Muted(tr("En el navegador se imprime con el diálogo de impresión del navegador: ahí eliges la impresora cada vez. No hace falta configurar nada aquí."))
            Button(onClick = onTest, enabled = !testing, colors = accentButtonColors()) { Text(tr("Probar impresión")) }
        } else {
            Muted(tr("Imprimir desde este equipo todavía no está disponible. Usa la versión de escritorio, Android o la web."))
        }
    }
}

// ── Diálogo de impresora ──

@Composable
private fun PrinterEditDialog(initial: DevicePrinter?, kinds: Set<String>, onSave: (DevicePrinter) -> Unit, onDismiss: () -> Unit) {
    val systemNames = remember { if (PrinterKinds.System in kinds) systemPrinters() else emptyList() }
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var kind by remember { mutableStateOf(initial?.kind ?: if (PrinterKinds.Network in kinds) PrinterKinds.Network else PrinterKinds.System) }
    var host by remember { mutableStateOf(initial?.host.orEmpty()) }
    var port by remember { mutableStateOf((initial?.port ?: 9100).toString()) }
    var systemName by remember { mutableStateOf(initial?.systemName.orEmpty()) }
    var columns by remember { mutableStateOf(initial?.columns ?: PrinterColumns.Default) }
    var codepage by remember { mutableStateOf(initial?.codepage ?: PrinterCodepages.Allowed.first()) }
    var drawer by remember { mutableStateOf(initial?.drawer ?: false) }
    var issue by remember { mutableStateOf<PrinterIssue?>(null) }
    val fieldColors = appFieldColors()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) tr("Agregar impresora") else tr("Editar impresora")) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(40) },
                    label = { Text(tr("Nombre")) },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (kinds.size > 1) {
                    ChoiceRow(tr("Conexión"), kind, listOf(PrinterKinds.Network to tr("Red (por IP)"), PrinterKinds.System to tr("Instalada en el sistema"))) { kind = it }
                }
                if (kind == PrinterKinds.Network) {
                    OutlinedTextField(
                        value = host,
                        onValueChange = { host = it.trim() },
                        label = { Text(tr("Dirección IP")) },
                        placeholder = { Text("192.168.1.50") },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = port,
                        onValueChange = { port = it.filter { c -> c in '0'..'9' }.take(5) },
                        label = { Text(tr("Puerto (9100 a 9109)")) },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    if (systemNames.isEmpty()) {
                        Text(tr("No hay impresoras instaladas en el sistema."), color = AppTheme.colors.muted)
                    } else {
                        Text(tr("Impresora del sistema"), color = AppTheme.colors.muted, style = MaterialTheme.typography.labelMedium)
                        ChoiceMenu(
                            selectedText = systemName.ifEmpty { tr("Elegir…") },
                            options = systemNames.map { it to it },
                            onSelect = { systemName = it },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                ChoiceRow(tr("Ancho del papel (columnas)"), columns.toString(), PrinterColumns.Allowed.map { it.toString() to it.toString() }) { columns = it.toInt() }
                ChoiceRow(tr("Página de códigos"), codepage, PrinterCodepages.Allowed.map { it to it }) { codepage = it }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().selectable(selected = drawer, role = Role.Checkbox, onClick = { drawer = !drawer }),
                ) {
                    Checkbox(checked = drawer, onCheckedChange = null)
                    Spacer(Modifier.width(8.dp))
                    Text(tr("Tiene cajón de dinero"))
                }
                issue?.let { Text(issueText(it), color = AppTheme.colors.danger) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val printer = DevicePrinter(
                    id = initial?.id ?: DevicePrinters.newPrinterId(),
                    name = name.trim(),
                    kind = kind,
                    host = host.takeIf { kind == PrinterKinds.Network },
                    port = port.toIntOrNull() ?: 0,
                    systemName = systemName.takeIf { kind == PrinterKinds.System && it.isNotBlank() },
                    columns = columns,
                    codepage = codepage,
                    drawer = drawer,
                )
                val found = DevicePrinters.validate(printer, kinds)
                if (found == null) onSave(printer) else issue = found
            }) { Text(tr("Guardar")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancelar")) } },
    )
}

// ── Piezas ──

@Composable
private fun PrintCard(content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surface, contentColor = AppTheme.colors.text),
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(
            modifier = Modifier.padding(if (AdaptiveLayout.roomy) 14.dp else 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}

@Composable
private fun Muted(text: String) {
    Text(text, color = AppTheme.colors.muted)
}

// Botón que abre un menú de opciones (valor, texto); el valor vacío se admite.
@Composable
private fun ChoiceMenu(selectedText: String, options: List<Pair<String, String>>, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            Text(selectedText, color = AppTheme.colors.text, modifier = Modifier.weight(1f), maxLines = 1)
            Text("v", color = AppTheme.colors.muted)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (value, text) ->
                DropdownMenuItem(text = { Text(text) }, onClick = { onSelect(value); open = false })
            }
        }
    }
}

// Opciones en una fila con botones de radio (se parten en varias líneas si no caben).
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChoiceRow(label: String, selected: String, options: List<Pair<String, String>>, onSelect: (String) -> Unit) {
    Column {
        Text(label, color = AppTheme.colors.muted, style = MaterialTheme.typography.labelMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            options.forEach { (value, text) ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.selectable(selected = value == selected, role = Role.RadioButton, onClick = { onSelect(value) }),
                ) {
                    RadioButton(selected = value == selected, onClick = null)
                    Spacer(Modifier.width(6.dp))
                    Text(text, color = AppTheme.colors.text)
                }
            }
        }
    }
}

// ── Ayudas ──

private fun defaultText(defaultName: String?): String =
    if (defaultName == null) tr("Ninguna (sin impresora por defecto)") else tr("Por defecto ({0})", defaultName)

private fun issueText(issue: PrinterIssue): String = when (issue) {
    PrinterIssue.NameEmpty -> tr("Escribe un nombre de hasta 40 caracteres.")
    PrinterIssue.HostNotAllowed -> tr("Usa una dirección IPv4 privada (10.x, 172.16 a 172.31.x o 192.168.x) y un puerto de 9100 a 9109.")
    PrinterIssue.SystemNameEmpty -> tr("Elige una impresora del sistema.")
    PrinterIssue.KindUnsupported -> tr("Este equipo no admite ese tipo de impresora.")
    PrinterIssue.ColumnsInvalid, PrinterIssue.CodepageInvalid -> tr("Revisa el ancho del papel y la página de códigos.")
}

@Composable
private fun toneColor(tone: String): Color {
    val colors = AppTheme.colors
    return when (tone) {
        UiTone.Success -> colors.success
        UiTone.Warning -> colors.warning
        UiTone.Danger -> colors.danger
        else -> colors.text
    }
}

// Ticket de prueba armado en la app: genérico, sin datos de ningún módulo. Lleva letras con acento para ver la página de códigos.
private fun testDocument(label: String): TicketDocument = TicketDocument(
    lines = listOf(
        TicketText(tr("Prueba de impresión"), align = TicketAlign.Center, bold = true, size = TicketSize.Double),
        TicketText(label, align = TicketAlign.Center),
        TicketSeparator(),
        TicketColumns(tr("Ancho"), "1234567890"),
        TicketText("áéíóú ñ Ñ ¿? ¡! € °"),
        TicketSeparator(),
        TicketText(tr("Si lees esto, la impresora funciona."), align = TicketAlign.Center),
        TicketFeed(2),
    ),
)
