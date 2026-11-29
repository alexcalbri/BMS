package com.ideasdeveloper.bms.modules.compras.api

import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.notifications.ModuleNotifier
import com.ideasdeveloper.bms.server.security.SecretBox
import com.ideasdeveloper.bms.server.storage.ModuleFiles
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiNotice
import java.io.InputStream
import java.math.BigDecimal
import java.sql.Connection
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Una fuente de importacion (la aporta una extension, p. ej. compras_monday). */
interface ComprasImportSource {
    /** Prefijo de las claves de importacion y de las ops de la pantalla Importar, p. ej. "monday". */
    val id: String

    /** Nombre mostrado, p. ej. "Monday". */
    val label: String

    /** Id de la extension que la aporta, p. ej. "compras_monday". */
    val extensionId: String

    /** Piezas de la tarjeta de la fuente en la pantalla Importar (formularios con UiRequest a la ruta del modulo). */
    fun screen(ctx: ComprasImportContext, params: Map<String, String>): List<UiNode>

    /** Op de la pantalla Importar ("<id>:<op>"); devuelve el aviso a mostrar. Lanza ComprasValidationException. */
    fun action(ctx: ComprasImportContext, op: String, values: Map<String, String>): UiNotice?

    /** La fuente dice si su extension esta activa en esta empresa (la pantalla Importar y el trabajo la consultan). */
    fun isEnabled(ctx: ComprasImportContext): Boolean = true

    /** Herramientas MCP extra (permiso compras.import); el nombre no lleva prefijo, el registro anade "compras_". */
    val mcpTools: List<McpTool> get() = emptyList()

    /** Trabajo periodico: avanza lecturas y aplicaciones pendientes, acotado por [budget] filas. Idempotente. */
    fun runPending(ctx: ComprasImportContext, budget: Int)
}

/**
 * Lo que el modulo ofrece a una fuente: la conexion de la empresa, los archivos del modulo, el notificador y el
 * sellado de secretos (la extension no ve access.secrets ni ModuleFiles por su contrato). [actor] es null en el
 * trabajo de fondo. Bloqueante (JDBC): usar en withContext(Dispatchers.IO).
 */
class ComprasImportContext(
    val tenant: Connection,
    val companyCode: String,
    val actor: Actor?,
    val files: ModuleFiles,
    val notifier: ModuleNotifier?,
    private val secrets: SecretBox,
) {
    /** Cifra [plain] con la llave de datos de la empresa (para guardar un token). Nunca se muestra. */
    fun seal(plain: String): String = secrets.seal(tenant, plain)

    /** Descifra un valor guardado con [seal]. */
    fun open(sealed: String): String = secrets.open(tenant, sealed)
}

/** Un archivo por importar; [key] identifica el archivo de origen (unico por empresa). [kind]: support, quote, proforma, invoice, other. */
data class ImportedFile(val key: String, val name: String, val contentType: String, val kind: String, val open: () -> InputStream?)

data class ImportedQuote(
    val key: String,
    val supplier: String,
    val amount: BigDecimal,
    val currency: String,
    val selected: Boolean,
    val quotedByName: String,
    val notes: String = "",
    val files: List<ImportedFile> = emptyList(),
)

data class ImportedRequest(
    /** Clave de origen "<fuente>:<id>", p. ej. "monday:123456". */
    val key: String,
    val title: String,
    val description: String,
    /** Nombre del departamento; se crea (activo) si no existe. */
    val department: String?,
    val estimatedAmount: BigDecimal?,
    val currency: String,
    val requiredDate: LocalDate?,
    val priority: Priority,
    val status: RequestStatus,
    /** Se busca un usuario activo de la empresa por correo o por nombre exacto; si no, el solicitante es quien importa. */
    val requesterName: String,
    val requesterEmail: String?,
    /** Motivo de las rechazadas. */
    val decisionReason: String?,
    val createdAt: Instant?,
    val quotes: List<ImportedQuote> = emptyList(),
    val files: List<ImportedFile> = emptyList(),
)

/** [Partial]: la solicitud se creo o ya existia, pero faltaron archivos o cotizaciones (ver `problems`). */
enum class ImportOutcome { Created, Existing, Partial, Failed }

data class ImportResult(val outcome: ImportOutcome, val requestId: UUID?, val problems: List<String>)
