package com.ideasdeveloper.bms.app.features.company.ui

import com.ideasdeveloper.bms.app.core.i18n.tr
import com.ideasdeveloper.bms.app.core.theme.accentButtonColors
import com.ideasdeveloper.bms.app.core.layout.AdaptiveLayout
import com.ideasdeveloper.bms.app.core.layout.ContentWidth
import com.ideasdeveloper.bms.app.core.layout.contentWidth
import com.ideasdeveloper.bms.app.features.shell.ui.CollapsibleSection
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.RadioButton
import androidx.compose.foundation.selection.selectable
import com.ideasdeveloper.bms.app.core.theme.AppTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import com.ideasdeveloper.bms.app.core.layout.AdaptiveGrid
import com.ideasdeveloper.bms.app.features.extensions.data.ExtensionTarget
import com.ideasdeveloper.bms.app.features.extensions.ui.ExtensionsScreen
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.ideasdeveloper.bms.app.core.company.CompanyIdentityStore
import com.ideasdeveloper.bms.app.features.auth.data.LoginResponse
import com.ideasdeveloper.bms.app.features.auth.data.ServerPermission
import com.ideasdeveloper.bms.app.features.auth.data.can
import com.ideasdeveloper.bms.app.features.auth.data.isServerOwner
import com.ideasdeveloper.bms.app.features.company.data.CompanyApi
import com.ideasdeveloper.bms.app.features.company.data.BusinessOwnerResponse
import com.ideasdeveloper.bms.app.features.company.data.UpdateBusinessOwnerRequest
import com.ideasdeveloper.bms.app.features.company.data.CompanyException
import com.ideasdeveloper.bms.app.features.company.data.CompanyStorageResponse
import com.ideasdeveloper.bms.app.features.company.data.TwoFactorResetResponse
import com.ideasdeveloper.bms.app.features.company.data.CompanySummaryResponse
import com.ideasdeveloper.bms.app.features.company.data.CreateCompanyRequest
import com.ideasdeveloper.bms.app.features.company.data.UpdateCompanyRequest
import com.ideasdeveloper.bms.app.features.shell.ui.AuthenticatedScreen
import com.ideasdeveloper.bms.app.features.shell.ui.AuthenticatedTopBar
import com.ideasdeveloper.bms.app.features.shell.ui.ClosableView
import com.ideasdeveloper.bms.app.features.shell.ui.toComposeColor
import kotlinx.coroutines.launch
import com.ideasdeveloper.bms.app.features.server.data.serverStorage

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
