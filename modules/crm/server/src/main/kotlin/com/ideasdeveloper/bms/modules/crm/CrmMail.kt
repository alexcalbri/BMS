package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.mail.CompanyMail
import com.ideasdeveloper.bms.server.mail.CompanyMailResult
import com.ideasdeveloper.bms.server.mail.MailException
import com.ideasdeveloper.bms.server.mail.MailHostGuard
import com.ideasdeveloper.bms.server.mail.SmtpSettings
import com.ideasdeveloper.bms.server.net.PinnedHost
import com.ideasdeveloper.bms.server.net.PinnedHostException
import com.ideasdeveloper.bms.server.security.SecretBox
import com.ideasdeveloper.bms.server.security.SecretsUnavailableException
import jakarta.mail.Folder
import jakarta.mail.Multipart
import jakarta.mail.Part
import jakarta.mail.Session
import jakarta.mail.UIDFolder
import jakarta.mail.internet.InternetAddress
import java.sql.Connection
import java.time.Instant
import java.util.Properties
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmEmail
import com.ideasdeveloper.bms.modules.crm.api.CrmTemplate
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException

// Solo la lectura del buzon (IMAP): el envio (SMTP) es el de la empresa (CompanyMail), ya no hay SMTP propio del CRM.
data class CrmMailSettings(
    val imapEnabled: Boolean,
    val imapHost: String?,
    val imapPort: Int,
    val imapUsername: String?,
    val imapPassword: String?,
    val imapFolder: String,
    val imapSsl: Boolean,
    val imapUidValidity: Long?,
    val imapLastUid: Long,
    val imapCheckedAt: Instant?,
    val imapLastError: String,
) {
    val imapReady get() = imapEnabled && !imapHost.isNullOrBlank() && !imapUsername.isNullOrBlank() && !imapPassword.isNullOrBlank() && !CrmSecrets.isUnreadable(imapPassword)
}

object CrmMail {
    const val SecretMask = "********"

    // Placeholders every template can use; modules of the CRM (reservations...) add their own values.
    val placeholders = linkedMapOf(
        "nombre" to msg("Nombre del cliente"),
        "correo" to msg("Correo del cliente"),
        "telefono" to msg("Telefono del cliente"),
        "codigo_cliente" to msg("Codigo del cliente (acceso al WiFi por codigo)"),
        "responsable" to msg("Usuarios asignados al lead (todos, separados por coma)"),
        "etapa" to msg("Etapa actual"),
        "interes" to msg("Interes"),
        "checkin" to msg("Fecha de ingreso (la de Fechas de estadia)"),
        "checkout" to msg("Fecha de salida (la de Fechas de estadia)"),
        "valor" to msg("Valor estimado"),
        "habitaciones" to msg("Habitaciones reservadas"),
        "reserva" to msg("Numero de reserva"),
    )

    // ---- Envio (SMTP de la empresa) ----

    private val log = org.slf4j.LoggerFactory.getLogger(CrmMail::class.java)

    // Empresas cuyo SMTP roto ya se aviso: se llama en cada envio y cada pantalla, el aviso sale una vez (luego debug).
    private val brokenWarned = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * SMTP de la empresa (Empresa > Correo). null si no hay uno guardado o esta roto (falta BMS_MASTER_KEY o la contrasena no se
     * puede descifrar): en ese caso se avisa en el log y quien llama cae al SMTP del servidor.
     */
    fun companySmtp(tenant: Connection, secrets: SecretBox?): SmtpSettings? {
        val company = runCatching { tenant.catalog }.getOrNull() ?: "?"
        if (secrets == null) {
            warnBroken(company, "no hay caja de cifrado", null)
            return null
        }
        return when (val result = CompanyMail.readOrNull(tenant, secrets)) {
            is CompanyMailResult.Ok -> result.settings
            is CompanyMailResult.Unset -> null
            is CompanyMailResult.Broken -> {
                warnBroken(company, result.reason, result.cause)
                null
            }
        }
    }

    private fun warnBroken(company: String, reason: String, cause: Throwable?) {
        if (!brokenWarned.add(company)) {
            log.debug("CRM {}: el SMTP de la empresa sigue roto ({}); se usa el del servidor.", company, reason)
            return
        }
        if (cause == null || cause is SecretsUnavailableException) {
            log.warn("CRM {}: el SMTP de la empresa no se puede usar ({}); se usa el del servidor.", company, reason)
        } else {
            log.error("CRM {}: el SMTP de la empresa no se puede descifrar ({}); se usa el del servidor.", company, reason, cause)
        }
    }

    /** Con que envia el CRM: el SMTP de la empresa y, si no hay, el del servidor (contado a la empresa); null cuando ninguno sirve. [secrets] es la caja de cifrado de la empresa. */
    fun smtp(tenant: Connection, serverMail: SmtpSettings?, secrets: SecretBox? = CrmSecrets.box): SmtpSettings? =
        CompanyMail.resolveUsable(companySmtp(tenant, secrets), serverMail, tenant)

    /**
     * Donde debe llegar la respuesta del cliente cuando el correo sale por el rele del servidor (su remitente es `no-reply@`): el correo de avisos
     * que el usuario escribio en Equipo o, si no, el de su perfil. null sin usuario, sin correo o con un correo que no sirve.
     */
    fun replyTo(tenant: Connection, userId: java.util.UUID?): String? {
        if (userId == null) return null
        val own = com.ideasdeveloper.bms.modules.crm.people.CrmNotify.userSettings(tenant)[userId]?.email?.trim().orEmpty()
        val address = own.ifEmpty {
            tenant.prepareStatement("SELECT email FROM application_users WHERE id = ?").use { query ->
                query.setObject(1, userId)
                query.executeQuery().use { rows -> if (rows.next()) rows.getString(1)?.trim().orEmpty() else "" }
            }
        }
        return address.takeIf { com.ideasdeveloper.bms.modules.crm.people.CrmContacts.isEmail(it) }
    }

    // ---- Settings ----

    fun load(tenant: Connection): CrmMailSettings = tenant.prepareStatement(
        """
        SELECT imap_enabled, imap_host, imap_port, imap_username, imap_password, imap_folder, imap_ssl,
               imap_uid_validity, imap_last_uid, imap_checked_at, imap_last_error
        FROM crm_mail_settings WHERE id = 1
        """.trimIndent()
    ).use { query ->
        query.executeQuery().use { rows ->
            rows.next()
            CrmMailSettings(
                rows.getBoolean(1), rows.getString(2), rows.getInt(3), rows.getString(4), CrmSecrets.open(tenant, rows.getString(5)), rows.getString(6), rows.getBoolean(7),
                rows.getObject(8) as Long?, rows.getLong(9), rows.getTimestamp(10)?.toInstant(), rows.getString(11),
            )
        }
    }

    fun toFormValues(settings: CrmMailSettings): Map<String, String> = mapOf(
        "imapEnabled" to settings.imapEnabled.toString(),
        "imapHost" to settings.imapHost.orEmpty(),
        "imapPort" to settings.imapPort.toString(),
        "imapUsername" to settings.imapUsername.orEmpty(),
        "imapPassword" to masked(settings.imapPassword),
        "imapFolder" to settings.imapFolder,
        "imapSsl" to settings.imapSsl.toString(),
    )

    private fun masked(secret: String?) = CrmSecrets.mask(secret)

    /** Applies the mail form; a blank or masked password keeps the saved one. */
    fun merge(current: CrmMailSettings, values: Map<String, String>): CrmMailSettings {
        fun text(key: String) = values[key]?.trim()?.takeIf { it.isNotEmpty() }
        fun secret(key: String, saved: String?) = values[key]?.takeIf { it.isNotBlank() && !CrmSecrets.isPlaceholder(it) } ?: saved
        fun port(key: String, label: String) = values[key].orEmpty().trim().toIntOrNull()?.takeIf { it in 1..65535 }
            ?: throw CrmValidationException(tr("{0} debe ser un numero entre 1 y 65535.", label))
        val merged = current.copy(
            imapEnabled = values["imapEnabled"] == "true",
            imapHost = text("imapHost"),
            imapPort = port("imapPort", tr("El puerto IMAP")),
            imapUsername = text("imapUsername"),
            imapPassword = secret("imapPassword", current.imapPassword),
            imapFolder = text("imapFolder") ?: "INBOX",
            imapSsl = values["imapSsl"] == "true",
        )
        // El servidor de correo lo escribe el usuario: puerto de correo y host publico (evita SSRF hacia la red interna).
        if (merged.imapEnabled) checkMailHost(merged.imapHost, merged.imapPort)
        if (merged.imapEnabled && (merged.imapHost == null || merged.imapUsername == null || merged.imapPassword.isNullOrBlank())) {
            throw CrmValidationException(tr("Para leer el correo escribe el servidor IMAP, el usuario y la contrasena."))
        }
        // Another mailbox starts from its newest message instead of importing the whole inbox.
        val sameMailbox = merged.imapHost == current.imapHost && merged.imapUsername == current.imapUsername && merged.imapFolder == current.imapFolder
        return if (sameMailbox) merged else merged.copy(imapUidValidity = null, imapLastUid = 0)
    }

    private fun checkMailHost(host: String?, port: Int) {
        if (host == null) return // Los campos obligatorios se validan despues con su propio mensaje.
        try {
            MailHostGuard.check(host, port)
        } catch (failure: MailException) {
            throw CrmValidationException(failure.message.orEmpty())
        }
    }

    private val MailLabels = linkedMapOf(
        "imapEnabled" to "Lectura de correo activada", "imapHost" to "Servidor IMAP", "imapPort" to "Puerto IMAP", "imapUsername" to "Usuario IMAP",
        "imapPassword" to "Contrasena IMAP", "imapFolder" to "Carpeta", "imapSsl" to "SSL",
    )

    private fun mailValues(settings: CrmMailSettings) = mapOf(
        "imapEnabled" to settings.imapEnabled, "imapHost" to settings.imapHost, "imapPort" to settings.imapPort, "imapUsername" to settings.imapUsername,
        // Only whether the secret changed is compared and stored (the diff masks it).
        "imapPassword" to settings.imapPassword, "imapFolder" to settings.imapFolder, "imapSsl" to settings.imapSsl,
    )

    fun save(tenant: Connection, settings: CrmMailSettings, actor: com.ideasdeveloper.bms.server.activity.ActivityActor) = CrmAudit.atomically(tenant) {
        val before = load(tenant)
        tenant.prepareStatement(
            """
            UPDATE crm_mail_settings SET imap_enabled = ?, imap_host = ?, imap_port = ?, imap_username = ?, imap_password = ?, imap_folder = ?,
                imap_ssl = ?, imap_uid_validity = ?, imap_last_uid = ?, updated_at = CURRENT_TIMESTAMP
            WHERE id = 1
            """.trimIndent()
        ).use { update ->
            update.setBoolean(1, settings.imapEnabled)
            update.setString(2, settings.imapHost)
            update.setInt(3, settings.imapPort)
            update.setString(4, settings.imapUsername)
            update.setString(5, CrmSecrets.seal(tenant, settings.imapPassword))
            update.setString(6, settings.imapFolder)
            update.setBoolean(7, settings.imapSsl)
            update.setObject(8, settings.imapUidValidity)
            update.setLong(9, settings.imapLastUid)
            update.executeUpdate()
        }
        CrmAudit.settingsChanged(
            tenant, actor, "Correo", "Cambio la lectura de correo del CRM (IMAP).", mailValues(before), mailValues(settings), MailLabels, secrets = setOf("imapPassword"),
        )
    }

    // ---- Templates ----

    fun templates(tenant: Connection): List<CrmTemplate> =
        tenant.prepareStatement("SELECT id, name, subject, body, base_language, translate FROM crm_email_templates ORDER BY name").use { query ->
            query.executeQuery().use { rows ->
                buildList { while (rows.next()) add(CrmTemplate(rows.getObject(1, UUID::class.java), rows.getString(2), rows.getString(3), rows.getString(4), rows.getString(5), rows.getBoolean(6))) }
            }
        }

    private val TemplateLabels = linkedMapOf("name" to "Nombre", "subject" to "Asunto", "body" to "Contenido", "baseLanguage" to "Idioma base", "translate" to "Traducir segun el huesped")

    private fun templateValues(template: CrmTemplate) = mapOf(
        "name" to template.name, "subject" to template.subject, "body" to template.body, "baseLanguage" to template.baseLanguage, "translate" to template.translate,
    )

    fun saveTemplate(tenant: Connection, id: UUID?, values: Map<String, String>, actor: com.ideasdeveloper.bms.server.activity.ActivityActor): String = CrmAudit.atomically(tenant) {
        val name = values["name"].orEmpty().trim()
        val subject = values["subject"].orEmpty().trim()
        val body = values["body"].orEmpty()
        if (name.isEmpty() || name.length > 80) throw CrmValidationException(tr("El nombre de la plantilla debe tener entre 1 y 80 caracteres."))
        if (subject.isEmpty() || subject.length > 300) throw CrmValidationException(tr("El asunto debe tener entre 1 y 300 caracteres."))
        if (body.isBlank() || body.length > 50000) throw CrmValidationException(tr("Escribe el contenido del correo (hasta 50000 caracteres)."))
        val baseLanguage = values["baseLanguage"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (baseLanguage != null && !CrmTranslate.isLanguageCode(baseLanguage)) throw CrmValidationException(tr("El idioma base debe ser un codigo como es o en."))
        unknownPlaceholders(subject + body, CrmFields.all(tenant).map { it.key }.toSet(), CrmImportTargets.customerFields(tenant).map { it.key }.toSet()).takeIf { it.isNotEmpty() }?.let {
            throw CrmValidationException(tr("Variables desconocidas: {0}.", it.joinToString { name -> "{$name}" }))
        }
        val existing = templates(tenant)
        if (existing.any { it.name.equals(name, ignoreCase = true) && it.id != id }) throw CrmValidationException(tr("Ya existe la plantilla {0}.", name))
        val current = existing.firstOrNull { it.id == id }
        val language = baseLanguage ?: current?.baseLanguage ?: "es"
        val translate = values["translate"]?.let { it == "true" } ?: current?.translate ?: false
        val sql = if (id == null) {
            "INSERT INTO crm_email_templates (name, subject, body, base_language, translate, id) VALUES (?, ?, ?, ?, ?, ?)"
        } else {
            "UPDATE crm_email_templates SET name = ?, subject = ?, body = ?, base_language = ?, translate = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?"
        }
        val savedId = id ?: UUID.randomUUID()
        tenant.prepareStatement(sql).use { statement ->
            statement.setString(1, name)
            statement.setString(2, subject)
            statement.setString(3, body)
            statement.setString(4, language)
            statement.setBoolean(5, translate)
            statement.setObject(6, savedId)
            if (statement.executeUpdate() != 1) throw CrmValidationException(tr("Esa plantilla ya no existe."))
        }
        CrmAudit.saved(
            tenant, actor, "template", savedId.toString(), name, "la plantilla de correo", current?.let(::templateValues),
            mapOf("name" to name, "subject" to subject, "body" to body, "baseLanguage" to language, "translate" to translate), TemplateLabels,
        )
        // Editing the template makes its cached translations useless.
        CrmTranslate.clearCache(tenant, savedId)
        name
    }

    fun deleteTemplate(tenant: Connection, id: UUID, actor: com.ideasdeveloper.bms.server.activity.ActivityActor): Boolean = CrmAudit.atomically(tenant) {
        templates(tenant).firstOrNull { it.id == id }?.let { old ->
            CrmAudit.removed(tenant, actor, "template", id.toString(), old.name, "la plantilla de correo", templateValues(old), TemplateLabels)
        }
        tenant.prepareStatement("DELETE FROM crm_email_templates WHERE id = ?").use { it.setObject(1, id); it.executeUpdate() == 1 }
    }

    // {nombre}, {campo:clave} (custom lead field) or {cliente:clave} (customer field of Clientes).
    val placeholder = Regex("\\{([a-z_]+(?::[A-Za-z0-9_]+)?)\\}")

    /**
     * Placeholders of [text] that do not exist. {campo:key} and {cliente:key} are known only when the key is in
     * [fieldKeys] / [customerKeys] (empty by default: every one is reported).
     */
    fun unknownPlaceholders(text: String, fieldKeys: Set<String> = emptySet(), customerKeys: Set<String> = emptySet()): Set<String> =
        placeholder.findAll(text).map { it.groupValues[1] }.filter { name ->
            when {
                name.startsWith("campo:") -> name.removePrefix("campo:") !in fieldKeys
                name.startsWith("cliente:") -> name.removePrefix("cliente:") !in customerKeys
                else -> name !in placeholders
            }
        }.toSet()

    /**
     * Fills a template. [body] is HTML written by the company; a body without tags is treated as
     * plain text (escaped, line breaks kept). Values are always HTML-escaped in the body; unknown
     * or missing values become empty.
     *
     * [plain] is for text that a company user did not write as a template: what an agent or the in-app assistant
     * typed. It is ALWAYS sent as plain text (every `<` is escaped, so an `<img src>`, a link or an invisible element
     * in it is shown as text, never sent as HTML), so the confirmation shows exactly what the recipient reads.
     */
    fun render(subject: String, body: String, values: Map<String, String>, plain: Boolean = false): CrmEmail {
        val filledSubject = placeholder.replace(subject) { values[it.groupValues[1]].orEmpty() }.replace(Regex("[\\r\\n]+"), " ").trim()
        val isHtml = !plain && Regex("<[a-zA-Z][^>]*>").containsMatchIn(body)
        val htmlBody = if (isHtml) {
            placeholder.replace(body) { escape(values[it.groupValues[1]].orEmpty()) }
        } else {
            textToHtml(placeholder.replace(body) { values[it.groupValues[1]].orEmpty() })
        }
        return CrmEmail(filledSubject, layout(htmlBody), htmlToText(htmlBody))
    }

    // A message typed by a user: plain text.
    fun plain(subject: String, text: String) = CrmEmail(subject.trim(), layout(textToHtml(text)), text.trim())

    fun escape(value: String): String = buildString {
        value.forEach { char ->
            when (char) {
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '&' -> append("&amp;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(char)
            }
        }
    }

    fun textToHtml(text: String): String =
        text.trim().split(Regex("\\n\\s*\\n")).joinToString("") { paragraph -> "<p>${escape(paragraph.trim()).replace("\n", "<br>")}</p>" }

    fun htmlToText(html: String): String = html
        .replace(Regex("(?i)<br\\s*/?>"), "\n")
        .replace(Regex("(?i)</(p|div|h[1-6]|li|tr)>"), "\n")
        .replace(Regex("<[^>]+>"), "")
        .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")
        .lines().joinToString("\n") { it.trim() }
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()

    private fun layout(content: String) = """
        <!doctype html><html><body style="margin:0;padding:24px;background:#f4f5f7;font-family:Arial,Helvetica,sans-serif;color:#1f2328;">
        <div style="max-width:600px;margin:0 auto;background:#ffffff;border-radius:12px;padding:28px;line-height:1.5;font-size:15px;">$content</div>
        </body></html>
    """.trimIndent()

    // ---- IMAP ----

    data class InboundEmail(val fromEmail: String, val fromName: String, val subject: String, val text: String, val messageId: String?, val sentAt: Instant?)

    /**
     * Reads up to [limit] new messages of the mailbox, oldest first, and hands each one to [handle].
     * The first read of a mailbox only records where it stands, so old mail is not imported.
     * Returns the new UIDVALIDITY and last UID to save.
     */
    fun poll(settings: CrmMailSettings, limit: Int, ownFrom: String? = null, handle: (InboundEmail) -> Unit): Pair<Long, Long> {
        val properties = Properties().apply {
            put("mail.imap.connectiontimeout", "10000")
            put("mail.imap.timeout", "20000")
            put("mail.imaps.connectiontimeout", "10000")
            put("mail.imaps.timeout", "20000")
            put("mail.imaps.ssl.checkserveridentity", "true")
        }
        // Se vuelve a validar justo antes de conectar (el nombre pudo cambiar de destino desde que se guardo).
        MailHostGuard.check(settings.imapHost.orEmpty(), settings.imapPort)
        // Se resuelve una sola vez y la conexion va a esa IP (anti DNS rebinding); el nombre original sigue para el certificado.
        val imapHost = settings.imapHost.orEmpty()
        val validated = try {
            PinnedHost.resolveValidated(imapHost)
        } catch (failure: PinnedHostException) {
            throw MailException(failure.message.orEmpty(), failure)
        }
        for (prefix in listOf("mail.imap", "mail.imaps")) {
            properties.put("$prefix.socketFactory", PinnedHost.pinnedSocketFactory(validated))
            properties.put("$prefix.ssl.socketFactory", PinnedHost.pinnedSslSocketFactory(validated, imapHost))
        }
        if (CrmSecrets.isUnreadable(settings.imapPassword)) throw MailException("La contrasena IMAP guardada no se puede leer.")
        val store = Session.getInstance(properties).getStore(if (settings.imapSsl) "imaps" else "imap")
        store.connect(settings.imapHost, settings.imapPort, settings.imapUsername, settings.imapPassword)
        try {
            val folder = store.getFolder(settings.imapFolder)
            folder.open(Folder.READ_ONLY)
            try {
                val uids = folder as UIDFolder
                val validity = uids.uidValidity
                if (settings.imapUidValidity != validity) {
                    // New mailbox (or the server renumbered it): continue from its newest message.
                    return validity to (uids.uidNext - 1).coerceAtLeast(0)
                }
                val own = setOfNotNull(settings.imapUsername?.lowercase(), ownFrom?.lowercase())
                var last = settings.imapLastUid
                uids.getMessagesByUID(settings.imapLastUid + 1, UIDFolder.LASTUID)
                    .filter { uids.getUID(it) > settings.imapLastUid }
                    .take(limit)
                    .forEach { message ->
                        val uid = uids.getUID(message)
                        val from = (message.from?.firstOrNull() as? InternetAddress)
                        val email = from?.address?.lowercase().orEmpty()
                        if (email.isNotEmpty() && email !in own) {
                            handle(
                                InboundEmail(
                                    fromEmail = email,
                                    fromName = from?.personal?.trim().orEmpty(),
                                    subject = message.subject.orEmpty().take(300),
                                    text = bodyText(message).take(20000),
                                    messageId = message.getHeader("Message-ID")?.firstOrNull()?.take(300),
                                    sentAt = message.sentDate?.toInstant(),
                                ),
                            )
                        }
                        last = uid
                    }
                return validity to last
            } finally {
                folder.close(false)
            }
        } finally {
            store.close()
        }
    }

    fun recordPoll(tenant: Connection, validity: Long?, lastUid: Long?, error: String) {
        tenant.prepareStatement(
            """
            UPDATE crm_mail_settings SET imap_uid_validity = COALESCE(?, imap_uid_validity), imap_last_uid = COALESCE(?, imap_last_uid),
                imap_checked_at = CURRENT_TIMESTAMP, imap_last_error = ?
            WHERE id = 1
            """.trimIndent()
        ).use { update ->
            update.setObject(1, validity)
            update.setObject(2, lastUid)
            // Mensaje generico: el detalle de la conexion (hosts, puertos, respuestas) no se muestra al usuario.
            update.setString(3, if (error.isBlank()) "" else "No se pudo leer el buzon. Revisa el servidor, el puerto y las credenciales IMAP.")
            update.executeUpdate()
        }
    }

    // Plain text of a message: its text/plain part, or the HTML part without tags.
    private fun bodyText(part: Part): String {
        if (part.isMimeType("text/plain")) return part.content.toString()
        if (part.isMimeType("text/html")) return htmlToText(part.content.toString())
        if (part.isMimeType("multipart/*")) {
            val multipart = part.content as Multipart
            val parts = (0 until multipart.count).map { multipart.getBodyPart(it) }
            parts.firstOrNull { it.isMimeType("text/plain") && it.disposition == null }?.let { return it.content.toString() }
            parts.forEach { child -> bodyText(child).takeIf { it.isNotBlank() }?.let { return it } }
        }
        return ""
    }

    // Quoted history of a reply is cut so the conversation shows only the new text.
    fun withoutQuote(text: String): String {
        val lines = text.lines()
        val cut = lines.indexOfFirst { line ->
            line.startsWith(">") || Regex("^(On|El) .+(wrote|escribi[oó]):\\s*$").matches(line.trim()) || line.trim() == "-----Original Message-----"
        }
        return (if (cut > 0) lines.take(cut) else lines).joinToString("\n").trim()
    }
}
