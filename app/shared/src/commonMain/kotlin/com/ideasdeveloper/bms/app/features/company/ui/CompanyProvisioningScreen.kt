package com.ideasdeveloper.bms.app.features.company.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.ideasdeveloper.bms.app.core.company.CompanyIdentityStore
import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.layout.AdaptiveGrid
import com.ideasdeveloper.bms.app.core.layout.AdaptiveLayout
import com.ideasdeveloper.bms.app.core.layout.ContentWidth
import com.ideasdeveloper.bms.app.core.layout.contentWidth
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import com.ideasdeveloper.bms.app.core.theme.accentButtonColors
import com.ideasdeveloper.bms.app.features.auth.data.LoginResponse
import com.ideasdeveloper.bms.app.features.auth.data.ServerPermission
import com.ideasdeveloper.bms.app.features.auth.data.can
import com.ideasdeveloper.bms.app.features.server.ui.ServerMailCard
import com.ideasdeveloper.bms.app.features.auth.data.isServerOwner
import com.ideasdeveloper.bms.app.features.company.data.BusinessOwnerResponse
import com.ideasdeveloper.bms.app.features.company.data.CompanyApi
import com.ideasdeveloper.bms.app.features.company.data.CompanyException
import com.ideasdeveloper.bms.app.features.company.data.CompanyStorageResponse
import com.ideasdeveloper.bms.app.features.company.data.CompanySummaryResponse
import com.ideasdeveloper.bms.app.features.company.data.CreateCompanyRequest
import com.ideasdeveloper.bms.app.features.company.data.DuplicateOwnerRequest
import com.ideasdeveloper.bms.app.features.company.data.TwoFactorResetResponse
import com.ideasdeveloper.bms.app.features.company.data.UpdateBusinessOwnerRequest
import com.ideasdeveloper.bms.app.features.company.data.UpdateCompanyRequest
import com.ideasdeveloper.bms.app.features.extensions.data.ExtensionTarget
import com.ideasdeveloper.bms.app.features.extensions.ui.ExtensionsScreen
import com.ideasdeveloper.bms.app.features.server.data.serverStorage
import com.ideasdeveloper.bms.app.features.shell.ui.AuthenticatedScreen
import com.ideasdeveloper.bms.app.features.shell.ui.AuthenticatedTopBar
import com.ideasdeveloper.bms.app.features.shell.ui.ClosableView
import com.ideasdeveloper.bms.app.features.shell.ui.CollapsibleSection
import com.ideasdeveloper.bms.app.features.shell.ui.toComposeColor
import kotlinx.coroutines.launch

// Alta y gestion de empresas del servidor: pantalla, fila de modulos, campos del dueno y dialogos de vincular y duplicar.

// ── Pantalla ──

@Composable
// Renderiza la administracion de empresas disponible para el dueno del servidor.
fun CompanyProvisioningScreen(
    serverUrl: String?,
    session: LoginResponse?,
    onSettings: () -> Unit,
    onLogout: () -> Unit,
    onReturnToDashboard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Usa la identidad visual activa para mantener la misma marca que dashboard y login.
    val companyIdentity = remember { CompanyIdentityStore.current() }
    val colors = AppTheme.colors
    val primaryColor = colors.accent
    val scope = rememberCoroutineScope()
    // Cada boton se muestra solo si la sesion tiene el permiso (el dueno tiene todos); lo que no se permite se oculta.
    val canCreate = session.can(ServerPermission.CompaniesCreate)
    val canEdit = session.can(ServerPermission.CompaniesEdit)
    val canChangeStatus = session.can(ServerPermission.CompaniesStatus)
    val canChangeModules = session.can(ServerPermission.CompaniesModules)
    val canManageExtensions = session.can(ServerPermission.CompaniesExtensions)
    val canOwnerPassword = session.can(ServerPermission.CompaniesOwnerPassword)
    val canResetTwoFactor = session.can(ServerPermission.UsersTwoFactorReset)
    // Borrar y vincular empresas es solo del dueno del servidor.
    val isOwner = session.isServerOwner

    var code by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var ownerUsername by remember { mutableStateOf("") }
    var ownerName by remember { mutableStateOf("") }
    var ownerEmail by remember { mutableStateOf("") }
    var ownerPassword by remember { mutableStateOf("") }
    var ownerPasswordConfirmation by remember { mutableStateOf("") }
    var isLoading by remember { mutableStateOf(false) }
    var isRefreshing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var companies by remember { mutableStateOf<List<CompanySummaryResponse>>(emptyList()) }
    // Empresa que se esta duplicando (dialogo abierto).
    var duplicatingCompany by remember { mutableStateOf<CompanySummaryResponse?>(null) }
    var duplicateBusy by remember { mutableStateOf(false) }
    var duplicateError by remember { mutableStateOf<String?>(null) }
    // Empresa que se vincula al grupo de otra (mismo business owner).
    var linkingCompany by remember { mutableStateOf<CompanySummaryResponse?>(null) }

    fun link(company: CompanySummaryResponse, targetCode: String?) {
        val activeServerUrl = serverUrl ?: return
        val activeSession = session ?: return
        isRefreshing = true
        error = null
        message = null
        scope.launch {
            try {
                companies = CompanyApi(activeServerUrl).use { api -> api.linkCompany(activeSession.accessToken, company.code, targetCode) }
                linkingCompany = null
                message = if (targetCode == null) tr("{0} ya no está vinculada a otras empresas.", company.name)
                else tr("{0} quedó vinculada con {1}: su business owner puede cambiar entre ellas sin volver a iniciar sesión.", company.name, targetCode)
            } catch (exception: CompanyException) {
                error = exception.message
            } finally {
                isRefreshing = false
            }
        }
    }
    var companyPendingDeletion by remember { mutableStateOf<String?>(null) }
    var isCreateCompanyExpanded by remember { mutableStateOf(true) }
    var editingCompanyCode by remember { mutableStateOf<String?>(null) }
    var editingCompanyName by remember { mutableStateOf("") }
    var editingCompanyLogoUrl by remember { mutableStateOf("") }
    var editingCompanyPrimaryColor by remember { mutableStateOf("#667EEA") }
    var editingCompanySecondaryColor by remember { mutableStateOf("#764BA2") }
    var editingCompanyAccentColor by remember { mutableStateOf("#FFFFFF") }
    var confirmReturnToDashboard by remember { mutableStateOf(false) }
    // Empresa cuyas extensiones se estan administrando (pantalla completa).
    var extensionsCompany by remember { mutableStateOf<CompanySummaryResponse?>(null) }
    val createOpen = canCreate && isCreateCompanyExpanded
    val createCompanyHasChanges =
        createOpen &&
                (code.isNotBlank() ||
                        name.isNotBlank() ||
                        ownerUsername.isNotBlank() ||
                        ownerName.isNotBlank() ||
                        ownerEmail.isNotBlank() ||
                        ownerPassword.isNotBlank() ||
                        ownerPasswordConfirmation.isNotBlank())
    val editingCompany = companies.firstOrNull { it.code == editingCompanyCode }
    val editingCompanyHasChanges = editingCompany?.let { company ->
        editingCompanyName != company.name ||
                editingCompanyLogoUrl != company.logoUrl.orEmpty() ||
                editingCompanyPrimaryColor != company.primaryColor ||
                editingCompanySecondaryColor != company.secondaryColor ||
                editingCompanyAccentColor != company.accentColor
    } ?: false
    val hasUnsavedChanges = createCompanyHasChanges || editingCompanyHasChanges

    fun requestReturnToDashboard() {
        if (hasUnsavedChanges) {
            confirmReturnToDashboard = true
        } else {
            onReturnToDashboard()
        }
    }

    linkingCompany?.let { company ->
        LinkCompanyDialog(
            company = company,
            candidates = companies.filter { it.code != company.code && it.code !in company.linkedCompanies },
            busy = isRefreshing,
            onConfirm = { target -> link(company, target) },
            onDismiss = { linkingCompany = null },
        )
    }

    duplicatingCompany?.let { source ->
        DuplicateCompanyDialog(
            sourceName = source.name,
            busy = duplicateBusy,
            error = duplicateError,
            onConfirm = { newCode, newOwner ->
                val activeServerUrl = serverUrl
                val activeSession = session
                if (activeServerUrl != null && activeSession != null) {
                    duplicateBusy = true
                    duplicateError = null
                    scope.launch {
                        try {
                            val created = CompanyApi(activeServerUrl).use { api -> api.duplicateCompany(activeSession.accessToken, source.code, newCode, newOwner) }
                            duplicatingCompany = null
                            message = buildString {
                                append(tr("Empresa {0} creada como copia de {1}", created.code, source.name))
                                append(if (newOwner == null) tr("; su business owner entra con el mismo usuario y puede cambiar entre ambas.") else tr(" con el business owner {0}.", created.businessOwnerUsername))
                                if (created.settingsNotCopied.isNotEmpty()) append(tr(" No se copió la configuración de: {0}.", created.settingsNotCopied.joinToString()))
                            }
                            companies = CompanyApi(activeServerUrl).use { api -> api.listCompanies(activeSession.accessToken) }
                        } catch (exception: CompanyException) {
                            duplicateError = exception.message
                        } finally {
                            duplicateBusy = false
                        }
                    }
                }
            },
            onDismiss = { duplicatingCompany = null },
        )
    }

    // Recarga empresas y modulos habilitables desde el servidor actual.
    fun refreshCompanies() {
        val activeServerUrl = serverUrl ?: return
        val activeSession = session ?: return
        isRefreshing = true
        scope.launch {
            try {
                val loadedCompanies = CompanyApi(activeServerUrl).use { api ->
                    api.listCompanies(activeSession.accessToken)
                }
                companies = loadedCompanies
                if (loadedCompanies.isNotEmpty()) {
                    isCreateCompanyExpanded = false
                }
                error = null
            } catch (exception: CompanyException) {
                error = exception.message
            } finally {
                isRefreshing = false
            }
        }
    }

    // Actualiza la lista cuando cambia la URL del servidor o la sesion autenticada.
    LaunchedEffect(serverUrl, session?.accessToken) {
        refreshCompanies()
    }

    // Se crea antes del return temprano para conservar la posicion del scroll al volver de Extensiones.
    val scrollState = rememberScrollState()

    extensionsCompany?.let { company ->
        ExtensionsScreen(
            serverUrl = serverUrl,
            session = session,
            target = ExtensionTarget(company.code, asServerOwner = true),
            companyName = company.name,
            onSettings = onSettings,
            onLogout = onLogout,
            onClose = { extensionsCompany = null },
            modifier = modifier,
        )
        return
    }

    AuthenticatedScreen(
        modifier = modifier.background(colors.screenBrush),
        topBar = {
            AuthenticatedTopBar(
                title = tr("Empresa"),
                subtitle = tr("Crear empresa"),
                primaryColor = primaryColor,
                onReturnToDashboard = ::requestReturnToDashboard,
                onSettings = onSettings,
                onLogout = onLogout,
            )
        },
    ) {
        if (confirmReturnToDashboard) {
            AlertDialog(
                onDismissRequest = { confirmReturnToDashboard = false },
                title = { Text(tr("Salir sin guardar")) },
                text = { Text(tr("Hay cambios sin guardar. ¿¿Deseas volver al panel?")) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirmReturnToDashboard = false
                            onReturnToDashboard()
                        },
                    ) {
                        Text(tr("Salir y volver"))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { confirmReturnToDashboard = false }) {
                        Text(tr("Permanecer"))
                    }
                },
            )
        }

        // Contiene el formulario de nueva empresa y la lista de empresas existentes.
        // La vista empieza debajo de la barra superior y lleva la X en su esquina superior derecha.
        ClosableView(
            onClose = ::requestReturnToDashboard,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(bottom = 16.dp)
                .contentWidth(ContentWidth.Max, 0.92f),
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState),
                shape = MaterialTheme.shapes.medium,
                color = AppTheme.colors.surface,
            ) {
                Column(
                    modifier = Modifier.padding(AdaptiveLayout.screenPadding - 2.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // El alta de empresa conserva un ancho de formulario; la lista de empresas usa la cuadricula.
                    Column(
                        modifier = Modifier.widthIn(max = ContentWidth.Form).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                    if (canCreate) Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(tr("Nueva empresa"), style = MaterialTheme.typography.titleLarge, color = AppTheme.colors.accentText)
                        if (companies.isNotEmpty()) {
                            Button(
                                enabled = !isLoading,
                                onClick = { isCreateCompanyExpanded = !isCreateCompanyExpanded },
                                colors = ButtonDefaults.buttonColors(containerColor = AppTheme.colors.surfaceAlt, contentColor = AppTheme.colors.accentText),
                            ) {
                                Text(if (createOpen) tr("Ocultar") else tr("Crear nueva"))
                            }
                        }
                    }

                    if (createOpen) {
                        // Captura los datos requeridos para crear el tenant y su business owner inicial.
                        OutlinedTextField(
                            value = code,
                            onValueChange = { code = it.trim().lowercase() },
                            label = { Text(tr("Código")) },
                            singleLine = true,
                            enabled = !isLoading,
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it },
                            label = { Text(tr("Nombre")) },
                            singleLine = true,
                            enabled = !isLoading,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = ownerUsername,
                            onValueChange = { ownerUsername = it.trim().lowercase() },
                            label = { Text(tr("Usuario business owner")) },
                            singleLine = true,
                            enabled = !isLoading,
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = ownerName,
                            onValueChange = { ownerName = it },
                            label = { Text(tr("Nombre completo del business owner")) },
                            singleLine = true,
                            enabled = !isLoading,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = ownerEmail,
                            onValueChange = { ownerEmail = it.trim() },
                            label = { Text(tr("Correo del business owner")) },
                            singleLine = true,
                            enabled = !isLoading,
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = ownerPassword,
                            onValueChange = { ownerPassword = it },
                            label = { Text(tr("Contraseña business owner")) },
                            singleLine = true,
                            enabled = !isLoading,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = ownerPasswordConfirmation,
                            onValueChange = { ownerPasswordConfirmation = it },
                            label = { Text(tr("Confirmar contraseña")) },
                            singleLine = true,
                            enabled = !isLoading,
                            visualTransformation = PasswordVisualTransformation(),
                            isError = ownerPasswordConfirmation.isNotEmpty() && ownerPassword != ownerPasswordConfirmation,
                            supportingText = {
                                if (ownerPasswordConfirmation.isNotEmpty() && ownerPassword != ownerPasswordConfirmation) {
                                    Text(tr("Las contraseñas no coinciden."))
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    error?.let { Text(it, color = AppTheme.colors.danger) }
                    message?.let { Text(it, color = AppTheme.colors.success) }

                    if (createOpen) Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // Vuelve al dashboard sin perder la sesion.
                        Button(
                            onClick = ::requestReturnToDashboard,
                            enabled = !isLoading,
                            colors = ButtonDefaults.buttonColors(containerColor = AppTheme.colors.surfaceAlt, contentColor = AppTheme.colors.accentText),
                        ) {
                            Text(tr("Cancelar"))
                        }
                        Button(
                            enabled = !isLoading &&
                                    serverUrl != null &&
                                    session?.accessToken?.isNotBlank() == true &&
                                    code.isNotBlank() &&
                                    name.isNotBlank() &&
                                    ownerUsername.isNotBlank() &&
                                    ownerName.isNotBlank() &&
                                    ownerEmail.isNotBlank() &&
                                    ownerPassword.length >= 12 &&
                                    ownerPassword == ownerPasswordConfirmation,
                            onClick = {
                                // Crea la empresa y refresca la lista para mostrar sus modulos disponibles.
                                val activeServerUrl = serverUrl ?: return@Button
                                val activeSession = session ?: return@Button
                                isLoading = true
                                error = null
                                message = null
                                scope.launch {
                                    try {
                                        val response = CompanyApi(activeServerUrl).use { api ->
                                            api.createCompany(
                                                activeSession.accessToken,
                                                CreateCompanyRequest(
                                                    code = code,
                                                    name = name,
                                                    businessOwnerUsername = ownerUsername,
                                                    businessOwnerPassword = ownerPassword,
                                                    businessOwnerName = ownerName,
                                                    businessOwnerEmail = ownerEmail,
                                                ),
                                            )
                                        }
                                        message = tr("Empresa {0} creada. Ya puedes iniciar sesión con código {1}.", response.name, response.code)
                                        code = ""
                                        name = ""
                                        ownerUsername = ""
                                        ownerName = ""
                                        ownerEmail = ""
                                        ownerPassword = ""
                                        ownerPasswordConfirmation = ""
                                        isCreateCompanyExpanded = false
                                        refreshCompanies()
                                    } catch (exception: CompanyException) {
                                        error = exception.message
                                    } finally {
                                        isLoading = false
                                    }
                                }
                            },
                            colors = accentButtonColors(),
                        ) {
                            if (isLoading) {
                                CircularProgressIndicator(color = AppTheme.colors.onAccent, strokeWidth = 2.dp, modifier = Modifier.height(18.dp))
                            } else {
                                Text(tr("Crear"))
                            }
                        }
                    }

                    // Cuota de almacenamiento por defecto y uso de las empresas: solo el dueno del servidor.
                    if (isOwner) ServerStorageSection(serverUrl = serverUrl, accessToken = session?.accessToken, primaryColor = primaryColor)

                    // Correo del servidor (estado y prueba): quien tiene el permiso de ajustes del servidor; el servidor lo vuelve a comprobar.
                    if (session.can(ServerPermission.Settings)) ServerMailCard(serverUrl = serverUrl, accessToken = session?.accessToken, primaryColor = primaryColor)

                    Text(tr("Empresas"), style = MaterialTheme.typography.titleMedium, color = AppTheme.colors.accentText)

                    if (isRefreshing) {
                        Text(tr("Cargando empresas..."), color = AppTheme.colors.muted)
                    }
                    }

                    AdaptiveGrid(modifier = Modifier.fillMaxWidth(), minItemWidth = 420.dp, gap = 12.dp, equalHeight = false) {
                    companies.forEach { company ->
                        // Renderiza cada tenant administrable con acciones de estado, borrado y modulos.
                        CompanyModulesRow(
                            company = company,
                            primaryColor = primaryColor,
                            canEdit = canEdit,
                            canChangeStatus = canChangeStatus,
                            canChangeModules = canChangeModules,
                            canManageExtensions = canManageExtensions,
                            canOwnerPassword = canOwnerPassword,
                            canResetOwnerTwoFactor = canResetTwoFactor,
                            canDuplicate = canCreate,
                            isOwner = isOwner,
                            enabled = !isLoading && !isRefreshing && serverUrl != null && session?.accessToken?.isNotBlank() == true,
                            pendingDeletion = companyPendingDeletion == company.code,
                            onChangeStatus = { active ->
                                val activeServerUrl = serverUrl
                                val activeSession = session
                                if (activeServerUrl != null && activeSession != null) {
                                    isRefreshing = true
                                    error = null
                                    message = null
                                    companyPendingDeletion = null
                                    scope.launch {
                                        try {
                                            val updated = CompanyApi(activeServerUrl).use { api ->
                                                api.updateCompanyStatus(activeSession.accessToken, company.code, active)
                                            }
                                            companies = companies.map {
                                                if (it.code == updated.code) updated else it
                                            }
                                            message = if (updated.isActive) {
                                                tr("Empresa {0} reactivada.", updated.name)
                                            } else {
                                                tr("Empresa {0} desactivada. Ahora puedes eliminarla si corresponde.", updated.name)
                                            }
                                        } catch (exception: CompanyException) {
                                            error = exception.message
                                        } finally {
                                            isRefreshing = false
                                        }
                                    }
                                }
                            },
                            onRequestDelete = {
                                companyPendingDeletion = company.code
                            },
                            onDuplicate = {
                                duplicateError = null
                                duplicatingCompany = company
                            },
                            linkedNames = company.linkedCompanies.map { code -> companies.firstOrNull { it.code == code }?.name ?: code },
                            onLink = { linkingCompany = company },
                            onExtensions = { extensionsCompany = company },
                            onUnlink = { link(company, null) },
                            onCancelDelete = {
                                companyPendingDeletion = null
                            },
                            onConfirmDelete = {
                                val activeServerUrl = serverUrl
                                val activeSession = session
                                if (activeServerUrl != null && activeSession != null) {
                                    isRefreshing = true
                                    error = null
                                    message = null
                                    scope.launch {
                                        try {
                                            CompanyApi(activeServerUrl).use { api ->
                                                api.deleteCompany(activeSession.accessToken, company.code)
                                            }
                                            companies = companies.filterNot { it.code == company.code }
                                            companyPendingDeletion = null
                                            message = tr("Empresa {0} eliminada junto con su base tenant.", company.name)
                                        } catch (exception: CompanyException) {
                                            error = exception.message
                                        } finally {
                                            isRefreshing = false
                                        }
                                    }
                                }
                            },
                            isEditing = editingCompanyCode == company.code,
                            editingName = editingCompanyName,
                            editingLogoUrl = editingCompanyLogoUrl,
                            editingPrimaryColor = editingCompanyPrimaryColor,
                            editingSecondaryColor = editingCompanySecondaryColor,
                            editingAccentColor = editingCompanyAccentColor,
                            onEditNameChange = { editingCompanyName = it },
                            onEditLogoUrlChange = { editingCompanyLogoUrl = it },
                            onEditPrimaryColorChange = { editingCompanyPrimaryColor = it },
                            onEditSecondaryColorChange = { editingCompanySecondaryColor = it },
                            onEditAccentColorChange = { editingCompanyAccentColor = it },
                            onStartEdit = {
                                editingCompanyCode = company.code
                                editingCompanyName = company.name
                                editingCompanyLogoUrl = company.logoUrl.orEmpty()
                                editingCompanyPrimaryColor = company.primaryColor
                                editingCompanySecondaryColor = company.secondaryColor
                                editingCompanyAccentColor = company.accentColor
                                companyPendingDeletion = null
                            },
                            onCancelEdit = {
                                editingCompanyCode = null
                                editingCompanyName = ""
                                editingCompanyLogoUrl = ""
                                editingCompanyPrimaryColor = "#667EEA"
                                editingCompanySecondaryColor = "#764BA2"
                                editingCompanyAccentColor = "#FFFFFF"
                            },
                            onSaveEdit = {
                                val activeServerUrl = serverUrl
                                val activeSession = session
                                if (activeServerUrl != null && activeSession != null) {
                                    isRefreshing = true
                                    error = null
                                    message = null
                                    scope.launch {
                                        try {
                                            val updated = CompanyApi(activeServerUrl).use { api ->
                                                api.updateCompany(
                                                    activeSession.accessToken,
                                                    company.code,
                                                    UpdateCompanyRequest(
                                                        name = editingCompanyName,
                                                        logoUrl = editingCompanyLogoUrl.ifBlank { null },
                                                        primaryColor = editingCompanyPrimaryColor,
                                                        secondaryColor = editingCompanySecondaryColor,
                                                        accentColor = editingCompanyAccentColor,
                                                    ),
                                                )
                                            }
                                            companies = companies.map {
                                                if (it.code == updated.code) updated else it
                                            }
                                            editingCompanyCode = null
                                            editingCompanyName = ""
                                            editingCompanyLogoUrl = ""
                                            editingCompanyPrimaryColor = "#667EEA"
                                            editingCompanySecondaryColor = "#764BA2"
                                            editingCompanyAccentColor = "#FFFFFF"
                                            message = tr("Empresa {0} actualizada.", updated.name)
                                        } catch (exception: CompanyException) {
                                            error = exception.message
                                        } finally {
                                            isRefreshing = false
                                        }
                                    }
                                }
                            },
                            loadOwner = {
                                val activeServerUrl = serverUrl ?: throw CompanyException(tr("Configura el servidor."))
                                val activeSession = session ?: throw CompanyException(tr("Inicia sesión de nuevo."))
                                CompanyApi(activeServerUrl).use { api -> api.businessOwner(activeSession.accessToken, company.code) }
                            },
                            resetOwnerTwoFactor = { ownerUserId, currentPassword ->
                                val activeServerUrl = serverUrl ?: throw CompanyException(tr("Configura el servidor."))
                                val activeSession = session ?: throw CompanyException(tr("Inicia sesión de nuevo."))
                                CompanyApi(activeServerUrl).use { api ->
                                    // El id viene con el business owner; con un servidor anterior se busca en la lista de la empresa.
                                    val userId = ownerUserId ?: api.companyUsers(activeSession.accessToken, company.code).users.firstOrNull { it.isBusinessOwner }?.userId
                                        ?: throw CompanyException(tr("No se encontró al business owner de la empresa."))
                                    api.resetUserTwoFactor(activeSession.accessToken, company.code, userId, currentPassword, true)
                                }
                            },
                            loadStorage = {
                                val activeServerUrl = serverUrl ?: throw CompanyException(tr("Configura el servidor."))
                                val activeSession = session ?: throw CompanyException(tr("Inicia sesión de nuevo."))
                                CompanyApi(activeServerUrl).use { api -> api.serverStorage(activeSession.accessToken).companies.firstOrNull { it.code == company.code } }
                            },
                            saveStorage = { quotaBytes ->
                                val activeServerUrl = serverUrl ?: throw CompanyException(tr("Configura el servidor."))
                                val activeSession = session ?: throw CompanyException(tr("Inicia sesión de nuevo."))
                                CompanyApi(activeServerUrl).use { api -> api.updateCompanyStorageQuota(activeSession.accessToken, company.code, quotaBytes) }
                            },
                            onSaveOwner = { request, onSaved ->
                                val activeServerUrl = serverUrl
                                val activeSession = session
                                if (activeServerUrl != null && activeSession != null) {
                                    isRefreshing = true
                                    error = null
                                    message = null
                                    scope.launch {
                                        try {
                                            val saved = CompanyApi(activeServerUrl).use { api ->
                                                api.updateBusinessOwner(activeSession.accessToken, company.code, request)
                                            }
                                            onSaved(saved)
                                            message = tr("Business owner de {0} actualizado", company.name) +
                                                if (request.password.isNotEmpty()) tr(": se cerraron sus sesiones.") else "."
                                        } catch (exception: CompanyException) {
                                            error = exception.message
                                        } finally {
                                            isRefreshing = false
                                        }
                                    }
                                }
                            },
                            onChangeModule = { moduleId, enabled ->
                                val activeServerUrl = serverUrl
                                val activeSession = session
                                if (activeServerUrl != null && activeSession != null) {
                                    isRefreshing = true
                                    error = null
                                    message = null
                                    scope.launch {
                                        try {
                                            val updated = CompanyApi(activeServerUrl).use { api ->
                                                api.updateModule(activeSession.accessToken, company.code, moduleId, enabled)
                                            }
                                            companies = companies.map {
                                                if (it.code == updated.code) updated else it
                                            }
                                            message = tr("Módulo actualizado para {0}.", updated.name)
                                        } catch (exception: CompanyException) {
                                            error = exception.message
                                        } finally {
                                            isRefreshing = false
                                        }
                                    }
                                }
                            },
                        )
                    }
                    }

                    Spacer(modifier = Modifier.height(2.dp))
                }
            }
        }
    }
}

// Cierra el cliente HTTP de empresas despues de cada uso suspendido.
private suspend inline fun <T> CompanyApi.use(block: suspend (CompanyApi) -> T): T {
    return try {
        block(this)
    } finally {
        close()
    }
}

// ── Fila de modulos ──

@Composable
// Renderiza una empresa existente y sus modulos activables.
internal fun CompanyModulesRow(
    company: CompanySummaryResponse,
    primaryColor: Color,
    canEdit: Boolean,
    canChangeStatus: Boolean,
    canChangeModules: Boolean,
    canManageExtensions: Boolean,
    canOwnerPassword: Boolean,
    canResetOwnerTwoFactor: Boolean,
    canDuplicate: Boolean,
    isOwner: Boolean,
    enabled: Boolean,
    pendingDeletion: Boolean,
    onChangeStatus: (active: Boolean) -> Unit,
    onRequestDelete: () -> Unit,
    onCancelDelete: () -> Unit,
    onConfirmDelete: () -> Unit,
    onDuplicate: () -> Unit,
    linkedNames: List<String>,
    onLink: () -> Unit,
    onExtensions: () -> Unit,
    onUnlink: () -> Unit,
    isEditing: Boolean,
    editingName: String,
    editingLogoUrl: String,
    editingPrimaryColor: String,
    editingSecondaryColor: String,
    editingAccentColor: String,
    onEditNameChange: (String) -> Unit,
    onEditLogoUrlChange: (String) -> Unit,
    onEditPrimaryColorChange: (String) -> Unit,
    onEditSecondaryColorChange: (String) -> Unit,
    onEditAccentColorChange: (String) -> Unit,
    onStartEdit: () -> Unit,
    onCancelEdit: () -> Unit,
    onSaveEdit: () -> Unit,
    loadOwner: suspend () -> BusinessOwnerResponse,
    onSaveOwner: (request: UpdateBusinessOwnerRequest, onSaved: (BusinessOwnerResponse) -> Unit) -> Unit,
    resetOwnerTwoFactor: suspend (ownerUserId: String?, currentPassword: String) -> TwoFactorResetResponse,
    loadStorage: suspend () -> CompanyStorageResponse?,
    saveStorage: suspend (Long?) -> CompanyStorageResponse,
    onChangeModule: (moduleId: String, enabled: Boolean) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(AppTheme.colors.surfaceAlt, MaterialTheme.shapes.small)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (isEditing && canEdit) {
            CompanyProfileFields(
                name = editingName,
                logoUrl = editingLogoUrl,
                primaryColor = editingPrimaryColor,
                secondaryColor = editingSecondaryColor,
                accentColor = editingAccentColor,
                enabled = enabled,
                onNameChange = onEditNameChange,
                onLogoUrlChange = onEditLogoUrlChange,
                onPrimaryColorChange = onEditPrimaryColorChange,
                onSecondaryColorChange = onEditSecondaryColorChange,
                onAccentColorChange = onEditAccentColorChange,
            )
        } else {
            Text(company.name, style = MaterialTheme.typography.titleSmall, color = AppTheme.colors.accentText)
        }
        Text(tr("Código: {0}", company.code), style = MaterialTheme.typography.bodySmall, color = AppTheme.colors.muted)
        Text(
            if (company.isActive) tr("Estado: activa") else tr("Estado: desactivada"),
            style = MaterialTheme.typography.bodySmall,
            color = if (company.isActive) AppTheme.colors.success else AppTheme.colors.warning,
        )
        Text(
            if (linkedNames.isEmpty()) tr("Sin empresas vinculadas") else tr("Mismo business owner que: {0}", linkedNames.joinToString()),
            style = MaterialTheme.typography.bodySmall,
            color = AppTheme.colors.muted,
        )
        if (!isEditing) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isOwner) TextButton(enabled = enabled, onClick = onLink) { Text(tr("Vincular"), color = AppTheme.colors.accentText) }
                // Extensiones de los modulos de esa empresa y revision de su grupo.
                if (canManageExtensions && company.isActive) {
                    TextButton(enabled = enabled, onClick = onExtensions) { Text(tr("Extensiones"), color = AppTheme.colors.accentText) }
                }
                if (isOwner && linkedNames.isNotEmpty()) {
                    TextButton(enabled = enabled, onClick = onUnlink) { Text(tr("Desvincular"), color = AppTheme.colors.danger) }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isEditing) {
                if (canEdit) Button(
                    enabled = enabled && editingName.isNotBlank(),
                    onClick = onSaveEdit,
                    colors = accentButtonColors(),
                ) {
                    Text(tr("Guardar"))
                }
                Button(
                    enabled = enabled,
                    onClick = onCancelEdit,
                    colors = ButtonDefaults.buttonColors(containerColor = AppTheme.colors.surfaceAlt, contentColor = AppTheme.colors.accentText),
                ) {
                    Text(tr("Cancelar"))
                }
            } else if (canEdit || canChangeModules || canOwnerPassword) {
                Button(
                    enabled = enabled,
                    onClick = onStartEdit,
                    colors = ButtonDefaults.buttonColors(containerColor = AppTheme.colors.surfaceAlt, contentColor = AppTheme.colors.accentText),
                ) {
                    Text(tr("Editar"))
                }
            }
            if (canDuplicate && company.isActive && !isEditing) {
                // Copia modulos y configuracion en una empresa nueva del mismo business owner.
                Button(
                    enabled = enabled,
                    onClick = onDuplicate,
                    colors = ButtonDefaults.buttonColors(containerColor = AppTheme.colors.surfaceAlt, contentColor = AppTheme.colors.accentText),
                ) {
                    Text(tr("Duplicar"))
                }
            }
            // Cambia entre activar y desactivar la empresa completa.
            if (canChangeStatus) Button(
                enabled = enabled && !isEditing,
                onClick = { onChangeStatus(!company.isActive) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (company.isActive) AppTheme.colors.surfaceAlt else primaryColor,
                    contentColor = if (company.isActive) AppTheme.colors.accentText else AppTheme.colors.onAccent,
                ),
            ) {
                Text(if (company.isActive) tr("Desactivar empresa") else tr("Reactivar empresa"))
            }
            if (isOwner && !company.isActive) {
                // Exige una segunda pulsacion antes de borrar la base tenant.
                Button(
                    enabled = enabled && !isEditing,
                    onClick = if (pendingDeletion) onConfirmDelete else onRequestDelete,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (pendingDeletion) AppTheme.colors.danger else AppTheme.colors.surfaceAlt,
                        contentColor = if (pendingDeletion) Color.White else AppTheme.colors.danger,
                    ),
                ) {
                    Text(if (pendingDeletion) tr("Confirmar borrar DB") else tr("Eliminar"))
                }
                if (pendingDeletion) {
                    Button(
                        enabled = enabled,
                        onClick = onCancelDelete,
                        colors = ButtonDefaults.buttonColors(containerColor = AppTheme.colors.surfaceAlt, contentColor = AppTheme.colors.accentText),
                    ) {
                        Text(tr("Cancelar"))
                    }
                }
            }
        }

        if (isEditing) {
            // Datos del business owner. Las empresas creadas por un agente IA quedan con una contrasena
            // aleatoria porque las credenciales no pasan por el MCP: aqui se pone la primera.
            if (canEdit || canOwnerPassword) CollapsibleSection(tr("Business owner"), primaryColor, subtitle = tr("Usuario, nombre, correo y contraseña")) {
                BusinessOwnerFields(
                    companyCode = company.code,
                    canEditDetails = canEdit,
                    canPassword = canOwnerPassword,
                    enabled = enabled,
                    primaryColor = primaryColor,
                    loadOwner = loadOwner,
                    onSave = onSaveOwner,
                    canResetTwoFactor = canResetOwnerTwoFactor,
                    resetTwoFactor = resetOwnerTwoFactor,
                )
            }

            // Cuota de archivos de la empresa: solo el dueno del servidor.
            if (isOwner) CollapsibleSection(tr("Almacenamiento"), primaryColor, subtitle = tr("Cuota de archivos y uso")) {
                CompanyStorageQuotaFields(
                    companyCode = company.code,
                    enabled = enabled,
                    loadStorage = loadStorage,
                    saveStorage = saveStorage,
                )
            }

            if (canChangeModules) CollapsibleSection(
                tr("Módulos disponibles"),
                primaryColor,
                subtitle = tr("{0} de {1} activos", company.modules.count { it.enabled }, company.modules.size),
            ) {
                Text(
                    tr("Solo se listan módulos instalados en este servidor. Los módulos externos deben instalarse antes de poder activarlos por empresa."),
                    color = AppTheme.colors.muted,
                )
                company.modules.forEach { module ->
                    // Permite activar o desactivar cada modulo no bloqueado de la empresa.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (module.enabled) tr("{0}: activo", module.displayName) else tr("{0}: inactivo", module.displayName),
                            color = AppTheme.colors.text,
                        )
                        Button(
                            enabled = enabled && company.isActive && !module.locked,
                            onClick = { onChangeModule(module.moduleId, !module.enabled) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (module.enabled) AppTheme.colors.surfaceAlt else primaryColor,
                                contentColor = if (module.enabled) AppTheme.colors.accentText else AppTheme.colors.onAccent,
                            ),
                        ) {
                            Text(if (module.enabled) tr("Desactivar módulo") else tr("Activar módulo"))
                        }
                    }
                }
            }
        }
    }
}

// ── Campos del dueno ──

/**
 * Usuario, nombre, correo y contrasena del business owner. Su usuario es un rol de PostgreSQL que
 * comparten todas sus empresas: el cambio se aplica en todas y cambiar el usuario pide contrasena.
 */
@Composable
internal fun BusinessOwnerFields(
    companyCode: String,
    // Editar nombre y correo es companies.edit; poner contrasena (y por tanto cambiar el usuario) es companies.owner_password.
    canEditDetails: Boolean,
    canPassword: Boolean,
    enabled: Boolean,
    primaryColor: Color,
    loadOwner: suspend () -> BusinessOwnerResponse,
    onSave: (request: UpdateBusinessOwnerRequest, onSaved: (BusinessOwnerResponse) -> Unit) -> Unit,
    canResetTwoFactor: Boolean,
    resetTwoFactor: suspend (ownerUserId: String?, currentPassword: String) -> TwoFactorResetResponse,
) {
    val scope = rememberCoroutineScope()
    var resetting by remember(companyCode) { mutableStateOf(false) }
    var resetMessage by remember(companyCode) { mutableStateOf<String?>(null) }
    var owner by remember(companyCode) { mutableStateOf<BusinessOwnerResponse?>(null) }
    var loadError by remember(companyCode) { mutableStateOf<String?>(null) }
    var username by remember(companyCode) { mutableStateOf("") }
    var displayName by remember(companyCode) { mutableStateOf("") }
    var email by remember(companyCode) { mutableStateOf("") }
    var password by remember(companyCode) { mutableStateOf("") }
    var confirmation by remember(companyCode) { mutableStateOf("") }
    fun show(loaded: BusinessOwnerResponse) {
        owner = loaded
        username = loaded.username
        displayName = loaded.displayName
        email = loaded.email
        password = ""
        confirmation = ""
    }
    LaunchedEffect(companyCode) {
        try {
            show(loadOwner())
        } catch (exception: CompanyException) {
            loadError = exception.message
        }
    }

    loadError?.let { Text(it, color = AppTheme.colors.danger) }
    val current = owner ?: return
    if (resetting) {
        TwoFactorResetDialog(
            targetName = current.displayName.ifBlank { current.username },
            submit = { currentPassword -> resetTwoFactor(current.userId, currentPassword) },
            onDone = { doneMessage ->
                resetting = false
                resetMessage = doneMessage
                // Se vuelve a leer el business owner para ver el estado nuevo.
                scope.launch {
                    try {
                        show(loadOwner())
                    } catch (exception: CompanyException) {
                        loadError = exception.message
                    }
                }
            },
            onDismiss = { resetting = false },
        )
    }
    current.twoFactorEnabled?.let { enabled ->
        Text(
            if (enabled) tr("Verificación en dos pasos: activada") else tr("Verificación en dos pasos: desactivada"),
            color = AppTheme.colors.muted,
        )
    }
    if (canResetTwoFactor && current.twoFactorEnabled == true) {
        OutlinedButton(enabled = enabled, onClick = { resetMessage = null; resetting = true }) {
            Text(tr("Desactivar verificación en dos pasos"), color = AppTheme.colors.danger)
        }
    }
    resetMessage?.let { Text(it, color = AppTheme.colors.success) }
    val renamed = username.trim() != current.username
    val passwordProblem = when {
        password.isNotEmpty() && password.length < 12 -> tr("Mínimo 12 caracteres.")
        confirmation.isNotEmpty() && password != confirmation -> tr("Las contraseñas no coinciden.")
        renamed && password.isEmpty() -> tr("Para cambiar el usuario escribe una contraseña nueva.")
        else -> null
    }
    OutlinedTextField(
        value = username,
        onValueChange = { username = it.trim() },
        label = { Text(tr("Usuario")) },
        singleLine = true,
        enabled = enabled && canEditDetails && canPassword,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = displayName,
        onValueChange = { displayName = it },
        label = { Text(tr("Nombre completo")) },
        singleLine = true,
        enabled = enabled && canEditDetails,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = email,
        onValueChange = { email = it.trim() },
        label = { Text(tr("Correo")) },
        singleLine = true,
        enabled = enabled && canEditDetails,
        modifier = Modifier.fillMaxWidth(),
    )
    if (canPassword) OutlinedTextField(
        value = password,
        onValueChange = { password = it },
        label = { Text(tr("Contraseña nueva")) },
        singleLine = true,
        enabled = enabled,
        visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth(),
    )
    if (canPassword) OutlinedTextField(
        value = confirmation,
        onValueChange = { confirmation = it },
        label = { Text(tr("Confirmar contraseña")) },
        singleLine = true,
        enabled = enabled,
        visualTransformation = PasswordVisualTransformation(),
        isError = passwordProblem != null,
        supportingText = {
            Text(passwordProblem ?: tr("Vacía mantiene la actual. Si la cambias se cierran sus sesiones. Se aplica en todas sus empresas."))
        },
        modifier = Modifier.fillMaxWidth(),
    )
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Button(
            enabled = enabled && username.isNotBlank() && displayName.isNotBlank() && email.isNotBlank() &&
                passwordProblem == null && (password.isEmpty() || password == confirmation),
            onClick = {
                onSave(UpdateBusinessOwnerRequest(username.trim(), displayName.trim(), email.trim(), password)) { saved -> show(saved) }
            },
            colors = accentButtonColors(),
        ) {
            Text(tr("Guardar business owner"))
        }
    }
}

// ── Dialogo de vincular ──

/**
 * Elige la empresa con la que [company] comparte business owner. Vincularlas deja que su dueno
 * cambie entre ellas desde el panel sin volver a iniciar sesion.
 */
@Composable
internal fun LinkCompanyDialog(
    company: CompanySummaryResponse,
    candidates: List<CompanySummaryResponse>,
    busy: Boolean,
    onConfirm: (targetCode: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var selected by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(tr("Vincular {0}", company.name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    tr("Vincula solo empresas del mismo dueño: el business owner de una podrá entrar a la otra sin contraseña."),
                    color = AppTheme.colors.muted,
                )
                if (candidates.isEmpty()) Text(tr("No hay otras empresas para vincular."), color = AppTheme.colors.muted)
                candidates.forEach { candidate ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().selectable(
                            selected = selected == candidate.code, enabled = !busy, role = Role.RadioButton, onClick = { selected = candidate.code },
                        ),
                    ) {
                        RadioButton(selected = selected == candidate.code, onClick = null, enabled = !busy)
                        Text("${candidate.name} (${candidate.code})", color = AppTheme.colors.text, modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { selected?.let(onConfirm) }, enabled = selected != null && !busy) { Text(tr("Vincular")) }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text(tr("Cancelar")) } },
    )
}

// ── Dialogo de duplicar ──

private val CodePattern = Regex("[a-z][a-z0-9_]{0,62}")
private val EmailPattern = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")

/**
 * Datos para duplicar [sourceName] (solo el dueno del servidor): el codigo de la empresa nueva y si
 * mantiene el business owner de la original o recibe uno nuevo. La copia la hace el servidor.
 */
@Composable
fun DuplicateCompanyDialog(
    sourceName: String,
    busy: Boolean,
    error: String?,
    onConfirm: (code: String, newOwner: DuplicateOwnerRequest?) -> Unit,
    onDismiss: () -> Unit,
) {
    var code by remember { mutableStateOf("") }
    var keepOwner by remember { mutableStateOf(true) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    val ownerValid = keepOwner ||
        (CodePattern.matches(username) && password.length >= 12 && name.isNotBlank() && EmailPattern.matches(email.trim()))
    val valid = CodePattern.matches(code) && ownerValid

    fun identifier(input: String) = input.lowercase().filter { it.isLetterOrDigit() || it == '_' }.take(63)

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(tr("Duplicar {0}", sourceName)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    tr("Se crea una empresa nueva con los mismos módulos y su configuración (etapas, campos, plantillas, redes WiFi...). No se copian clientes, leads ni usuarios del personal, y las integraciones con otros servicios se conectan de nuevo."),
                    color = AppTheme.colors.muted,
                )
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = identifier(it) },
                    label = { Text(tr("Código de la nueva empresa")) },
                    placeholder = { Text("mi_empresa_2") },
                    singleLine = true,
                    enabled = !busy,
                    isError = code.isNotEmpty() && !CodePattern.matches(code),
                    supportingText = { Text(tr("Empieza con una letra; solo minúsculas, números y guion bajo.")) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(tr("Business owner"), color = AppTheme.colors.text)
                OwnerOption(tr("Mantener el de {0}", sourceName), tr("Entra con el mismo usuario y contraseña y cambia entre ambas empresas desde el panel."), keepOwner, !busy) { keepOwner = true }
                OwnerOption(tr("Crear uno nuevo"), tr("La empresa queda con su propio dueño, sin vincular a {0}.", sourceName), !keepOwner, !busy) { keepOwner = false }
                if (!keepOwner) {
                    OutlinedTextField(
                        value = username, onValueChange = { username = identifier(it) }, label = { Text(tr("Usuario")) },
                        singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = password, onValueChange = { password = it }, label = { Text(tr("Contraseña (12 caracteres o más)")) },
                        singleLine = true, enabled = !busy, visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = name, onValueChange = { name = it }, label = { Text(tr("Nombre")) },
                        singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = email, onValueChange = { email = it }, label = { Text(tr("Correo")) },
                        singleLine = true, enabled = !busy, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (busy) Text(tr("Duplicando... puede tardar un minuto."), color = AppTheme.colors.muted)
                error?.let { Text(it, color = AppTheme.colors.danger) }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(code, if (keepOwner) null else DuplicateOwnerRequest(username, password, name.trim(), email.trim())) },
                enabled = valid && !busy,
            ) { Text(tr("Duplicar")) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(tr("Cancelar")) }
        },
    )
}

@Composable
private fun OwnerOption(title: String, detail: String, selected: Boolean, enabled: Boolean, onSelect: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect),
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(modifier = Modifier.padding(start = 8.dp)) {
            Text(title, color = AppTheme.colors.text)
            Text(detail, color = AppTheme.colors.muted)
        }
    }
}
