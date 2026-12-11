package com.ideasdeveloper.bms.server.mail

import com.ideasdeveloper.bms.server.i18n.tr
import jakarta.mail.internet.InternetAddress

// Rele local del propio servidor (tercer nivel del correo): lo unico que el servidor acepta como destino y como remitente.
// Postfix solo deja pasar exactamente `no-reply@<dominio>` (con nombre visible sin @ , ; : " < >): aqui se arma igual.
object LocalRelayFrom {
    const val Host = "127.0.0.1"
    const val Port = 25
    private const val NameMax = 64

    // no-reply@ y un dominio en minusculas de al menos dos etiquetas (mismo criterio que scripts/ubuntu/mail-relay.sh).
    private val fromPattern = Regex("no-reply@(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

    fun validFrom(from: String): Boolean = from.length <= 254 && fromPattern.matches(from)

    /** El rele local para `MAIL_LOCAL_ENABLED` / `MAIL_LOCAL_FROM`; null si esta apagado o el remitente no es `no-reply@<dominio>`. */
    fun settings(enabled: Boolean, from: String): SmtpSettings? =
        if (enabled && validFrom(from)) SmtpSettings.localRelay(from) else null

    /** 127.0.0.1 sin resolver nombres y sin pasar por [MailHostGuard]. */
    fun loopback(): java.net.InetAddress = java.net.InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    /** El rele local solo habla con 127.0.0.1:25, sin usuario y sin TLS; cualquier otra forma se rechaza antes de conectar. */
    fun requireShape(settings: SmtpSettings) {
        val exact = settings.host == Host && settings.port == Port && settings.username.isEmpty() && settings.password.isEmpty() &&
            settings.security == "none" && validFrom(settings.from)
        if (!exact) throw MailException(tr("El correo del servidor no está bien configurado."))
    }

    /** El From del rele local: siempre [SmtpSettings.from] (ya validado) y, si hay, el nombre visible saneado. */
    fun address(settings: SmtpSettings): InternetAddress {
        val name = cleanName(settings.displayName)
        return if (name.isEmpty()) InternetAddress(settings.from) else InternetAddress(settings.from, name, Charsets.UTF_8.name())
    }

    /** Nombre visible sin los caracteres que Postfix rechaza (@ , ; : " < >), sin barras ni caracteres de control o saltos de linea. */
    fun cleanName(name: String): String {
        val kept = name.map { character ->
            val type = Character.getType(character).toByte()
            val blocked = character in "@,;:\"<>\\" || type == Character.CONTROL || type == Character.FORMAT ||
                type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR
            if (blocked) ' ' else character
        }.joinToString("")
        return kept.trim().replace(Regex("\\s+"), " ").take(NameMax).trim()
    }
}
