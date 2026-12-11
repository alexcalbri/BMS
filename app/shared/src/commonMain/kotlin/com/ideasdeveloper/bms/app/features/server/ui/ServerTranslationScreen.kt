package com.ideasdeveloper.bms.app.features.server.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.ideasdeveloper.bms.TranslationCompanyUsage
import com.ideasdeveloper.bms.TranslationIds
import com.ideasdeveloper.bms.TranslationKeyRequest
import com.ideasdeveloper.bms.TranslationServerSettingsRequest
import com.ideasdeveloper.bms.TranslationServerSettingsResponse
import com.ideasdeveloper.bms.TranslationUsageResponse
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.layout.AdaptiveLayout
import com.ideasdeveloper.bms.app.core.layout.ContentWidth
import com.ideasdeveloper.bms.app.core.layout.contentWidth
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.core.theme.accentButtonColors
import com.ideasdeveloper.bms.app.core.theme.appFieldColors
import com.ideasdeveloper.bms.app.features.auth.data.LoginResponse
import com.ideasdeveloper.bms.app.features.company.data.CompanyApi
import com.ideasdeveloper.bms.app.features.company.data.CompanyException
import com.ideasdeveloper.bms.app.features.server.data.removeTranslationKey
import com.ideasdeveloper.bms.app.features.server.data.setTranslationKey
import com.ideasdeveloper.bms.app.features.server.data.testTranslation
import com.ideasdeveloper.bms.app.features.server.data.translationSettings
import com.ideasdeveloper.bms.app.features.server.data.translationUsage
import com.ideasdeveloper.bms.app.features.server.data.updateTranslationCompany
import com.ideasdeveloper.bms.app.features.server.data.updateTranslationSettings
import com.ideasdeveloper.bms.app.features.shell.ui.AuthenticatedScreen
import com.ideasdeveloper.bms.app.features.shell.ui.AuthenticatedTopBar
import com.ideasdeveloper.bms.app.features.shell.ui.ClosableView
import com.ideasdeveloper.bms.app.features.shell.ui.ConfirmDialog
import com.ideasdeveloper.bms.app.features.viewas.viewAsReadOnly
import kotlinx.coroutines.launch

// Traductor del servidor: pantalla y su seccion (clave del proveedor, topes, consumo y cuotas por empresa).

// ── Pantalla ──

@Composable
// Traductor del servidor (permiso server.translation.manage): clave, presupuesto mensual, cuota y consumo por empresa.
fun ServerTranslationScreen(
    serverUrl: String?,
    session: LoginResponse?,
    onSettings: () -> Unit,
    onLogout: () -> Unit,
    onReturnToDashboard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = AppTheme.colors
    AuthenticatedScreen(
        modifier = modifier.background(colors.screenBrush),
        topBar = {
            AuthenticatedTopBar(
                title = tr("Traductor del servidor"),
                subtitle = tr("Clave del traductor, presupuesto mensual y cuota de cada empresa"),
                primaryColor = colors.accent,
                onReturnToDashboard = onReturnToDashboard,
                onSettings = onSettings,
                onLogout = onLogout,
            )
        },
    ) {
        ClosableView(
            onClose = onReturnToDashboard,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(bottom = 16.dp)
                .contentWidth(ContentWidth.Max, 0.92f),
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                shape = MaterialTheme.shapes.medium,
                color = colors.surface,
            ) {
                Column(
                    modifier = Modifier.padding(AdaptiveLayout.screenPadding - 2.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ServerTranslationSection(
                        serverUrl = serverUrl,
                        accessToken = session?.accessToken,
                        primaryColor = colors.accent,
                        readOnly = viewAsReadOnly(session),
                    )
                }
            }
        }
    }
}

// ── Seccion ──

// Traductor del servidor (TRADUCCION_FASES_FINALES.md F-A, permiso server.translation.manage): clave del proveedor, presupuesto
// mensual, reparto por empresa y consumo del mes.

// Modelo de Claude por defecto (el mismo que usa el servidor).
private const val DefaultClaudeModel = "claude-haiku-5-5"

// Meses anteriores al actual que se pueden consultar.
private const val UsageMonthsBack = 12

// Desde este porcentaje de la cuota el consumo se marca como aviso.
private const val WarnPercent = 80

// Modos de reparto que devuelve el servidor.
private const val ModeShare = "share"
private const val ModeAdjusted = "adjusted"
private const val ModeOwn = "own"

private suspend inline fun <T> CompanyApi.use(block: (CompanyApi) -> T): T = try {
    block(this)
} finally {
    close()
}

// Texto claro de cada estado que devuelve el servidor; un estado desconocido se muestra tal cual.
private fun statusText(status: String): String = when (status) {
    "Ready" -> tr("Lista para traducir.")
    "NotConfigured" -> tr("Sin configurar: falta la clave del proveedor.")
    "Paused" -> tr("En pausa: el proveedor rechazó las últimas peticiones (por ejemplo, por falta de saldo). Se reintentará más tarde.")
    "CompanyCapReached" -> tr("Una empresa agotó su cuota mensual de caracteres.")
    "ServerCapReached" -> tr("El servidor agotó su presupuesto mensual de caracteres.")
    "KeyUnreadable" -> tr("La clave guardada no se puede leer. Pon una nueva.")
    else -> status
}

private fun providerLabel(provider: String): String = if (provider == TranslationIds.Claude) tr("Claude (Anthropic)") else tr("Google")

private fun modeLabel(mode: String): String = when (mode) {
    ModeAdjusted -> tr("Ajustada")
    ModeOwn -> tr("Clave propia")
    else -> tr("Parte igual")
}

// Cifras con espacio de millares (500 000), sin depender del idioma de la plataforma.
private fun grouped(value: Long): String {
    val digits = value.toString().removePrefix("-")
    val body = digits.reversed().chunked(3).joinToString(" ").reversed()
    return if (value < 0) "-$body" else body
}

// Porcentaje usado de la cuota (0 si no hay cuota); una cuota 0 agotada cuenta como 100.
private fun usedPercent(row: TranslationCompanyUsage, quota: Long): Int = when {
    quota > 0L -> (row.usedChars * 100L / quota).coerceIn(0L, 100L).toInt()
    row.exhausted -> 100
    else -> 0
}

// Mes anterior a «YYYY-MM»; nulo si el texto no tiene ese formato.
private fun previousMonth(month: String): String? {
    val year = month.substringBefore('-').toIntOrNull() ?: return null
    val number = month.substringAfter('-', "").toIntOrNull() ?: return null
    if (number !in 1..12) return null
    val (newYear, newNumber) = if (number == 1) year - 1 to 12 else year to number - 1
    return "$newYear-${newNumber.toString().padStart(2, '0')}"
}

// El mes actual y los 12 anteriores, del mas nuevo al mas viejo.
private fun monthOptions(current: String): List<String> = buildList {
    var month: String? = current
    while (month != null && size <= UsageMonthsBack) {
        add(month)
        month = previousMonth(month)
    }
}

/**
 * Cuota que recibirian las empresas a parte igual si [code] pasa a [newQuota] (null = vuelve a parte igual); misma regla que
 * TranslationQuota.split del servidor, con las cuotas ajustadas tal como estan guardadas (adjustedChars): si la suma de ajustadas
 * cabe en el presupuesto, cada empresa a parte igual recibe floor((presupuesto - suma) / n); si lo pasa, las de parte igual quedan en 0.
 * Nulo si no hay empresas a parte igual o si falta la cuota guardada de alguna ajustada (no seria exacta).
 */
internal fun sharePreview(companies: List<TranslationCompanyUsage>, budget: Long, code: String, newQuota: Long?): Long? {
    val others = companies.filter { it.mode != ModeOwn && it.code != code }
    val stored = others.filter { it.mode == ModeAdjusted }.map { it.adjustedChars ?: return null }
    val adjusted = stored.sum() + (newQuota ?: 0L)
    val shareCount = others.count { it.mode == ModeShare } + (if (newQuota == null) 1 else 0)
    if (shareCount == 0) return null
    return if (adjusted <= budget) (budget - adjusted) / shareCount else 0L
}

/**
 * Contenido del traductor del servidor: estado, proveedor, clave (nunca se muestra), presupuesto mensual y consumo por empresa.
 * [readOnly] es la observacion de «ver como» (solo lectura). Va dentro de [ServerTranslationScreen].
 */
@Composable
fun ServerTranslationSection(
    serverUrl: String?,
    accessToken: String?,
    primaryColor: Color,
    readOnly: Boolean = false,
) {
    val colors = AppTheme.colors
    val scope = rememberCoroutineScope()
    var settings by remember { mutableStateOf<TranslationServerSettingsResponse?>(null) }
    var usage by remember { mutableStateOf<TranslationUsageResponse?>(null) }
    // Mes elegido (null = el actual), el actual segun el servidor y un contador para volver a pedir el consumo.
    var month by remember { mutableStateOf<String?>(null) }
    var currentMonth by remember { mutableStateOf<String?>(null) }
    var usageReload by remember { mutableStateOf(0) }
    var monthMenuOpen by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    // Resultado de la ultima prueba de conexion: si salio bien y el mensaje.
    var testResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    var provider by remember { mutableStateOf(TranslationIds.Google) }
    var model by remember { mutableStateOf(DefaultClaudeModel) }
    var monthlyInput by remember { mutableStateOf("") }
    var ownDailyInput by remember { mutableStateOf("") }
    // La clave solo vive aqui mientras se escribe (remember normal, nunca rememberSaveable) y se vacia al enviarla.
    var keyInput by remember { mutableStateOf("") }
    var disclosureAccepted by remember { mutableStateOf(false) }
    var confirmingKeyRemoval by remember { mutableStateOf(false) }
    // Empresa cuya cuota se esta cambiando en el dialogo.
    var editing by remember { mutableStateOf<TranslationCompanyUsage?>(null) }

    val locked = busy || readOnly

    fun show(loaded: TranslationServerSettingsResponse) {
        settings = loaded
        provider = loaded.provider
        model = loaded.model.ifBlank { DefaultClaudeModel }
        monthlyInput = loaded.monthlyChars.toString()
        ownDailyInput = loaded.ownDailyChars.toString()
    }

    // Ajustes: un administrador sin alcance sobre todas las empresas recibe 403; se muestra el mensaje y queda el consumo.
    LaunchedEffect(serverUrl, accessToken) {
        val url = serverUrl ?: return@LaunchedEffect
        val token = accessToken ?: return@LaunchedEffect
        loading = true
        try {
            show(CompanyApi(url).use { api -> api.translationSettings(token) })
            error = null
        } catch (exception: CompanyException) {
            error = exception.message
        } finally {
            loading = false
        }
    }

    // Consumo: se vuelve a pedir solo al cambiar de mes o tras guardar el presupuesto.
    LaunchedEffect(serverUrl, accessToken, month, usageReload) {
        val url = serverUrl ?: return@LaunchedEffect
        val token = accessToken ?: return@LaunchedEffect
        try {
            val loaded = CompanyApi(url).use { api -> api.translationUsage(token, month) }
            usage = loaded
            if (month == null) currentMonth = loaded.month
        } catch (exception: CompanyException) {
            if (error == null) error = exception.message
        }
    }

    // Ejecuta un cambio en el servidor y muestra los ajustes que devuelve; ignora la peticion si ya hay otra en curso.
    fun change(success: String, reloadUsage: Boolean = false, action: suspend (CompanyApi, String) -> TranslationServerSettingsResponse) {
        if (busy || readOnly) return
        val url = serverUrl ?: return
        val token = accessToken ?: return
        busy = true
        error = null
        message = null
        testResult = null
        scope.launch {
            try {
                show(CompanyApi(url).use { api -> action(api, token) })
                message = success
                if (reloadUsage) usageReload++
            } catch (exception: CompanyException) {
                error = exception.message
            } finally {
                busy = false
            }
        }
    }

    fun saveSettings() {
        val monthly = monthlyInput.trim().toLongOrNull()
        val ownDaily = ownDailyInput.trim().toLongOrNull()
        if (monthly == null || monthly < 0 || ownDaily == null || ownDaily < 0) {
            error = tr("Escribe cantidades válidas de caracteres.")
            message = null
            return
        }
        val request = TranslationServerSettingsRequest(
            provider = provider,
            model = if (provider == TranslationIds.Claude) model.trim() else null,
            monthlyChars = monthly,
            ownDailyChars = ownDaily,
        )
        change(tr("Ajustes guardados."), reloadUsage = true) { api, token -> api.updateTranslationSettings(token, request) }
    }

    // Fija (o quita, con null) la cuota de una empresa; el servidor responde con el consumo del mes actual.
    fun saveQuota(code: String, monthlyChars: Long?) {
        if (busy || readOnly) return
        val url = serverUrl ?: return
        val token = accessToken ?: return
        busy = true
        error = null
        message = null
        testResult = null
        scope.launch {
            try {
                val saved = CompanyApi(url).use { api -> api.updateTranslationCompany(token, code, monthlyChars) }
                editing = null
                if (month == null) usage = saved else usageReload++
                message = tr("Cuota guardada.")
            } catch (exception: CompanyException) {
                // Un 409 (suma de cuotas por encima del presupuesto) llega con el mensaje del servidor; el dialogo sigue abierto.
                error = exception.message
            } finally {
                busy = false
            }
        }
    }

    if (confirmingKeyRemoval) {
        ConfirmDialog(
            title = tr("Quitar la clave del traductor"),
            message = tr("Las empresas dejarán de poder traducir con el servidor hasta que pongas otra clave."),
            confirmLabel = tr("Quitar clave"),
            onConfirm = {
                confirmingKeyRemoval = false
                change(tr("Clave quitada.")) { api, token -> api.removeTranslationKey(token) }
            },
            onDismiss = { confirmingKeyRemoval = false },
        )
    }

    editing?.let { target ->
        TranslationQuotaDialog(
            company = target,
            report = usage,
            enabled = !locked,
            error = error,
            onSave = { quota -> saveQuota(target.code, quota) },
            onDismiss = { editing = null },
        )
    }

    Text(tr("Traductor del servidor"), style = MaterialTheme.typography.titleLarge, color = colors.accentText)
    Text(
        tr("Traduce el texto libre de los registros de las empresas con una clave del servidor (Google o Claude)."),
        color = colors.muted,
    )
    if (loading) Text(tr("Cargando..."), color = colors.muted)
    if (readOnly) Text(tr("Estás viendo la app como otra persona: solo lectura."), color = colors.warning)
    error?.let { Text(it, color = colors.danger) }
    message?.let { Text(it, color = colors.success) }

    val current = settings
    if (current != null) {
        if (!current.secretsAvailable) {
            Text(
                tr("El servidor no puede guardar claves de forma segura porque falta su clave maestra (BMS_MASTER_KEY). Configúrala y reinicia el servidor."),
                color = colors.warning,
            )
        }
        Text(tr("Estado: {0}", statusText(current.status)), color = colors.text)

        Text(tr("Proveedor"), style = MaterialTheme.typography.titleSmall, color = colors.accentText)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(TranslationIds.Google, TranslationIds.Claude).forEach { option ->
                if (provider == option) {
                    Button(onClick = { provider = option }, enabled = !locked, colors = accentButtonColors()) { Text(providerLabel(option)) }
                } else {
                    OutlinedButton(onClick = { provider = option }, enabled = !locked) { Text(providerLabel(option), color = colors.text) }
                }
            }
        }
        if (provider == TranslationIds.Claude) {
            OutlinedTextField(
                value = model,
                onValueChange = { model = it.take(100) },
                label = { Text(tr("Modelo de Claude")) },
                singleLine = true,
                enabled = !locked,
                colors = appFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Text(tr("Clave del proveedor"), style = MaterialTheme.typography.titleSmall, color = colors.accentText)
        Text(
            tr("Se guarda cifrada y no se vuelve a mostrar."),
            style = MaterialTheme.typography.bodySmall,
            color = colors.muted,
        )
        Text(
            if (current.keySet) tr("Configurada ({0})", current.keyHint?.takeIf { it.isNotBlank() } ?: "…") else tr("Sin configurar"),
            color = colors.text,
        )
        OutlinedTextField(
            value = keyInput,
            onValueChange = { keyInput = it },
            label = { Text(if (current.keySet) tr("Nueva clave (reemplaza la actual)") else tr("Clave del proveedor")) },
            singleLine = true,
            enabled = !locked && current.secretsAvailable,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            colors = appFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        // La primera clave exige aceptar el aviso: el servidor responde DISCLOSURE_REQUIRED si no llega aceptado.
        if (!current.keySet) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Checkbox(
                    checked = disclosureAccepted,
                    onCheckedChange = { disclosureAccepted = it },
                    enabled = !locked,
                    colors = CheckboxDefaults.colors(checkedColor = colors.accent, uncheckedColor = colors.muted, checkmarkColor = colors.onAccent),
                )
                Text(
                    tr("El texto libre de los registros se envía al proveedor con los datos identificativos tapados. Acepto este aviso y confirmo que está cubierto por los términos de uso."),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.text,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
            if (current.keySet) {
                Button(
                    onClick = { confirmingKeyRemoval = true },
                    enabled = !locked,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.surfaceAlt, contentColor = colors.danger),
                ) { Text(tr("Quitar clave")) }
                OutlinedButton(
                    onClick = {
                        if (busy || readOnly) return@OutlinedButton
                        val url = serverUrl ?: return@OutlinedButton
                        val token = accessToken ?: return@OutlinedButton
                        busy = true
                        error = null
                        message = null
                        testResult = null
                        scope.launch {
                            try {
                                val reply = CompanyApi(url).use { api -> api.testTranslation(token) }
                                testResult = reply.ok to reply.message
                            } catch (exception: CompanyException) {
                                error = exception.message
                            } finally {
                                busy = false
                            }
                        }
                    },
                    enabled = !locked,
                ) { Text(tr("Probar conexión"), color = colors.text) }
            }
            Button(
                onClick = {
                    // La clave se envia una vez y se borra del estado de la pantalla.
                    val request = TranslationKeyRequest(provider, keyInput.trim(), acceptDisclosure = current.keySet || disclosureAccepted)
                    keyInput = ""
                    change(tr("Clave guardada.")) { api, token -> api.setTranslationKey(token, request) }
                },
                enabled = !locked && current.secretsAvailable && keyInput.isNotBlank() && (current.keySet || disclosureAccepted),
                colors = accentButtonColors(),
            ) { Text(tr("Guardar clave")) }
        }
        testResult?.let { (ok, text) -> Text(text, color = if (ok) colors.success else colors.danger) }

        Text(tr("Presupuesto"), style = MaterialTheme.typography.titleSmall, color = colors.accentText)
        OutlinedTextField(
            value = monthlyInput,
            onValueChange = { monthlyInput = it.filter { char -> char.isDigit() }.take(12) },
            label = { Text(tr("Presupuesto mensual del servidor (caracteres)")) },
            supportingText = {
                Text(tr("500 000 al mes es el nivel gratuito de Google. Se reparte a partes iguales entre las empresas que usan la clave del servidor."))
            },
            singleLine = true,
            enabled = !locked,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            colors = appFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = ownDailyInput,
            onValueChange = { ownDailyInput = it.filter { char -> char.isDigit() }.take(12) },
            label = { Text(tr("Tope diario de una empresa con clave propia")) },
            singleLine = true,
            enabled = !locked,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            colors = appFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Button(onClick = ::saveSettings, enabled = !locked, colors = accentButtonColors()) { Text(tr("Guardar ajustes")) }
        }
    }

    // El consumo se ve aunque los ajustes den 403.
    Text(tr("Consumo del mes"), style = MaterialTheme.typography.titleSmall, color = colors.accentText)
    val shownMonth = month ?: currentMonth
    if (shownMonth != null) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr("Mes"), color = colors.text)
            OutlinedButton(onClick = { monthMenuOpen = true }) { Text(shownMonth, color = colors.text) }
            DropdownMenu(expanded = monthMenuOpen, onDismissRequest = { monthMenuOpen = false }) {
                monthOptions(currentMonth ?: shownMonth).forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option) },
                        onClick = {
                            monthMenuOpen = false
                            // El mes actual se pide sin parametro (null) para que lo fije el servidor.
                            month = if (option == currentMonth) null else option
                        },
                    )
                }
            }
        }
    }
    val report = usage
    if (report == null) {
        Text(tr("Cargando..."), color = colors.muted)
    } else {
        // Un mes pasado no trae presupuesto: solo el total usado, sin barra.
        val budget = report.monthlyChars
        if (budget == null) {
            Text(tr("Total usado del servidor: {0} caracteres", grouped(report.serverUsed)), color = colors.text)
        } else {
            Text(tr("Total del servidor: {0} de {1} caracteres", grouped(report.serverUsed), grouped(budget)), color = colors.text)
            val serverPercent = if (budget > 0L) (report.serverUsed * 100L / budget).coerceIn(0L, 100L).toInt() else 0
            UsageBar(percent = serverPercent, normalColor = primaryColor)
        }
        // Las cuotas se cambian solo en el mes actual y con todas las empresas a la vista.
        val quotasShown = !report.past && budget != null
        if (quotasShown && !report.canManageQuotas) {
            Text(
                tr("Solo un administrador con acceso a todas las empresas puede cambiar cuotas."),
                style = MaterialTheme.typography.bodySmall,
                color = colors.muted,
            )
        }
        if (report.companies.isEmpty()) {
            Text(tr("No hay empresas en tu alcance."), color = colors.muted)
        } else {
            val rows = remember(report) { report.companies.sortedBy { it.name.lowercase() } }
            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(rows, key = { it.code }) { row ->
                    TranslationCompanyRow(
                        row = row,
                        primaryColor = primaryColor,
                        showQuota = quotasShown,
                        // Cambiar la cuota solo tiene sentido en el mes actual, con permiso y fuera de «Ver como».
                        showEdit = quotasShown && report.canManageQuotas,
                        canEdit = !locked && month == null,
                        onEdit = {
                            error = null
                            message = null
                            editing = row
                        },
                    )
                }
            }
        }
    }
}

// Barra de consumo: color de aviso desde el 80 % y de peligro al llegar al 100 %.
@Composable
private fun UsageBar(percent: Int, normalColor: Color) {
    val colors = AppTheme.colors
    val barColor = when {
        percent >= 100 -> colors.danger
        percent >= WarnPercent -> colors.warning
        else -> normalColor
    }
    LinearProgressIndicator(
        progress = { percent / 100f },
        color = barColor,
        trackColor = colors.surfaceAlt,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
// Una empresa: modo de reparto, cuota, consumo del mes y el boton para cambiar su cuota.
// [showQuota] es false en un mes pasado: solo consumo, sin modo, cuota ni barra. [showEdit] oculta el boton sin permiso.
private fun TranslationCompanyRow(
    row: TranslationCompanyUsage,
    primaryColor: Color,
    showQuota: Boolean,
    showEdit: Boolean,
    canEdit: Boolean,
    onEdit: () -> Unit,
) {
    val colors = AppTheme.colors
    val mode = row.mode
    val quota = row.quotaChars
    val percent = usedPercent(row, quota ?: 0L)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surfaceAlt, MaterialTheme.shapes.small)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("${row.name.ifBlank { row.code }} (${row.code})", style = MaterialTheme.typography.titleSmall, color = colors.accentText)
        if (!showQuota || mode == null || quota == null) {
            Text(
                tr("Usado: {0}", grouped(row.usedChars)) + " · " + tr("Peticiones: {0}", grouped(row.requests)),
                style = MaterialTheme.typography.bodySmall,
                color = colors.text,
            )
        } else if (mode == ModeOwn) {
            Text(modeLabel(mode) + " · " + tr("No usa el presupuesto del servidor."), style = MaterialTheme.typography.bodySmall, color = colors.muted)
        } else {
            Text(
                modeLabel(mode) + " · " + tr("Cuota: {0}", grouped(quota)) + " · " + tr("Usado: {0}", grouped(row.usedChars)) +
                    " (" + tr("{0} %", percent) + ")",
                style = MaterialTheme.typography.bodySmall,
                color = colors.text,
            )
            UsageBar(percent = percent, normalColor = primaryColor)
            if (row.exhausted) {
                Text(tr("Cuota agotada: sus textos esperan al mes que viene."), style = MaterialTheme.typography.bodySmall, color = colors.danger)
            } else if (percent >= WarnPercent) {
                Text(tr("Pasó del 80 % de su cuota."), style = MaterialTheme.typography.bodySmall, color = colors.warning)
            }
            if (showEdit) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    OutlinedButton(onClick = onEdit, enabled = canEdit) { Text(tr("Cambiar cuota"), color = colors.text) }
                }
            }
        }
    }
}

// Dialogo para fijar la cuota mensual de una empresa o volver a parte igual, con la cuota que quedaria a las demas.
@Composable
private fun TranslationQuotaDialog(
    company: TranslationCompanyUsage,
    report: TranslationUsageResponse?,
    enabled: Boolean,
    error: String?,
    onSave: (Long?) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = AppTheme.colors
    val budget = report?.monthlyChars ?: 0L
    // Se parte de la cuota ajustada tal como esta guardada (la que suma el servidor), no de la ya escalada.
    var input by remember(company.code) { mutableStateOf(company.adjustedChars?.toString() ?: "") }
    var invalid by remember(company.code) { mutableStateOf(false) }
    val typed = input.trim().toLongOrNull()
    val preview = if (report != null && typed != null && typed in 0..budget) sharePreview(report.companies, budget, company.code, typed) else null

    AlertDialog(
        onDismissRequest = { if (enabled) onDismiss() },
        title = { Text(tr("Cuota de {0}", company.name.ifBlank { company.code })) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        input = it.filter { char -> char.isDigit() }.take(12)
                        invalid = false
                    },
                    label = { Text(tr("Caracteres al mes")) },
                    singleLine = true,
                    enabled = enabled,
                    isError = invalid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = appFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (invalid) Text(tr("Escribe una cuota entre 0 y {0}.", grouped(budget)), color = colors.danger)
                preview?.let { Text(tr("Las demás empresas quedarán con {0} cada una.", grouped(it)), color = colors.text) }
                // Antes de volver a parte igual se ve cuanto recibiria cada empresa.
                if (company.mode == ModeAdjusted && report != null) {
                    sharePreview(report.companies, budget, company.code, null)?.let {
                        Text(tr("Si vuelve a parte igual, cada empresa a parte igual quedaría con {0}.", grouped(it)), color = colors.muted)
                    }
                }
                error?.let { Text(it, color = colors.danger) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = enabled,
                onClick = {
                    val value = input.trim().toLongOrNull()
                    if (value == null || value !in 0..budget) invalid = true else onSave(value)
                },
            ) { Text(tr("Guardar cuota")) }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (company.mode == ModeAdjusted) {
                    TextButton(enabled = enabled, onClick = { onSave(null) }) { Text(tr("Volver a parte igual")) }
                }
                TextButton(enabled = enabled, onClick = onDismiss) { Text(tr("Cancelar")) }
            }
        },
    )
}
