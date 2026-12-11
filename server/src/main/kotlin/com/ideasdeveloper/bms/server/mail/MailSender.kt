package com.ideasdeveloper.bms.server.mail

import com.ideasdeveloper.bms.server.i18n.tr
import jakarta.mail.Authenticator
import jakarta.mail.Message
import jakarta.mail.PasswordAuthentication
import jakarta.mail.Session
import jakarta.mail.Transport
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import com.ideasdeveloper.bms.server.net.PinnedHost
import com.ideasdeveloper.bms.server.net.PinnedHostException
import com.ideasdeveloper.bms.server.viewas.ViewAsContext
import java.util.Properties

// SMTP connection used by modules that send email (server default or a company override).
data class SmtpSettings(
    val host: String,
    val port: Int,
    val username: String,
    val password: String,
    val from: String,
    // "starttls", "ssl" or "none".
    val security: String = "starttls",
    // true solo para el SMTP del servidor (lo configura el dueno): puede ser un relay interno. El de una empresa nunca.
    val trusted: Boolean = false,
) {
    val isUsable: Boolean
        get() = host.isNotBlank() && port in 1..65535 && from.isNotBlank()

    // Los datos del rele local viven fuera del constructor para no cambiar la firma congelada del SDK (SdkSignatureTest).
    // Solo se ponen aqui dentro: nacen en [SmtpSettings.localRelay] y [copy] no los conserva (un copy de un rele pasa a ser un SMTP
    // normal, que la regla anti-SSRF rechaza si apunta a una red privada).

    /** true solo para el rele local del propio servidor (tercer nivel): nunca sale de datos de una empresa. */
    var localRelay: Boolean = false
        private set

    /**
     * A quien se cuentan los envios por el rele local: la base de la empresa (unica) o [LocalRelayLimiter.SystemKey]. Sin clave el rele no envia:
     * solo el Core la pone (el rele de [CompanyMail.resolveUsable] con la empresa, o el del sistema), nunca un modulo.
     */
    var quotaKey: String? = null
        private set

    /** Nombre visible del remitente del rele local; se sanea al armar el From. */
    var displayName: String = ""
        private set

    /** Este mismo rele contado a [key] (la base de una empresa o la clave del sistema); un SMTP normal queda igual. Solo el Core. */
    internal fun withQuota(key: String): SmtpSettings = if (localRelay) relayCopy(quotaKey = key) else this

    /** Este rele contado al sistema, para cuentas de nivel servidor y la prueba del correo; un SMTP normal queda igual. Solo el Core. */
    internal fun forSystem(): SmtpSettings = withQuota(LocalRelayLimiter.SystemKey)

    /** Este rele contado a la empresa [key] (su base) o, sin empresa (null), al sistema. Para el correo de cuentas. Solo el Core. */
    internal fun forAccount(key: String?): SmtpSettings = if (key == null) forSystem() else withQuota(key)

    /** Copia que conserva los datos del rele (a diferencia de [copy]); para cambiar un campo con cuidado y para las pruebas. */
    internal fun relayCopy(
        host: String = this.host, port: Int = this.port, username: String = this.username, password: String = this.password,
        from: String = this.from, security: String = this.security, quotaKey: String? = this.quotaKey, displayName: String = this.displayName,
    ): SmtpSettings = SmtpSettings(host, port, username, password, from, security, trusted).also {
        it.localRelay = localRelay
        it.quotaKey = quotaKey
        it.displayName = displayName
    }

    // Igualdad con los datos del rele: un rele nunca es igual a un SMTP normal con el mismo host.
    override fun equals(other: Any?): Boolean = other is SmtpSettings && host == other.host && port == other.port && username == other.username &&
        password == other.password && from == other.from && security == other.security && trusted == other.trusted &&
        localRelay == other.localRelay && quotaKey == other.quotaKey && displayName == other.displayName

    override fun hashCode(): Int = listOf(host, port, username, password, from, security, trusted, localRelay, quotaKey, displayName).hashCode()

    companion object {
        /** El rele local: Postfix en 127.0.0.1:25, sin usuario ni TLS (el trafico no sale del equipo). El remitente lo valida [LocalRelayFrom]. */
        internal fun localRelay(from: String, displayName: String = "BMS"): SmtpSettings =
            SmtpSettings(LocalRelayFrom.Host, LocalRelayFrom.Port, "", "", from, "none", trusted = false).also {
                it.localRelay = true
                it.displayName = displayName
            }
    }
}

open class MailException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Se alcanzo el limite de envios del rele local (por empresa o del servidor). */
class MailLimitException(message: String) : MailException(message)

/**
 * Validacion de los servidores de correo (SMTP/IMAP) que escribe el usuario: un host que apunte a la red interna
 * permitiria usar el servidor para escanear o atacar servicios locales (SSRF).
 */
object MailHostGuard {
    // Puertos de correo permitidos: SMTP (25, 465, 587) e IMAP (143, 993).
    val AllowedPorts = setOf(25, 465, 587, 993, 143)

    /** True para direcciones no publicas: loopback, enlace local/metadata, RFC1918, CGNAT 100.64/10, IPv6 ULA fc00::/7, multicast y 0.0.0.0/8. */
    fun blockedAddress(address: java.net.InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isAnyLocalAddress || address.isLinkLocalAddress || address.isSiteLocalAddress || address.isMulticastAddress) return true
        val bytes = address.address
        return when (bytes.size) {
            4 -> blockedIpv4(bytes)
            16 -> {
                if ((bytes[0].toInt() and 0xFE) == 0xFC) return true
                // NAT64 64:ff9b::/96 (IPv4 en los ultimos 4 bytes) y 6to4 2002::/16 (IPv4 en los bytes 2 a 5): se revalida el IPv4 incrustado.
                val nat64 = bytes[0].toInt() == 0x00 && bytes[1].toInt() == 0x64 && (bytes[2].toInt() and 0xFF) == 0xFF && (bytes[3].toInt() and 0xFF) == 0x9B &&
                    (4..11).all { bytes[it].toInt() == 0 }
                val sixToFour = (bytes[0].toInt() and 0xFF) == 0x20 && bytes[1].toInt() == 0x02
                when {
                    nat64 -> blockedAddress(java.net.InetAddress.getByAddress(bytes.copyOfRange(12, 16)))
                    sixToFour -> blockedAddress(java.net.InetAddress.getByAddress(bytes.copyOfRange(2, 6)))
                    else -> false
                }
            }
            else -> true
        }
    }

    // Rangos IPv4 no publicos que Java no marca: 0/8, CGNAT, 192.0.0/24, documentacion (TEST-NET), pruebas 198.18/15 y reservado 240/4 (incluye 255.255.255.255).
    private fun blockedIpv4(bytes: ByteArray): Boolean {
        val a = bytes[0].toInt() and 0xFF
        val b = bytes[1].toInt() and 0xFF
        val c = bytes[2].toInt() and 0xFF
        return a == 0 || (a == 100 && (b and 0xC0) == 64) ||
            (a == 192 && b == 0 && (c == 0 || c == 2)) ||
            (a == 198 && ((b and 0xFE) == 18 || (b == 51 && c == 100))) ||
            (a == 203 && b == 0 && c == 113) ||
            a >= 240
    }

    /**
     * Falla con [MailException] si el puerto no es de correo o el host resuelve a alguna direccion no publica.
     * Con [allowPrivate] (SMTP del servidor, relay interno legitimo) solo se revisa el puerto. [resolve] se cambia en pruebas.
     */
    fun check(
        host: String,
        port: Int,
        allowPrivate: Boolean = false,
        resolve: (String) -> List<java.net.InetAddress> = { name -> java.net.InetAddress.getAllByName(name).toList() },
    ) {
        if (port !in AllowedPorts) throw MailException(tr("El puerto debe ser uno de: {0}.", AllowedPorts.sorted().joinToString(", ")))
        val name = host.trim()
        if (name.isEmpty()) throw MailException(tr("Escribe el servidor de correo."))
        if (allowPrivate) return
        val addresses = try {
            resolve(name)
        } catch (failure: Exception) {
            throw MailException(tr("No se encontró el servidor de correo {0}.", name))
        }
        if (addresses.isEmpty() || addresses.any(::blockedAddress)) throw MailException(tr("El servidor de correo apunta a una red privada o local: no se permite."))
    }
}

object MailSender {
    /** Contadores del rele local; las pruebas lo cambian y el arranque lo ajusta con MAIL_LOCAL_LIMITS. */
    @Volatile
    internal var localRelayLimiter: LocalRelayLimiter = LocalRelayLimiter()

    fun sendText(settings: SmtpSettings, to: String, subject: String, body: String, allowPrivate: Boolean = false) =
        sendText(settings, to, subject, body, replyTo = null, allowPrivate = allowPrivate)

    /** Como [sendText] con un Reply-To opcional: una sola direccion valida; si no lo es, no se pone la cabecera. */
    fun sendText(settings: SmtpSettings, to: String, subject: String, body: String, replyTo: String?, allowPrivate: Boolean = false) =
        send(settings, to, subject, allowPrivate, replyTo) { setText(body, Charsets.UTF_8.name()) }

    /**
     * Sends an HTML email with a plain-text alternative for clients that do not show HTML. Callers
     * build [html] themselves and must escape any value that comes from users or customers.
     */
    fun sendHtml(settings: SmtpSettings, to: String, subject: String, html: String, text: String, allowPrivate: Boolean = false) =
        sendHtml(settings, to, subject, html, text, replyTo = null, allowPrivate = allowPrivate)

    /** Como [sendHtml] con un Reply-To opcional: una sola direccion valida; si no lo es, no se pone la cabecera. */
    fun sendHtml(settings: SmtpSettings, to: String, subject: String, html: String, text: String, replyTo: String?, allowPrivate: Boolean = false) =
        send(settings, to, subject, allowPrivate, replyTo) { setContent(htmlBody(html, text)) }

    // multipart/alternative with the text first: clients show the last part they understand.
    internal fun htmlBody(html: String, text: String) = MimeMultipart("alternative").apply {
        addBodyPart(MimeBodyPart().apply { setText(text, Charsets.UTF_8.name()) })
        addBodyPart(MimeBodyPart().apply { setContent(html, "text/html; charset=UTF-8") })
    }

    private fun send(settings: SmtpSettings, to: String, subject: String, allowPrivate: Boolean, replyTo: String?, body: MimeMessage.() -> Unit) {
        // Ver la app como otro usuario es solo lectura: no hay conexion que lo impida, asi que se rechaza aqui.
        if (ViewAsContext.active) throw MailException(tr("No se puede enviar correo mientras se ve la app como otro usuario."))
        if (!settings.isUsable) throw MailException(tr("El correo SMTP no está configurado."))
        val validated: java.net.InetAddress
        var countedTo: String? = null
        if (settings.localRelay) {
            // Unica excepcion a la regla anti-SSRF: el Postfix de este mismo equipo, nunca otro destino privado.
            LocalRelayFrom.requireShape(settings)
            // Sin clave no hay a quien contar el envio: solo el Core crea el rele con clave (empresa o sistema).
            val key = settings.quotaKey ?: throw MailException(tr("El correo del servidor no está bien configurado."))
            if (!localRelayLimiter.tryAcquire(key)) {
                throw MailLimitException(tr("Se alcanzó el límite de correos del servidor; configura el SMTP de la empresa."))
            }
            countedTo = key
            validated = LocalRelayFrom.loopback()
        } else {
            // Se valida justo antes de conectar (el nombre pudo cambiar de destino desde que se guardo).
            // El SMTP del servidor (settings.trusted) o un llamador de confianza puede usar un relay interno.
            val trusted = allowPrivate || settings.trusted
            MailHostGuard.check(settings.host, settings.port, allowPrivate = trusted)
            // Se resuelve una sola vez y la conexion va a esa IP: JavaMail no vuelve a resolver el nombre (anti DNS rebinding).
            validated = try {
                PinnedHost.resolveValidated(settings.host, trusted)
            } catch (failure: PinnedHostException) {
                throw MailException(failure.message.orEmpty(), failure)
            }
        }
        // Si el mensaje no se puede armar (direccion mal escrita) no se llega a enviar: se devuelve la plaza del limitador.
        val message = try {
            compose(session(settings, validated), settings, to, subject, replyTo, body)
        } catch (failure: Exception) {
            countedTo?.let(localRelayLimiter::giveBack)
            throw MailException(tr("No se pudo enviar el correo. Revisa la configuración SMTP."), failure)
        }
        try {
            Transport.send(message)
        } catch (failure: Exception) {
            // Mensaje generico: el detalle de la conexion no se muestra al usuario (queda en la causa).
            throw MailException(tr("No se pudo enviar el correo. Revisa la configuración SMTP."), failure)
        }
    }

    /** Arma el mensaje (sin enviarlo). En el rele local el From lo fija el servidor; en todos el asunto va sin saltos de linea. */
    internal fun compose(session: Session, settings: SmtpSettings, to: String, subject: String, body: MimeMessage.() -> Unit): MimeMessage =
        compose(session, settings, to, subject, null, body)

    internal fun compose(session: Session, settings: SmtpSettings, to: String, subject: String, replyTo: String?, body: MimeMessage.() -> Unit): MimeMessage =
        MimeMessage(session).apply {
            if (settings.localRelay) {
                setFrom(LocalRelayFrom.address(settings))
                setHeader("Auto-Submitted", "auto-generated")
            } else {
                setFrom(InternetAddress(settings.from, true))
            }
            setRecipient(Message.RecipientType.TO, InternetAddress(to, true))
            replyAddress(replyTo)?.let { setReplyTo(arrayOf(it)) }
            setSubject(oneLine(subject), Charsets.UTF_8.name())
            body()
        }

    // Una sola direccion, sin saltos de linea ni lista; si no cumple, no hay Reply-To (nunca una cabecera inyectada).
    internal fun replyAddress(value: String?): InternetAddress? {
        val text = value?.trim().orEmpty()
        if (text.isEmpty() || text.length > 254 || text.any { it == '\r' || it == '\n' || it == ',' || it == ';' || it == '\u0085' || it == '\u2028' || it == '\u2029' }) return null
        return try {
            InternetAddress(text, true).takeIf { it.address.isNotBlank() && !it.isGroup }
        } catch (failure: jakarta.mail.internet.AddressException) {
            null
        }
    }

    // Un asunto con CR/LF permitiria inyectar cabeceras.
    internal fun oneLine(subject: String): String = subject.replace(Regex("[\\r\\n\\u0085\\u2028\\u2029]+"), " ").trim()

    /** Sesion sin red para armar mensajes en pruebas. */
    internal fun session(settings: SmtpSettings): Session = session(settings, java.net.InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))

    private fun session(settings: SmtpSettings, validated: java.net.InetAddress): Session {
        val properties = Properties().apply {
            put("mail.smtp.host", settings.host)
            if (settings.localRelay) {
                // El Message-ID y el EHLO usan el dominio del remitente y no "localhost".
                put("mail.from", settings.from)
                put("mail.smtp.localhost", settings.from.substringAfter('@'))
            }
            // El nombre sigue siendo el original (EHLO, certificado), pero el TCP va a la IP ya validada.
            put("mail.smtp.socketFactory", PinnedHost.pinnedSocketFactory(validated))
            put("mail.smtp.ssl.socketFactory", PinnedHost.pinnedSslSocketFactory(validated, settings.host))
            put("mail.smtps.socketFactory", PinnedHost.pinnedSocketFactory(validated))
            put("mail.smtps.ssl.socketFactory", PinnedHost.pinnedSslSocketFactory(validated, settings.host))
            put("mail.smtps.ssl.checkserveridentity", "true")
            put("mail.smtp.port", settings.port.toString())
            put("mail.smtp.connectiontimeout", "10000")
            put("mail.smtp.timeout", "15000")
            put("mail.smtp.writetimeout", "15000")
            put("mail.smtp.auth", settings.username.isNotBlank().toString())
            when (settings.security) {
                "ssl" -> {
                    put("mail.smtp.ssl.enable", "true")
                    put("mail.smtp.ssl.checkserveridentity", "true")
                }
                "none" -> Unit
                else -> {
                    put("mail.smtp.starttls.enable", "true")
                    put("mail.smtp.starttls.required", "true")
                    put("mail.smtp.ssl.checkserveridentity", "true")
                }
            }
        }
        val authenticator = settings.username.takeIf { it.isNotBlank() }?.let {
            object : Authenticator() {
                override fun getPasswordAuthentication() = PasswordAuthentication(settings.username, settings.password)
            }
        }
        return Session.getInstance(properties, authenticator)
    }
}
