package com.ideasdeveloper.bms.app.core.platform

// El navegador no puede abrir sockets crudos ni ver impresoras del sistema.
actual val supportedPrinterKinds: Set<String> = emptySet()

actual suspend fun sendRaw(address: PrinterAddress, bytes: ByteArray, timeoutMillis: Int): PrintSendResult =
    PrintSendResult.Failed(PrintSendError.Unsupported)

actual fun systemPrinters(): List<String> = emptyList()
