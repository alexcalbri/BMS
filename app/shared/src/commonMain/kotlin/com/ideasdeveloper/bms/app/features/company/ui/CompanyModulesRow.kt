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
