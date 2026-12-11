package com.ideasdeveloper.bms.app.core.platform

// Envio de bytes ya codificados (ESC/POS) a una impresora: destino, resultado y la regla de que direcciones se permiten.

// ── Tipos ──

// Adonde se envian los bytes.
sealed interface PrinterAddress {
    // Impresora de red por el puerto crudo (normalmente 9100).
    data class Network(val host: String, val port: Int = 9100) : PrinterAddress

    // Impresora instalada en el sistema (solo escritorio).
    data class System(val name: String) : PrinterAddress
}

enum class PrintSendError { Timeout, Refused, Unreachable, NotAllowed, SystemError, Unsupported }

sealed interface PrintSendResult {
    data object Sent : PrintSendResult
    data class Failed(val error: PrintSendError) : PrintSendResult
}

// ── Por plataforma ──

// Tipos de destino que esta plataforma sabe usar: "network" y/o "system".
expect val supportedPrinterKinds: Set<String>

// Envia los bytes; para red comprueba antes isAllowedPrinterHost y devuelve Failed(NotAllowed) si no pasa.
expect suspend fun sendRaw(address: PrinterAddress, bytes: ByteArray, timeoutMillis: Int = 5000): PrintSendResult

// Nombres de las impresoras instaladas en el sistema (vacio fuera del escritorio).
expect fun systemPrinters(): List<String>

// ── Direcciones permitidas ──

private const val PRINTER_PORT_MIN = 9100
private const val PRINTER_PORT_MAX = 9109

// Solo IPv4 privada (10/8, 172.16/12, 192.168/16) escrita como literal y puerto 9100..9109.
// Nunca nombres DNS, loopback, link-local ni direcciones publicas.
fun isAllowedPrinterHost(host: String, port: Int): Boolean {
    if (port !in PRINTER_PORT_MIN..PRINTER_PORT_MAX) return false
    val octets = parseIpv4Literal(host) ?: return false
    val first = octets[0]
    val second = octets[1]
    return first == 10 || (first == 172 && second in 16..31) || (first == 192 && second == 168)
}

// Cuatro numeros decimales de 0 a 255 sin ceros a la izquierda; cualquier otra forma (hex, octal, nombre) se rechaza.
private fun parseIpv4Literal(host: String): IntArray? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    val octets = IntArray(4)
    for ((index, part) in parts.withIndex()) {
        if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
        if (part.length > 1 && part[0] == '0') return null
        val value = part.toInt()
        if (value > 255) return null
        octets[index] = value
    }
    return octets
}
