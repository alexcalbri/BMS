package com.ideasdeveloper.bms.app.features.server.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.core.theme.accentButtonColors
import com.ideasdeveloper.bms.app.features.company.data.CompanyApi
import com.ideasdeveloper.bms.app.features.company.data.CompanyException
import com.ideasdeveloper.bms.app.features.server.data.ServerMailResponse
import com.ideasdeveloper.bms.app.features.server.data.ServerMailStatus
import com.ideasdeveloper.bms.app.features.server.data.sendServerMailTest
import com.ideasdeveloper.bms.app.features.server.data.serverMail
import com.ideasdeveloper.bms.app.features.shell.ui.CollapsibleSection
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Tarjeta «Correo del servidor»: nivel en uso, remitente, comprobaciones de bms-mail y correo de prueba. El servidor es quien autoriza; la app solo la oculta.

// El servidor deja pasar una prueba por persona cada 60 s.
private const val TestIntervalSeconds = 60

// Codigo con el que el servidor rechaza una prueba pedida antes de tiempo (429).
private const val TooSoonCode = "MAIL_TEST_TOO_SOON"

// ── Tarjeta ──

/** Seccion plegable del correo del servidor; solo para quien tiene el permiso de ajustes del servidor. */
@Composable
fun ServerMailCard(serverUrl: String?, accessToken: String?, primaryColor: Color) {
    CollapsibleSection(
        tr("Correo del servidor"),
        primaryColor,
        subtitle = tr("Desde dónde salen los correos y si está bien configurado"),
    ) {
        ServerMailContent(serverUrl, accessToken)
    }
}

@Composable
private fun ServerMailContent(serverUrl: String?, accessToken: String?) {
    val colors = AppTheme.colors
    val scope = rememberCoroutineScope()
    var mail by remember { mutableStateOf<ServerMailResponse?>(null) }
    var loading by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    var resultOk by remember { mutableStateOf(false) }
    // Segundos que faltan para poder pedir otra prueba; 0 = ya se puede.
    var cooldown by remember { mutableStateOf(0) }

    LaunchedEffect(serverUrl, accessToken) {
        val url = serverUrl ?: return@LaunchedEffect
        val token = accessToken ?: return@LaunchedEffect
        loading = true
        try {
            val api = CompanyApi(url)
            try {
                mail = api.serverMail(token)
            } finally {
                api.close()
            }
            error = null
        } catch (exception: CompanyException) {
            error = exception.message
        } finally {
            loading = false
        }
    }

    // Cuenta atras del limite de una prueba por minuto.
    LaunchedEffect(cooldown > 0) {
        while (cooldown > 0) {
            delay(1000)
            cooldown -= 1
        }
    }

    val current = mail
    if (current == null) {
        if (loading) Text(tr("Cargando..."), color = colors.muted)
    } else {
        Text(modeText(current.mode), color = colors.text, fontWeight = FontWeight.SemiBold)
        if (current.from.isNotBlank()) Text(tr("Remitente: {0}", current.from), color = colors.text)
        current.status?.let { StatusChecks(it) }
        Text(
            tr("Los registros DNS que debes publicar se obtienen con «bms-mail dns» en el servidor."),
            color = colors.muted,
        )
        if (current.mode != "none") {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Button(
                    enabled = !sending && cooldown == 0 && serverUrl != null && accessToken != null,
                    onClick = {
                        val url = serverUrl ?: return@Button
                        val token = accessToken ?: return@Button
                        sending = true
                        error = null
                        result = null
                        scope.launch {
                            try {
                                val api = CompanyApi(url)
                                try {
                                    val response = api.sendServerMailTest(token)
                                    result = response.message
                                    resultOk = response.ok
                                } finally {
                                    api.close()
                                }
                                cooldown = TestIntervalSeconds
                            } catch (exception: CompanyException) {
                                if (exception.code == TooSoonCode) {
                                    error = tr("Espera unos segundos antes de enviar otra prueba.")
                                    cooldown = TestIntervalSeconds
                                } else {
                                    error = exception.message
                                }
                            } finally {
                                sending = false
                            }
                        }
                    },
                    colors = accentButtonColors(),
                ) {
                    Text(
                        when {
                            sending -> tr("Enviando...")
                            cooldown > 0 -> tr("Espera {0} s", cooldown)
                            else -> tr("Enviar correo de prueba")
                        },
                    )
                }
            }
            Text(tr("La prueba se envía al correo de tu cuenta."), color = colors.muted)
        }
    }
    error?.let { Text(it, color = colors.danger) }
    result?.let { Text(it, color = if (resultOk) colors.success else colors.danger) }
}

// ── Comprobaciones ──

// Cada comprobacion lleva su palabra (OK, Falta, Aviso), no solo color.
@Composable
private fun StatusChecks(status: ServerMailStatus) {
    val colors = AppTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        CheckRow("SPF", status.spf)
        CheckRow("DKIM", status.dkim)
        CheckRow("DMARC", status.dmarc)
        CheckRow(tr("Registro inverso (PTR)"), status.ptr)
        CheckRow(tr("Puerto 25"), status.port25)
        Text(
            tr("Cola: {0} · rebotados en 24 h: {1}", status.queue, status.bounced24h),
            color = colors.text,
        )
    }
}

@Composable
private fun CheckRow(label: String, state: String) {
    val colors = AppTheme.colors
    val (text, color) = when (state) {
        "ok" -> tr("OK") to colors.success
        "missing" -> tr("Falta") to colors.danger
        "warn" -> tr("Aviso") to colors.warning
        else -> tr("Sin comprobar") to colors.muted
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = colors.text)
        Text(text, color = color, fontWeight = FontWeight.SemiBold)
    }
}

private fun modeText(mode: String): String = when (mode) {
    "external" -> tr("Se usa un proveedor externo (SMTP).")
    "local" -> tr("Se usa el correo propio del servidor.")
    else -> tr("No hay correo configurado")
}
