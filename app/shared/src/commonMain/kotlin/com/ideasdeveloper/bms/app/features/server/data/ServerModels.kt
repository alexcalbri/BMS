package com.ideasdeveloper.bms.app.features.server.data

import com.ideasdeveloper.bms.app.features.company.data.CompanyStorageResponse
import kotlinx.serialization.Serializable

// Empresa del servidor que administra el server_owner sin crear una empresa.
@Serializable
data class ServerWorkspaceResponse(
    val code: String,
)

@Serializable
data class ServerErrorLogEntry(
    val timestamp: String,
    val logger: String,
    val message: String,
    val details: String = "",
)

@Serializable
data class ServerLogsResponse(val errors: List<ServerErrorLogEntry>)

// Solicitud de actualizacion del Core (la procesa el ayudante root del servidor).
@Serializable
data class CoreUpdateRequestDto(
    val id: Long,
    val targetVersion: String,
    val fromVersion: String,
    val status: String,
    val requestedAt: String,
    val startedAt: String? = null,
    val finishedAt: String? = null,
    val message: String? = null,
    val logTail: String? = null,
    val stalePending: Boolean = false,
    // Commit exacto (40 hex) que se instala y resultado de la firma ("verified" o "unsigned"); null en servidores anteriores.
    val targetCommit: String? = null,
    val signatureStatus: String? = null,
)

@Serializable
data class CoreUpdateStatusResponse(
    val currentVersion: String,
    val latestVersion: String? = null,
    val updateAvailable: Boolean,
    val request: CoreUpdateRequestDto? = null,
    // Commit (40 hex) de latestVersion en la rama [ref]: es el que se muestra y se devuelve al pedir la actualizacion.
    // Null en servidores anteriores (entonces no se puede fijar el commit).
    val latestCommit: String? = null,
    val ref: String? = null,
    // Hay una llave de firma instalada en el servidor: sin firma valida no se instala. Falso = "sin firma".
    val signatureRequired: Boolean = false,
)

@Serializable
data class ServerStorageResponse(
    val defaultQuotaBytes: Long = 0,
    // Espacio libre minimo del volumen de archivos (lo fija el servidor: company.minFreeDiskBytes).
    val minFreeDiskBytes: Long = 0,
    val freeDiskBytes: Long? = null,
    val totalDiskBytes: Long? = null,
    val companies: List<CompanyStorageResponse> = emptyList(),
)

@Serializable
// Estado de un modulo instalado en el servidor y su uso en empresas.
data class ServerModuleResponse(
    val moduleId: String,
    val displayName: String,
    val description: String,
    val version: String,
    val latestVersion: String? = null,
    val locked: Boolean,
    val installed: Boolean,
    val activeCompanyCount: Int,
    val packageUrl: String? = null,
    val packageSha256: String? = null,
    val installedPackagePath: String? = null,
    // Instalacion en segundo plano de un modulo opcional: installing, restarting o failed.
    val status: String? = null,
    val statusMessage: String? = null,
    // El servidor compara versiones: hay una mas nueva en el catalogo, o la instalada es mas nueva.
    val updateAvailable: Boolean = false,
    val newerThanCatalog: Boolean = false,
    // Activo en el espacio del servidor (uso del server_owner y su personal sin una empresa).
    val usedByServer: Boolean = false,
    // Minimos de la version instalada y de la disponible; installBlockedReason explica por que no se puede instalar.
    val minCoreVersion: String? = null,
    val minAppVersion: String? = null,
    val latestMinCoreVersion: String? = null,
    val latestMinAppVersion: String? = null,
    val installBlockedReason: String? = null,
    // Aviso del servidor tras instalar (por ejemplo, no llego la version de la app y no se pudo validar).
    val warning: String? = null,
    // Salud del paquete cargado y herramientas para agentes que ofrece ahora (servidor >= 0.16.0; antes, null).
    val health: PackageHealthResponse? = null,
    val mcpToolCount: Int? = null,
)

@Serializable
// Estado de un paquete (modulo o extension): "ok", o "incompatible" si alguna parte ya no enlaza con el Core del servidor.
data class PackageHealthResponse(
    val status: String = "ok",
    val parts: List<String> = emptyList(),
    val error: String? = null,
    val builtWithCore: String? = null,
)

@Serializable
data class ServerModuleCatalogResponse(
    val catalogUrl: String,
)

@Serializable
// GET /server/modules/{id}/inspect: lo que se descarga hoy del catalogo, para revisarlo antes de autorizar un modulo sin firma.
data class ModulePackageInspection(
    val id: String = "",
    val commit: String = "",
    val commitUrl: String = "",
    // Hash del arbol calculado sobre lo descargado.
    val packageSha256: String = "",
    // Verdadero solo con una firma verificada.
    val signed: Boolean = false,
    val keyId: String? = null,
    // Por que una firma presente no vale; si existe, el modulo no se puede autorizar.
    val signatureProblem: String? = null,
)

@Serializable
data class ServerNameResponse(val name: String)

// Correo del servidor (GET /server/mail): nivel en uso, remitente y, si existe, el archivo de estado que deja bms-mail.
// Cada comprobacion es "ok", "missing", "warn" o "unknown".
@Serializable
data class ServerMailStatus(
    val checkedAt: String = "",
    val mode: String = "none",
    val from: String = "",
    val selector: String = "",
    val spf: String = "unknown",
    val dkim: String = "unknown",
    val dmarc: String = "unknown",
    val ptr: String = "unknown",
    val port25: String = "unknown",
    val queue: Int = 0,
    val bounced24h: Int = 0,
)

// [mode] es "external" (proveedor SMTP), "local" (correo propio del servidor) o "none"; [status] es null si no hay archivo de estado.
@Serializable
data class ServerMailResponse(val mode: String, val from: String = "", val status: ServerMailStatus? = null)

// Resultado del correo de prueba (POST /server/mail/test); [message] viene del servidor.
@Serializable
data class ServerMailTestResponse(val ok: Boolean, val message: String)
