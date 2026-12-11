package com.ideasdeveloper.bms.app.core.printing

import com.ideasdeveloper.bms.app.core.platform.PrinterAddress
import com.ideasdeveloper.bms.app.core.platform.isAllowedPrinterHost
import com.ideasdeveloper.bms.app.core.platform.supportedPrinterKinds
import com.ideasdeveloper.bms.app.core.theme.PersistentPreferences
import com.ideasdeveloper.bms.printing.TicketCodepage
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.random.Random

// Impresoras de este equipo: la configuración se guarda en el dispositivo, por servidor y por empresa. Incluye la lista de
// impresoras, la de por defecto y la asignación destino -> impresora, con la regla «asignada, si no la de por defecto, si no ninguna».

// ── Modelo ──

object PrinterKinds {
    const val Network = "network"
    const val System = "system"
}

object PrinterColumns {
    val Allowed = listOf(32, 42, 48)
    const val Default = 42
}

object PrinterCodepages {
    val Allowed = listOf(TicketCodepage.Cp858.key, TicketCodepage.Cp850.key, TicketCodepage.Ascii.key)
}

// Una impresora del equipo: de red (host y puerto) o instalada en el sistema (nombre).
@Serializable
data class DevicePrinter(
    val id: String,
    val name: String,
    val kind: String = PrinterKinds.Network,
    val host: String? = null,
    val port: Int = 9100,
    val systemName: String? = null,
    val columns: Int = PrinterColumns.Default,
    val codepage: String = TicketCodepage.Cp858.key,
    val drawer: Boolean = false,
) {
    // Destino de bytes de la impresora; null si le falta el dato de su tipo.
    fun address(): PrinterAddress? = when (kind) {
        PrinterKinds.Network -> host?.let { PrinterAddress.Network(it, port) }
        PrinterKinds.System -> systemName?.let { PrinterAddress.System(it) }
        else -> null
    }

    fun codepageValue(): TicketCodepage = TicketCodepage.fromKey(codepage)

    // Texto corto para listas: «192.168.1.50:9100» o el nombre del sistema.
    fun addressLabel(): String = when (kind) {
        PrinterKinds.Network -> "${host.orEmpty()}:$port"
        else -> systemName.orEmpty()
    }
}

// Lo guardado en el equipo. [assignments]: clave global del destino (`<moduleId>.<clave>`) -> id de impresora.
@Serializable
data class DevicePrinterConfig(
    val printers: List<DevicePrinter> = emptyList(),
    val defaultPrinterId: String? = null,
    val assignments: Map<String, String> = emptyMap(),
)

// Motivo por el que una impresora no se puede guardar.
enum class PrinterIssue { NameEmpty, HostNotAllowed, SystemNameEmpty, KindUnsupported, ColumnsInvalid, CodepageInvalid }

// ── Público ──

object DevicePrinters {
    private const val KeyPrefix = "printing."
    private const val MaxPrinters = 20
    private const val MaxNameLength = 40
    private val json = Json { ignoreUnknownKeys = true }

    // Clave global de un destino: así dos módulos con la misma clave no chocan.
    fun globalKey(moduleId: String, targetKey: String): String = "$moduleId.$targetKey"

    fun load(serverUrl: String, companyCode: String): DevicePrinterConfig =
        PersistentPreferences.get(storageKey(serverUrl, companyCode))
            ?.let { saved -> runCatching { json.decodeFromString(DevicePrinterConfig.serializer(), saved) }.getOrNull() }
            ?: DevicePrinterConfig()

    fun save(serverUrl: String, companyCode: String, config: DevicePrinterConfig) {
        PersistentPreferences.set(storageKey(serverUrl, companyCode), json.encodeToString(DevicePrinterConfig.serializer(), config))
    }

    // La impresora para un destino: la asignada; si no existe o no hay, la de por defecto; si tampoco, null.
    fun resolve(config: DevicePrinterConfig, globalTargetKey: String): DevicePrinter? {
        val assigned = config.assignments[globalTargetKey]?.let { id -> config.printers.firstOrNull { it.id == id } }
        return assigned ?: config.defaultPrinterId?.let { id -> config.printers.firstOrNull { it.id == id } }
    }

    // Comprueba una impresora antes de guardarla; null si es válida. Las IP se validan con la misma regla que el envío.
    fun validate(printer: DevicePrinter, kinds: Set<String> = supportedPrinterKinds): PrinterIssue? = when {
        printer.name.isBlank() || printer.name.length > MaxNameLength -> PrinterIssue.NameEmpty
        printer.kind !in kinds -> PrinterIssue.KindUnsupported
        printer.kind == PrinterKinds.Network && !isAllowedPrinterHost(printer.host.orEmpty(), printer.port) -> PrinterIssue.HostNotAllowed
        printer.kind == PrinterKinds.System && printer.systemName.isNullOrBlank() -> PrinterIssue.SystemNameEmpty
        printer.columns !in PrinterColumns.Allowed -> PrinterIssue.ColumnsInvalid
        printer.codepage !in PrinterCodepages.Allowed -> PrinterIssue.CodepageInvalid
        else -> null
    }

    // Añade o reemplaza (por id) una impresora; la primera que se añade queda como la de por defecto. Con el tope de impresoras no añade.
    fun withPrinter(config: DevicePrinterConfig, printer: DevicePrinter): DevicePrinterConfig {
        val exists = config.printers.any { it.id == printer.id }
        if (!exists && config.printers.size >= MaxPrinters) return config
        val printers = if (exists) config.printers.map { if (it.id == printer.id) printer else it } else config.printers + printer
        return config.copy(printers = printers, defaultPrinterId = config.defaultPrinterId ?: printer.id)
    }

    // Quita una impresora y las referencias a ella (por defecto y asignaciones).
    fun withoutPrinter(config: DevicePrinterConfig, id: String): DevicePrinterConfig {
        val printers = config.printers.filterNot { it.id == id }
        return config.copy(
            printers = printers,
            defaultPrinterId = config.defaultPrinterId?.takeIf { it != id } ?: printers.firstOrNull()?.id,
            assignments = config.assignments.filterValues { it != id },
        )
    }

    fun withDefault(config: DevicePrinterConfig, id: String?): DevicePrinterConfig =
        config.copy(defaultPrinterId = id?.takeIf { wanted -> config.printers.any { it.id == wanted } })

    // [printerId] null: el destino vuelve a usar la impresora por defecto.
    fun withAssignment(config: DevicePrinterConfig, globalTargetKey: String, printerId: String?): DevicePrinterConfig {
        val valid = printerId?.takeIf { wanted -> config.printers.any { it.id == wanted } }
        return config.copy(assignments = if (valid == null) config.assignments - globalTargetKey else config.assignments + (globalTargetKey to valid))
    }

    fun newPrinterId(): String = "p" + Random.nextLong().toULong().toString(16)

    // ── Ayudas ──

    private fun storageKey(serverUrl: String, companyCode: String): String =
        "$KeyPrefix${serverUrl.trim().trimEnd('/').lowercase()}.${companyCode.trim().lowercase()}"
}
