package com.ideasdeveloper.bms.app.core.platform

// Pendiente: impresoras de red en iOS (decision del dueno)
actual val supportedPrinterKinds: Set<String> = emptySet()

actual suspend fun sendRaw(address: PrinterAddress, bytes: ByteArray, timeoutMillis: Int): PrintSendResult =
    PrintSendResult.Failed(PrintSendError.Unsupported)

actual fun systemPrinters(): List<String> = emptyList()
