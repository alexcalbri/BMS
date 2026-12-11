package com.ideasdeveloper.bms.app.core.platform

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException

private const val CONNECT_TIMEOUT_MILLIS = 3000

// Android solo imprime por red.
actual val supportedPrinterKinds: Set<String> = setOf("network")

actual suspend fun sendRaw(address: PrinterAddress, bytes: ByteArray, timeoutMillis: Int): PrintSendResult =
    when (address) {
        is PrinterAddress.Network ->
            if (isAllowedPrinterHost(address.host, address.port)) {
                sendToSocket(address.host, address.port, bytes, timeoutMillis)
            } else {
                PrintSendResult.Failed(PrintSendError.NotAllowed)
            }
        is PrinterAddress.System -> PrintSendResult.Failed(PrintSendError.Unsupported)
    }

actual fun systemPrinters(): List<String> = emptyList()

// ── Socket ──

private suspend fun sendToSocket(host: String, port: Int, bytes: ByteArray, timeoutMillis: Int): PrintSendResult =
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
