package com.ideasdeveloper.bms.app.features.viewas.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ideasdeveloper.bms.ViewAsIds
import com.ideasdeveloper.bms.ViewAsTarget
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.core.theme.appFieldColors
import com.ideasdeveloper.bms.app.features.auth.data.LoginResponse
import com.ideasdeveloper.bms.app.features.auth.data.canAccessCompany
import com.ideasdeveloper.bms.app.features.company.data.CompanyApi
import com.ideasdeveloper.bms.app.features.company.data.CompanyException
import com.ideasdeveloper.bms.app.features.viewas.ViewAsEntryKind
import com.ideasdeveloper.bms.app.features.viewas.data.ViewAsApi
import com.ideasdeveloper.bms.app.features.viewas.data.ViewAsException
import com.ideasdeveloper.bms.app.features.viewas.data.ViewAsFlow
import com.ideasdeveloper.bms.app.features.viewas.data.use
import com.ideasdeveloper.bms.app.features.viewas.filterViewAsTargets
import com.ideasdeveloper.bms.app.features.viewas.viewAsEntryKind
import kotlinx.coroutines.launch

// Una fila de la lista del selector: nombre, detalle y lo que hace al elegirla.
private class PickRow(val key: String, val title: String, val caption: String?)

/**
 * Selector de «Ver como otro usuario»: buscador y lista de usuarios a los que la sesion puede ver. Con una sesion de servidor pide
 * primero la empresa (las de la lista de Empresa a las que llega) y usa las rutas del servidor. Elegir uno abre la observacion; al
 * terminar bien se cierra y [App] lleva al inicio con la sesion del observado.
 */
@Composable
internal fun ViewAsDialog(serverUrl: String?, session: LoginResponse, onDismiss: () -> Unit) {
    val colors = AppTheme.colors
    val scope = rememberCoroutineScope()
    val serverLevel = viewAsEntryKind(session) == ViewAsEntryKind.Server
    var companies by remember { mutableStateOf<List<PickRow>?>(null) }
    var company by remember { mutableStateOf<PickRow?>(null) }
    var targets by remember { mutableStateOf<List<ViewAsTarget>?>(null) }
    var maxMinutes by remember { mutableStateOf(ViewAsIds.MaxMinutes) }
    var query by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var starting by remember { mutableStateOf(false) }

    // Empresas a las que llega la sesion de servidor (las mismas de la pantalla Empresa).
    LaunchedEffect(serverLevel, serverUrl, session.accessToken) {
        if (!serverLevel) return@LaunchedEffect
        val url = serverUrl ?: return@LaunchedEffect
        val api = CompanyApi(url)
        try {
            companies = api.listCompanies(session.accessToken)
                .filter { it.isActive && session.canAccessCompany(it.code) }
                .map { PickRow(it.code, it.name, it.code) }
        } catch (exception: CompanyException) {
            error = exception.message ?: tr("No se pudieron cargar las empresas.")
            companies = emptyList()
        } finally {
            api.close()
        }
    }

    // Usuarios de la empresa elegida (o de la propia, con una sesion de empresa).
    val companyCode = company?.key
    LaunchedEffect(serverUrl, session.accessToken, companyCode) {
        targets = null
        if (serverLevel && companyCode == null) return@LaunchedEffect
        val url = serverUrl ?: return@LaunchedEffect
        try {
            val response = ViewAsApi(url).use { api -> api.targets(session.accessToken, session.companyCode, serverCompany = companyCode) }
            targets = response.targets
            maxMinutes = response.maxMinutes
            error = null
        } catch (exception: ViewAsException) {
            error = exception.message ?: tr("No se pudo cargar la lista de usuarios.")
            targets = emptyList()
        }
    }

    fun begin(target: ViewAsTarget) {
        val url = serverUrl ?: return
        starting = true
        error = null
        scope.launch {
            val failure = ViewAsFlow.start(url, target, serverCompany = if (serverLevel) companyCode else null, serverCompanyName = company?.title)
            starting = false
            if (failure == null) onDismiss() else error = failure
        }
    }

    val choosingCompany = serverLevel && company == null
    val rows: List<PickRow>? = if (choosingCompany) {
        companies?.filter { query.isBlank() || it.title.contains(query.trim(), ignoreCase = true) || it.key.contains(query.trim(), ignoreCase = true) }
    } else {
        targets?.let { filterViewAsTargets(it, query) }?.map { PickRow(it.userId, it.name, it.username) }
    }

    AlertDialog(
        onDismissRequest = { if (!starting) onDismiss() },
        title = { Text(tr("Ver como otro usuario")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (choosingCompany) tr("Elige la empresa del usuario al que quieres ver.")
                    else tr("Veras la app exactamente como la ve esa persona, solo en lectura y durante un maximo de {0} minutos. No se le avisa.", maxMinutes),
                    color = colors.muted,
                    fontSize = 13.sp,
                )
                company?.let { Text(tr("Empresa: {0}", it.title), fontWeight = FontWeight.Bold, color = colors.text) }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(tr("Buscar")) },
                    singleLine = true,
                    enabled = !starting,
                    colors = appFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { Text(it, color = colors.danger, fontSize = 13.sp) }
                when {
                    starting -> CircularProgressIndicator()
                    rows == null -> CircularProgressIndicator()
                    rows.isEmpty() -> Text(tr("No hay resultados."), color = colors.muted)
                    else -> LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
                        items(rows, key = { it.key }) { row ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(role = Role.Button) {
                                        if (choosingCompany) {
                                            company = row
                                            query = ""
                                        } else {
                                            targets?.firstOrNull { it.userId == row.key }?.let { begin(it) }
                                        }
                                    }
                                    .padding(vertical = 10.dp),
                            ) {
                                Text(row.title, color = colors.text, fontWeight = FontWeight.Bold)
                                row.caption?.takeIf { it.isNotBlank() }?.let { Text(it, color = colors.muted, fontSize = 12.sp) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (serverLevel && company != null) {
                TextButton(onClick = { company = null; query = "" }, enabled = !starting) { Text(tr("Cambiar de empresa")) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !starting) { Text(tr("Cancelar")) } },
    )
}
