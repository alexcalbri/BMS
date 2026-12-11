package com.ideasdeveloper.bms.app.core.i18n

// Catalogo ingles de la tarjeta «Correo del servidor». La clave es el texto fuente en espanol.
internal fun englishMailPart(): Map<String, String> = mapOf(
    "Correo del servidor" to "Server mail",
    "Desde dónde salen los correos y si está bien configurado" to "Where emails are sent from and whether it is set up correctly",
    "No se pudo cargar el estado del correo del servidor." to "Could not load the server mail status.",
    "No se pudo enviar el correo de prueba." to "Could not send the test email.",
    "Remitente: {0}" to "Sender: {0}",
    "Los registros DNS que debes publicar se obtienen con «bms-mail dns» en el servidor." to "The DNS records you must publish are obtained with \"bms-mail dns\" on the server.",
    "Espera unos segundos antes de enviar otra prueba." to "Wait a few seconds before sending another test.",
    "Enviando..." to "Sending...",
    "Espera {0} s" to "Wait {0} s",
    "Enviar correo de prueba" to "Send test email",
    "La prueba se envía al correo de tu cuenta." to "The test is sent to your account's email.",
    "Registro inverso (PTR)" to "Reverse DNS (PTR)",
    "Puerto 25" to "Port 25",
    "Cola: {0} · rebotados en 24 h: {1}" to "Queue: {0} · bounced in 24 h: {1}",
    "Falta" to "Missing",
    "Aviso" to "Warning",
    "OK" to "OK",
    "Sin comprobar" to "Not checked",
    "Se usa un proveedor externo (SMTP)." to "An external provider (SMTP) is in use.",
    "Se usa el correo propio del servidor." to "The server's own mail is in use.",
    "No hay correo configurado" to "No mail is configured",
)
