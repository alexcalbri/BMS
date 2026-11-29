package com.ideasdeveloper.bms.app.features.company.data

import kotlinx.serialization.Serializable

@Serializable
// Resumen que usa la pantalla de Empresa para listar tenants administrables.
data class CompanySummaryResponse(
    val code: String,
    val name: String,
    val databaseName: String,
    val isActive: Boolean,
    val modules: List<CompanyModuleResponse>,
    val logoUrl: String? = null,
    val primaryColor: String = "#667EEA",
    val secondaryColor: String = "#764BA2",
    val accentColor: String = "#FFFFFF",
    // Empresas del mismo business owner; el owner cambia entre ellas desde el panel.
    val linkedCompanies: List<String> = emptyList(),
)

@Serializable
// Estado de un modulo instalable o habilitable dentro de una empresa.
data class CompanyModuleResponse(
    val moduleId: String,
    val displayName: String,
    val enabled: Boolean,
    val locked: Boolean,
)

@Serializable
data class AuthorizeUnsignedModuleRequest(
    val confirmationText: String,
    val expectedPackageSha256: String,
    val expectedCommit: String,
)

@Serializable
data class ModuleUnsignedAuthorizationResponse(
    val id: String = "",
    val packageSha256: String = "",
    val sourceUrl: String = "",
)

@Serializable
data class UpdateServerModuleCatalogRequest(
    val catalogUrl: String,
)

@Serializable
// Payload para activar o desactivar un modulo de empresa.
data class UpdateCompanyModuleRequest(
    val enabled: Boolean,
)

@Serializable
// Payload para cambiar el estado activo de una empresa.
data class UpdateCompanyStatusRequest(
    val active: Boolean,
)

@Serializable
data class BusinessOwnerResponse(
    val username: String,
    val displayName: String = "",
    val email: String = "",
    val twoFactorEnabled: Boolean? = null,
    // Id del usuario (ruta del servidor para desactivar su verificacion); null en servidores anteriores.
    val userId: String? = null,
)

@Serializable
// Cuerpo de las rutas que desactivan la verificacion en dos pasos de otra persona: la contrasena del que lo hace.
data class TwoFactorResetRequest(val currentPassword: String)

@Serializable
// Respuesta de esas rutas (TWO_FACTOR.md 8.2).
data class TwoFactorResetResponse(
    val userId: String = "",
    val twoFactorEnabled: Boolean = false,
    val sessionsClosed: Int = 0,
    val agentsDisconnected: Int = 0,
    val agentsDisconnectFailed: Boolean = false,
    val message: String = "",
)

// Blank password keeps it; a new username needs a new password.
@Serializable
data class UpdateBusinessOwnerRequest(
    val username: String,
    val displayName: String,
    val email: String,
    val password: String = "",
)

@Serializable
data class ResetBusinessOwnerPasswordRequest(
    val password: String,
)

@Serializable
// Payload para actualizar los datos administrables de una empresa.
data class UpdateCompanyRequest(
    val name: String,
    val logoUrl: String? = null,
    val primaryColor: String,
    val secondaryColor: String,
    val accentColor: String,
)
