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
