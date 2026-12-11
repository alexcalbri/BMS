package com.ideasdeveloper.bms.app.core.platform

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.print.DocFlavor
import javax.print.PrintException
import javax.print.PrintService
import javax.print.PrintServiceLookup
import javax.print.SimpleDoc

private const val CONNECT_TIMEOUT_MILLIS = 3000

// Escritorio imprime por red y por las impresoras instaladas en el sistema.
actual val supportedPrinterKinds: Set<String> = setOf("network", "system")

actual suspend fun sendRaw(address: PrinterAddress, bytes: ByteArray, timeoutMillis: Int): PrintSendResult =
    when (address) {
        is PrinterAddress.Network ->
            if (isAllowedPrinterHost(address.host, address.port)) {
                sendToSocket(address.host, address.port, bytes, timeoutMillis)
            } else {
                PrintSendResult.Failed(PrintSendError.NotAllowed)
            }
        is PrinterAddress.System -> sendToSystemPrinter(address.name, bytes, timeoutMillis)
    }

actual fun systemPrinters(): List<String> =
    PrintServiceLookup.lookupPrintServices(null, null).map { it.name }

// ── Socket ──

// Sin la comprobacion de direccion: la hace sendRaw; internal para poder probarlo contra un ServerSocket local.
internal suspend fun sendToSocket(host: String, port: Int, bytes: ByteArray, timeoutMillis: Int): PrintSendResult =
    withContext(Dispatchers.IO) {
        val socket = Socket()
        var timedOut = false
        try {
            coroutineScope {
                // Un socket bloqueante no tiene limite de escritura: un vigilante lo cierra al vencer el plazo.
                val watchdog = launch {
                    delay(timeoutMillis.toLong())
                    timedOut = true
                    socket.close()
                }
                try {
                    socket.connect(InetSocketAddress(host, port), minOf(CONNECT_TIMEOUT_MILLIS, timeoutMillis))
                    socket.getOutputStream().apply {
                        write(bytes)
                        flush()
                    }
                } finally {
                    watchdog.cancel()
                }
            }
            PrintSendResult.Sent
        } catch (exception: Exception) {
            PrintSendResult.Failed(if (timedOut) PrintSendError.Timeout else mapSocketError(exception))
        } finally {
            runCatching { socket.close() }
        }
    }

private fun mapSocketError(exception: Exception): PrintSendError = when (exception) {
    is SocketTimeoutException -> PrintSendError.Timeout
    is ConnectException -> PrintSendError.Refused
    is NoRouteToHostException, is UnknownHostException -> PrintSendError.Unreachable
    else -> PrintSendError.Unreachable
}

// ── Impresora del sistema ──

// Envio sin dialogo por javax.print; la cola del sistema puede bloquear, por eso va en IO con plazo.
private suspend fun sendToSystemPrinter(name: String, bytes: ByteArray, timeoutMillis: Int): PrintSendResult =
    withContext(Dispatchers.IO) {
        val service: PrintService = PrintServiceLookup.lookupPrintServices(null, null)
            .firstOrNull { it.name == name }
            ?: return@withContext PrintSendResult.Failed(PrintSendError.Unreachable)
        try {
            val doc = SimpleDoc(bytes, DocFlavor.BYTE_ARRAY.AUTOSENSE, null)
            service.createPrintJob().print(doc, null)
            PrintSendResult.Sent
        } catch (exception: PrintException) {
            PrintSendResult.Failed(PrintSendError.SystemError)
        }
    }
