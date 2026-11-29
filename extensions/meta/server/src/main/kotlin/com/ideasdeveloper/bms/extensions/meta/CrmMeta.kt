package com.ideasdeveloper.bms.extensions.meta

import com.ideasdeveloper.bms.modules.crm.api.CrmAudit
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensions
import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.api.CrmInbound
import com.ideasdeveloper.bms.modules.crm.api.CrmIntakeResult
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.extensions.ExtensionStatus
import com.ideasdeveloper.bms.server.i18n.tr
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Cliente y logica de Meta (WhatsApp, Messenger e Instagram): ajustes y registro en las tablas ext_meta__*, webhook, Graph API y envios.
 * Los modelos estan en MetaModels.kt; los secretos se abren y sellan siempre por [CrmHost].
 */
object CrmMeta {
    internal const val GraphVersion = "v23.0"
    internal const val Graph = "https://graph.facebook.com/$GraphVersion"
    private val numericId = Regex("^[0-9]{1,64}$")
    private val json = Json { ignoreUnknownKeys = true }
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()

    const val SettingsTable = "ext_meta__settings"
    const val LogTable = "ext_meta__log"

    // Lo que se ve mientras no hay fila (extension recien instalada o sin datos): todo apagado.
    private val Disabled = CrmMetaSettings(false, null, null, null, null, null, null, null, null, null, true)

    // ---- Settings and log ----

    /** Los ajustes con los secretos ya abiertos; sin fila, los de por defecto con Meta apagado. */
    fun load(tenant: Connection): CrmMetaSettings = tenant.prepareStatement(
        """
        SELECT enabled, app_secret, verify_token, system_token, page_id, page_name, page_token, instagram_account_id,
               waba_id, phone_number_id, record_echoes, shared_tokens, messenger_token, instagram_token, instagram_username,
               connection_mode, oauth_token, meta_user_id
        FROM $SettingsTable WHERE id = 1
        """.trimIndent()
    ).use { query ->
        query.executeQuery().use { rows ->
            if (!rows.next()) return@use Disabled
            // Secrets are stored sealed (see CrmHost.sealSecret): app secret, verify token, tokens of the system user, page, Messenger, Instagram and login.
            fun secret(index: Int) = CrmHost.openSecret(tenant, rows.getString(index))
            CrmMetaSettings(
                rows.getBoolean(1), secret(2), secret(3), secret(4), rows.getString(5), rows.getString(6),
                secret(7), rows.getString(8), rows.getString(9), rows.getString(10), rows.getBoolean(11),
                rows.getBoolean(12), secret(13), secret(14), rows.getString(15),
                rows.getString(16), secret(17), rows.getString(18),
            )
        }
    }

    private val SettingsLabels = linkedMapOf(
        "enabled" to "Meta activado", "connectionMode" to "Modo de conexion", "appSecret" to "App Secret", "verifyToken" to "Verify token",
        "systemToken" to "Token de WhatsApp", "pageId" to "Pagina de Facebook", "pageName" to "Nombre de la pagina", "pageToken" to "Token de la pagina",
        "instagramAccountId" to "Cuenta de Instagram", "instagramUsername" to "Usuario de Instagram", "wabaId" to "WhatsApp Business Account",
        "phoneNumberId" to "Numero de WhatsApp", "recordEchoes" to "Registrar los mensajes enviados desde el telefono", "sharedTokens" to "Mismo acceso para Messenger e Instagram",
        "messengerToken" to "Token de Messenger", "instagramToken" to "Token de Instagram", "oauthToken" to "Token del inicio de sesion", "metaUserId" to "Usuario de Meta",
    )

    // Las tablas ext_meta__ solo existen donde se instalo la extension (la migracion corre por empresa); sin instalar se ve apagado y no se
    // consulta la tabla (tenant_extensions, del core, siempre existe), para no lanzar SQLException.
    private fun installed(tenant: Connection): Boolean = CrmExtensions.status(tenant, MetaExtensionId).let { it != null && it != ExtensionStatus.Removed }

    /** [load], o los ajustes apagados si la extension no esta instalada en la empresa. */
    fun loadIfInstalled(tenant: Connection): CrmMetaSettings = if (installed(tenant)) load(tenant) else Disabled

    /** [recent], o nada si la extension no esta instalada en la empresa. */
    fun recentIfInstalled(tenant: Connection): List<MetaLogEntry> = if (installed(tenant)) recent(tenant) else emptyList()

    private fun values(s: CrmMetaSettings) = mapOf(
        "enabled" to s.enabled, "connectionMode" to s.connectionMode, "appSecret" to s.appSecret, "verifyToken" to s.verifyToken, "systemToken" to s.systemToken,
        "pageId" to s.pageId, "pageName" to s.pageName, "pageToken" to s.pageToken, "instagramAccountId" to s.instagramAccountId, "instagramUsername" to s.instagramUsername,
        "wabaId" to s.wabaId, "phoneNumberId" to s.phoneNumberId, "recordEchoes" to s.recordEchoes, "sharedTokens" to s.sharedTokens, "messengerToken" to s.messengerToken,
        "instagramToken" to s.instagramToken, "oauthToken" to s.oauthToken, "metaUserId" to s.metaUserId,
    )

    private val SecretFields = setOf("appSecret", "verifyToken", "systemToken", "pageToken", "messengerToken", "instagramToken", "oauthToken")

    /** Guarda los ajustes (upsert: sin fila, la crea); los secretos se sellan. Deja en el registro de actividad lo que cambio (los secretos solo como "cambiado"). */
    fun save(tenant: Connection, settings: CrmMetaSettings, actor: ActivityActor) = CrmAudit.atomically(tenant) {
        val before = load(tenant)
        write(tenant, settings)
        CrmAudit.settingsChanged(tenant, actor, "Meta", "Cambio los ajustes de Meta (WhatsApp, Messenger e Instagram).", values(before), values(settings), SettingsLabels, SecretFields)
    }

    private fun write(tenant: Connection, settings: CrmMetaSettings) {
        tenant.prepareStatement(
            """
            INSERT INTO $SettingsTable (id, enabled, app_secret, verify_token, system_token, page_id, page_name,
                page_token, instagram_account_id, waba_id, phone_number_id, record_echoes, shared_tokens,
                messenger_token, instagram_token, instagram_username, connection_mode, oauth_token, meta_user_id)
            VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (id) DO UPDATE SET enabled = EXCLUDED.enabled, app_secret = EXCLUDED.app_secret, verify_token = EXCLUDED.verify_token,
                system_token = EXCLUDED.system_token, page_id = EXCLUDED.page_id, page_name = EXCLUDED.page_name,
                page_token = EXCLUDED.page_token, instagram_account_id = EXCLUDED.instagram_account_id, waba_id = EXCLUDED.waba_id,
                phone_number_id = EXCLUDED.phone_number_id, record_echoes = EXCLUDED.record_echoes, shared_tokens = EXCLUDED.shared_tokens,
                messenger_token = EXCLUDED.messenger_token, instagram_token = EXCLUDED.instagram_token,
                instagram_username = EXCLUDED.instagram_username, connection_mode = EXCLUDED.connection_mode,
                oauth_token = EXCLUDED.oauth_token, meta_user_id = EXCLUDED.meta_user_id, updated_at = CURRENT_TIMESTAMP
            """.trimIndent()
        ).use { update ->
            update.setBoolean(1, settings.enabled)
            update.setString(2, CrmHost.sealSecret(tenant, settings.appSecret))
            update.setString(3, CrmHost.sealSecret(tenant, settings.verifyToken))
            update.setString(4, CrmHost.sealSecret(tenant, settings.systemToken))
            update.setString(5, settings.pageId)
            update.setString(6, settings.pageName)
            update.setString(7, CrmHost.sealSecret(tenant, settings.pageToken))
            update.setString(8, settings.instagramAccountId)
            update.setString(9, settings.wabaId)
            update.setString(10, settings.phoneNumberId)
            update.setBoolean(11, settings.recordEchoes)
            update.setBoolean(12, settings.sharedTokens)
            update.setString(13, CrmHost.sealSecret(tenant, settings.messengerToken))
            update.setString(14, CrmHost.sealSecret(tenant, settings.instagramToken))
            update.setString(15, settings.instagramUsername)
            update.setString(16, settings.connectionMode)
            update.setString(17, CrmHost.sealSecret(tenant, settings.oauthToken))
            update.setString(18, settings.metaUserId)
            update.executeUpdate()
        }
    }

    fun toFormValues(settings: CrmMetaSettings): Map<String, String> = mapOf(
        "enabled" to settings.enabled.toString(),
        "appSecret" to mask(settings.appSecret),
        "verifyToken" to verifyShown(settings.verifyToken),
        "systemToken" to mask(settings.systemToken),
        "pageId" to settings.pageId.orEmpty(),
        "wabaId" to settings.wabaId.orEmpty(),
        "phoneNumberId" to settings.phoneNumberId.orEmpty(),
        "recordEchoes" to settings.recordEchoes.toString(),
        "sharedTokens" to settings.sharedTokens.toString(),
        "messengerToken" to mask(settings.messengerToken),
        "instagramToken" to mask(settings.instagramToken),
        // Read only: what saving connected.
        "pageName" to settings.pageName.orEmpty().ifEmpty { if (settings.sharedTokens) tr("Sin conectar") else tr("Token propio") },
        "instagramAccount" to (settings.instagramUsername?.let { "@$it" } ?: settings.instagramAccountId ?: tr("Sin cuenta vinculada")),
    )

    private fun mask(secret: String?) = CrmHost.maskSecret(secret)

    private fun verifyShown(token: String?) = if (CrmHost.isSecretUnreadable(token)) CrmHost.UnreadableSecretText else token.orEmpty()

    /** Applies the Meta form; blank or masked secrets keep the saved ones. */
    fun merge(current: CrmMetaSettings, values: Map<String, String>): CrmMetaSettings {
        fun secret(key: String, saved: String?) = values[key]?.trim()?.takeIf { it.isNotEmpty() && !CrmHost.isSecretPlaceholder(it) } ?: saved
        fun id(key: String, label: String): String? {
            val value = values[key].orEmpty().trim().ifEmpty { return null }
            if (!numericId.matches(value)) throw CrmValidationException(tr("{0} solo lleva numeros.", label))
            return value
        }
        // The verify token is shown, but one that cannot be read is kept as it is (never replaced by the notice).
        val verify = values["verifyToken"].orEmpty().trim().ifEmpty { null }.let { if (CrmHost.isSecretPlaceholder(it)) current.verifyToken else it }
        if (verify != null && !CrmHost.isSecretUnreadable(verify) && !verify.matches(Regex("^[A-Za-z0-9_.-]{8,100}$"))) {
            throw CrmValidationException(tr("El verify token debe tener entre 8 y 100 letras, numeros, puntos, guiones o guiones bajos."))
        }
        val systemToken = secret("systemToken", current.systemToken)
        val pageId = id("pageId", tr("El ID de la pagina"))
        val shared = values["sharedTokens"]?.let { it == "true" } ?: current.sharedTokens
        val merged = current.copy(
            sharedTokens = shared,
            messengerToken = secret("messengerToken", current.messengerToken),
            instagramToken = secret("instagramToken", current.instagramToken),
            enabled = values["enabled"] == "true",
            appSecret = secret("appSecret", current.appSecret),
            verifyToken = verify,
            systemToken = systemToken,
            pageId = pageId,
            wabaId = id("wabaId", tr("El WhatsApp Business Account ID")),
            phoneNumberId = id("phoneNumberId", tr("El Phone Number ID")),
            recordEchoes = values["recordEchoes"] == "true",
        )
        if (merged.enabled && (merged.appSecret.isNullOrBlank() || merged.verifyToken == null || merged.systemToken.isNullOrBlank())) {
            throw CrmValidationException(tr("Para activar Meta escribe el App Secret, el verify token y el token del usuario del sistema."))
        }
        // Another token or page, or switching shared tokens, reads the page and its Instagram account again.
        val reconnect = systemToken != current.systemToken || pageId != current.pageId || shared != current.sharedTokens ||
            (!shared && merged.instagramToken != current.instagramToken)
        return if (reconnect) merged.copy(pageToken = null, pageName = null, instagramAccountId = null, instagramUsername = null) else merged
    }

    // Rechazos que cualquiera puede provocar sin credenciales: se escriben como mucho una vez por minuto y empresa, para que un flood no llene la base ni borre los eventos utiles.
    private val unauthenticatedEvents = setOf("verificacion_rechazada", "firma_rechazada")
    private const val RejectionIntervalMillis = 60_000L
    private const val MaxTrackedKeys = 2_000
    private val lastRejection = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** True si ese rechazo ya se anoto hace menos de un minuto para esa clave (empresa + evento). Acotado en memoria. */
    fun rejectionThrottled(key: String, nowMillis: Long = System.currentTimeMillis()): Boolean {
        if (lastRejection.size >= MaxTrackedKeys) lastRejection.entries.removeIf { nowMillis - it.value >= RejectionIntervalMillis }
        if (lastRejection.size >= MaxTrackedKeys) return true
        var allowed = false
        lastRejection.compute(key) { _, last -> if (last == null || nowMillis - last >= RejectionIntervalMillis) { allowed = true; nowMillis } else last }
        return !allowed
    }

    fun log(tenant: Connection, event: String, detail: String = "") {
        if (event in unauthenticatedEvents && rejectionThrottled("${runCatching { tenant.catalog }.getOrNull()}|$event")) return
        tenant.prepareStatement("INSERT INTO $LogTable (id, event, detail) VALUES (?, ?, ?)").use { insert ->
            insert.setObject(1, UUID.randomUUID())
            insert.setString(2, event.take(40))
            insert.setString(3, detail.take(300))
            insert.executeUpdate()
        }
        tenant.prepareStatement("DELETE FROM $LogTable WHERE id NOT IN (SELECT id FROM $LogTable ORDER BY created_at DESC LIMIT 30)").use { it.executeUpdate() }
    }

    fun recent(tenant: Connection): List<MetaLogEntry> =
        tenant.prepareStatement("SELECT event, detail, created_at FROM $LogTable ORDER BY created_at DESC LIMIT 30").use { query ->
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(MetaLogEntry(rows.getString(1), rows.getString(2), rows.getTimestamp(3).toInstant())) } }
        }

    // ---- Webhook ----

    /** GET verification: the challenge to answer, or null when the token does not match. */
    fun verify(settings: CrmMetaSettings, mode: String?, token: String?, challenge: String?): String? {
        val expected = settings.verifyToken?.takeUnless { CrmHost.isSecretUnreadable(it) } ?: return null
        if (mode != "subscribe" || token == null || challenge == null || !challenge.matches(Regex("^[A-Za-z0-9_-]{1,255}$"))) return null
        return if (MessageDigest.isEqual(expected.toByteArray(), token.toByteArray())) challenge else null
    }

    /** X-Hub-Signature-256 = "sha256=" + HMAC-SHA256(raw body, App Secret), compared in constant time. */
    fun validSignature(appSecret: String?, header: String?, body: ByteArray): Boolean {
        if (appSecret.isNullOrBlank() || CrmHost.isSecretUnreadable(appSecret) || header == null || !header.startsWith("sha256=")) return false
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(appSecret.toByteArray(Charsets.UTF_8), "HmacSHA256")) }
        val expected = mac.doFinal(body).joinToString("") { "%02x".format(it) }
        return MessageDigest.isEqual(expected.toByteArray(), header.removePrefix("sha256=").lowercase().toByteArray())
    }

    private fun JsonElement?.obj() = this as? JsonObject
    private fun JsonElement?.arr() = (this as? JsonArray).orEmpty()
    private fun JsonElement?.str() = (this as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    private fun JsonElement?.truthy() = (this as? JsonPrimitive)?.let { it.booleanOrNull ?: (it.contentOrNull?.isNotEmpty() == true) } == true
    private fun JsonObject.timestamp(key: String) = (this[key] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() }?.let {
        // WhatsApp sends seconds, Messenger milliseconds.
        if (it > 100_000_000_000L) Instant.ofEpochMilli(it) else Instant.ofEpochSecond(it)
    }

    /** Readable text of any WhatsApp message; "" for reactions, system and unsupported messages. */
    fun whatsAppText(message: JsonObject): String {
        val type = message["type"].str()
        return when (type) {
            "text" -> message["text"].obj()?.get("body").str()
            "button" -> message["button"].obj()?.get("text").str()
            "interactive" -> message["interactive"].obj()?.let { it["button_reply"].obj()?.get("title").str().ifEmpty { it["list_reply"].obj()?.get("title").str() } }.orEmpty()
            "image", "video", "document", "audio", "sticker" -> {
                val label = mapOf("image" to "Imagen", "video" to "Video", "document" to "Documento", "audio" to "Audio", "sticker" to "Sticker").getValue(type)
                val media = message[type].obj()
                val name = media?.get("filename").str()
                "[$label de WhatsApp${if (name.isNotEmpty()) ": $name" else ""}] ${media?.get("caption").str()}".trim()
            }
            "location" -> message["location"].obj()?.let { location ->
                val name = location["name"].str()
                "[Ubicacion: ${location["latitude"].str()}, ${location["longitude"].str()}${if (name.isNotEmpty()) " - $name" else ""}]"
            }.orEmpty()
            "contacts" -> "[Contacto compartido por WhatsApp]"
            "reaction", "unsupported", "system", "" -> ""
            else -> "[Mensaje de WhatsApp: $type]"
        }
    }

    /**
     * Events of a webhook body: WhatsApp messages and echoes (object whatsapp_business_account) and
     * Messenger / Instagram messages (object page / instagram, in messaging, standby or changes).
     * Echoes of the page, deleted and unsupported messages and the company's own Instagram account
     * are dropped.
     */
    fun parse(body: String, ownInstagramId: String?): List<MetaEvent> {
        var payload = runCatching { json.parseToJsonElement(body) }.getOrNull().obj() ?: return emptyList()
        // Some Meta tests send {"field":"messages","value":{...}} without the envelope.
        if (payload["field"].str() == "messages" && payload["value"] is JsonObject) {
            payload = buildJsonObject {
                put("object", "page")
                put("entry", JsonArray(listOf(JsonObject(mapOf("changes" to JsonArray(listOf(payload)))))))
            }
        }
        val events = mutableListOf<MetaEvent>()
        when (val kind = payload["object"].str()) {
            "whatsapp_business_account" -> payload["entry"].arr().forEach { entry ->
                entry.obj()?.get("changes").arr().mapNotNull { it.obj() }.forEach { change ->
                    val value = change["value"].obj() ?: return@forEach
                    val number = value["metadata"].obj()?.get("phone_number_id").str()
                    when (change["field"].str()) {
                        "messages" -> {
                            val names = value["contacts"].arr().mapNotNull { it.obj() }.associate { it["wa_id"].str() to it["profile"].obj()?.get("name").str() }
                            value["messages"].arr().mapNotNull { it.obj() }.forEach { message ->
                                val from = message["from"].str().filter { it.isDigit() }
                                val text = whatsAppText(message)
                                if (from.isNotEmpty() && text.isNotEmpty()) {
                                    events += MetaEvent.WhatsAppMessage(number, from, names[from].orEmpty(), message["id"].str(), text, message.timestamp("timestamp"))
                                }
                            }
                        }
                        "smb_message_echoes" -> value["message_echoes"].arr().mapNotNull { it.obj() }.forEach { echo ->
                            val to = echo["to"].str().filter { it.isDigit() }
                            val text = whatsAppText(echo)
                            if (to.isNotEmpty() && text.isNotEmpty()) events += MetaEvent.WhatsAppEcho(number, to, echo["id"].str(), text, echo.timestamp("timestamp"))
                        }
                    }
                }
            }
            "page", "instagram" -> {
                val platform = if (kind == "instagram") "instagram" else "messenger"
                payload["entry"].arr().mapNotNull { it.obj() }.forEach { entry ->
                    val messaging = entry["messaging"].arr() + entry["standby"].arr()
                    val changes = entry["changes"].arr().mapNotNull { it.obj() }.filter { it["field"].str() in setOf("messages", "standby") }.mapNotNull { it["value"] }
                    (messaging + changes).mapNotNull { it.obj() }.forEach { event -> pageMessage(event, platform, ownInstagramId)?.let { events += it } }
                }
            }
        }
        return events
    }

    private fun pageMessage(event: JsonObject, platform: String, ownInstagramId: String?): MetaEvent.PageMessage? {
        val message = event["message"].obj() ?: return null
        if (message["is_echo"].truthy() || message["is_deleted"].truthy() || message["is_unsupported"].truthy()) return null
        val sender = event["sender"].obj()?.get("id").str()
        if (!numericId.matches(sender)) return null
        if (platform == "instagram" && sender == ownInstagramId) return null
        val label = if (platform == "instagram") "Instagram" else "Messenger"
        var text = message["text"].str()
        if (text.isEmpty() && message["attachments"] is JsonArray) {
            val types = message["attachments"].arr().mapNotNull { it.obj()?.get("type").str().takeIf { type -> type.isNotEmpty() } }.distinct()
            text = "[Adjunto de $label: ${types.ifEmpty { listOf("archivo") }.joinToString()}]"
        }
        if (platform == "instagram" && message["reply_to"].obj()?.get("story") != null) text = "[Respuesta a una historia de Instagram] $text".trim()
        if (text.isEmpty()) return null
        return MetaEvent.PageMessage(platform, sender, message["mid"].str(), text, event.timestamp("timestamp"))
    }

    /** Stores the events of one webhook call. Returns how many messages were stored. */
    fun handle(tenant: Connection, settings: CrmMetaSettings, events: List<MetaEvent>, onNewLead: (UUID) -> Unit): Int {
        var stored = 0
        events.forEach { event ->
            when (event) {
                is MetaEvent.WhatsAppMessage -> {
                    if (!settings.phoneNumberId.isNullOrBlank() && event.phoneNumberId.isNotEmpty() && event.phoneNumberId != settings.phoneNumberId) {
                        log(tenant, "wa_ignorado", "otro numero (${event.phoneNumberId})")
                        return@forEach
                    }
                    val result = CrmHost.receive(
                        tenant,
                        CrmInbound(
                            channel = "whatsapp", name = event.name, phone = "+${event.from}", message = event.text,
                            messageId = event.id.ifEmpty { null }, source = "WhatsApp", sentAt = event.at,
                        ),
                        onNewLead = onNewLead,
                    )
                    log(tenant, "wa_${resultName(result)}", "+${event.from}")
                    if (result is CrmIntakeResult.Created || result is CrmIntakeResult.Updated) stored++
                }
                is MetaEvent.WhatsAppEcho -> {
                    if (!settings.recordEchoes) return@forEach
                    // Echoes never create leads: they join the open lead of that phone.
                    val lead = leadByPhone(tenant, "+${event.to}")
                    if (lead == null) {
                        log(tenant, "wa_eco_sin_lead", "+${event.to}")
                        return@forEach
                    }
                    CrmHost.inboxAdd(tenant, lead, "out", "whatsapp", "", event.text, event.id.ifEmpty { null }, "sent", "", null, "WhatsApp Business", ActivityActor.integration("WhatsApp Business"), event.at)
                    stored++
                }
                is MetaEvent.PageMessage -> {
                    // The name is asked to Meta only while the contact has none.
                    val name = if (CrmHost.inboxNeedsName(tenant, event.platform, event.senderId)) senderName(tenant, settings, event.senderId, event.platform) else ""
                    val result = CrmHost.receive(
                        tenant,
                        CrmInbound(
                            channel = event.platform, name = name, identity = event.senderId, message = event.text,
                            messageId = event.id.ifEmpty { null }, source = CrmHost.inboxLabel(event.platform), sentAt = event.at,
                        ),
                        onNewLead = onNewLead,
                    )
                    // A contact that wrote before Meta gave its name gets it now.
                    if (name.isNotEmpty() && result is CrmIntakeResult.Updated && CrmHost.inboxFillName(tenant, event.platform, event.senderId, name)) {
                        log(tenant, "nombre_guardado", "${event.platform} ${event.senderId}: $name")
                    }
                    log(tenant, "${event.platform}_${resultName(result)}", event.senderId)
                    if (result is CrmIntakeResult.Created || result is CrmIntakeResult.Updated) stored++
                }
            }
        }
        return stored
    }

    private fun resultName(result: CrmIntakeResult) = when (result) {
        is CrmIntakeResult.Created -> "lead_nuevo"
        is CrmIntakeResult.Updated -> "mensaje"
        CrmIntakeResult.Duplicate -> "repetido"
        is CrmIntakeResult.Blocked -> "spam"
        is CrmIntakeResult.Ignored -> "ignorado"
    }

    private fun leadByPhone(tenant: Connection, phone: String): UUID? = tenant.prepareStatement(
        """
        SELECT l.id FROM crm_leads l
        WHERE l.closed_at IS NULL AND l.customer_id IN (
            SELECT customer_id FROM crm_identities WHERE channel = 'phone' AND external_id = ?
            UNION SELECT id FROM customers WHERE primary_phone = ?
        )
        ORDER BY l.updated_at DESC LIMIT 1
        """.trimIndent()
    ).use { query ->
        query.setString(1, phone)
        query.setString(2, phone)
        query.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null }
    }

    // ---- Graph API ----

    internal fun request(url: String, token: String, method: String = "GET", body: JsonObject? = null): Pair<Int, JsonObject> {
        // Un token ilegible (cifrado que no se pudo abrir) nunca se envia a Meta.
        if (CrmHost.isSecretUnreadable(token)) return 401 to JsonObject(emptyMap())
        val builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15)).header("Authorization", "Bearer $token")
        if (body != null) builder.header("Content-Type", "application/json")
        builder.method(method, body?.let { HttpRequest.BodyPublishers.ofString(it.toString()) } ?: HttpRequest.BodyPublishers.noBody())
        val response = try {
            http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        } catch (failure: Exception) {
            throw CrmMetaException("No se pudo contactar la API de Meta.")
        }
        val parsed = runCatching { json.parseToJsonElement(response.body()) }.getOrNull().obj() ?: JsonObject(emptyMap())
        return response.statusCode() to parsed
    }

    internal fun errorCode(body: JsonObject) = body["error"].obj()?.get("code").str().toIntOrNull() ?: 0
    internal fun errorMessage(body: JsonObject) = body["error"].obj()?.get("message").str()

    /**
     * Reads the page token (it does not expire) from the system user token: the page with the
     * saved page ID, or the only page the user manages. Also reads the linked Instagram account.
     */
    fun connectPage(settings: CrmMetaSettings): CrmMetaSettings {
        if (!settings.sharedTokens) throw CrmMetaException(tr("Messenger e Instagram usan sus propios tokens: no hace falta conectar la pagina."))
        val token = settings.systemToken ?: throw CrmMetaException(tr("Guarda primero el token del usuario del sistema."))
        val (status, body) = request("$Graph/me/accounts?fields=id,name,access_token,instagram_business_account%7Bid,username%7D&limit=100", token)
        if (status != 200) throw CrmMetaException(tr("Meta rechazo la lista de paginas: {0}", graphHint(body, status)))
        val pages = body["data"].arr().mapNotNull { it.obj() }
        val page = when {
            settings.pageId != null -> pages.firstOrNull { it["id"].str() == settings.pageId }
                ?: throw CrmMetaException(tr("El token no administra la pagina {0}.", settings.pageId))
            pages.size == 1 -> pages.single()
            pages.isEmpty() -> throw CrmMetaException(tr("El token no administra ninguna pagina; asignale la pagina al usuario del sistema."))
            else -> throw CrmMetaException(tr("El token administra {0} paginas: escribe el ID de la pagina ({1}).", pages.size, pages.joinToString { "${it["name"].str()} ${it["id"].str()}" }))
        }
        val pageToken = page["access_token"].str()
        if (pageToken.isEmpty()) throw CrmMetaException(tr("Meta no devolvio el token de la pagina; revisa el permiso pages_messaging."))
        val instagram = page["instagram_business_account"].obj()
        return settings.copy(
            pageId = page["id"].str(),
            pageName = page["name"].str(),
            pageToken = pageToken,
            instagramAccountId = instagram?.get("id").str().takeIf { numericId.matches(it) },
            instagramUsername = instagram?.get("username").str().ifEmpty { null },
        )
    }

    /**
     * With its own tokens, reads the Instagram account linked to the page of the Instagram token (a
     * page token with instagram_manage_messages, as the Facebook login gives it).
     */
    fun connectInstagram(settings: CrmMetaSettings): CrmMetaSettings {
        val token = settings.channelToken("instagram") ?: throw CrmMetaException(tr("Falta el token de Instagram."))
        val (status, body) = request("$Graph/me?fields=id,name,instagram_business_account%7Bid,username%7D", token)
        if (status != 200) throw CrmMetaException(tr("Meta rechazo el token de Instagram: {0}", graphHint(body, status)))
        val instagram = body["instagram_business_account"].obj()
            ?: throw CrmMetaException(tr("El token de Instagram debe ser el token de la pagina vinculada a la cuenta de Instagram."))
        return settings.copy(
            instagramAccountId = instagram["id"].str().takeIf { numericId.matches(it) },
            instagramUsername = instagram["username"].str().ifEmpty { null },
        )
    }

    /**
     * Subscribes the Instagram account to the message events: configuring the callback URL in the
     * app is not enough for Instagram.
     */
    fun subscribeInstagram(settings: CrmMetaSettings) {
        val account = settings.instagramAccountId ?: throw CrmMetaException(tr("No hay una cuenta de Instagram vinculada a la pagina."))
        val token = settings.channelToken("instagram") ?: throw CrmMetaException(tr("Falta el token de Instagram."))
        val (status, body) = request("$Graph/$account/subscribed_apps?subscribed_fields=messages", token, "POST")
        if (status !in 200..299 || body["success"].str() != "true") {
            throw CrmMetaException(tr("Meta no activo los mensajes de Instagram: {0}", graphHint(body, status)))
        }
    }

    /**
     * Connects what the settings allow, as the plugin does when saving: the page token and its
     * Instagram account (shared tokens), the Instagram subscription and the WhatsApp Business
     * Account, choosing its number when it has only one. Saves the result; a failing step does not
     * stop the others.
     */
    fun setup(tenant: Connection, start: CrmMetaSettings, actor: ActivityActor, page: Boolean = true, whatsApp: Boolean = true): MetaSetup {
        CrmHost.extensionInactiveReason(tenant, MetaExtensionId)?.let { throw CrmMetaException(it) }
        var settings = start
        val done = mutableListOf<String>()
        val problems = mutableListOf<String>()
        var numbers = emptyList<WhatsAppNumber>()
        if (page) {
            if (settings.sharedTokens) {
                try {
                    settings = connectPage(settings)
                    log(tenant, "pagina_conectada", settings.pageName.orEmpty())
                    done += tr("Pagina {0} conectada", settings.pageName) + (if (settings.instagramAccountId == null) " " + tr("(sin Instagram vinculado)") else "")
                } catch (failure: CrmMetaException) {
                    log(tenant, "pagina_error", failure.message.orEmpty())
                    problems += tr("La pagina no se conecto: {0}", failure.message)
                }
            }
            if (!settings.sharedTokens && settings.channelToken("instagram") != null && settings.instagramAccountId == null) {
                try {
                    settings = connectInstagram(settings)
                } catch (failure: CrmMetaException) {
                    log(tenant, "instagram_error", failure.message.orEmpty())
                    problems += failure.message.orEmpty()
                }
            }
            if (settings.instagramAccountId != null && settings.channelToken("instagram") != null) {
                try {
                    subscribeInstagram(settings)
                    log(tenant, "instagram_suscrito", settings.instagramAccountId.orEmpty())
                    done += tr("Instagram {0} recibe mensajes", settings.instagramUsername?.let { "@$it" } ?: settings.instagramAccountId)
                } catch (failure: CrmMetaException) {
                    log(tenant, "instagram_error", failure.message.orEmpty())
                    problems += failure.message.orEmpty()
                }
            }
        }
        if (whatsApp && settings.wabaId != null) {
            try {
                numbers = connectWhatsApp(settings)
                log(tenant, "wa_conectado", "WABA ${settings.wabaId}, ${numbers.size} numero(s)")
                done += when {
                    settings.phoneNumberId == null && numbers.size == 1 -> {
                        settings = settings.copy(phoneNumberId = numbers.single().id)
                        tr("WhatsApp conectado con el numero {0}", numbers.single().number)
                    }
                    settings.phoneNumberId == null -> tr("App suscrita a la cuenta de WhatsApp: elige el numero del CRM")
                    else -> tr("App suscrita a la cuenta de WhatsApp")
                }
            } catch (failure: CrmMetaException) {
                log(tenant, "wa_conexion_error", failure.message.orEmpty())
                problems += tr("WhatsApp: {0}", failure.message)
            }
        }
        save(tenant, settings, actor)
        return MetaSetup(settings, done, problems, numbers)
    }

    /** Subscribes the app to the WhatsApp Business Account and lists its numbers. */
    fun connectWhatsApp(settings: CrmMetaSettings): List<WhatsAppNumber> {
        val waba = settings.wabaId ?: throw CrmMetaException(tr("Guarda primero el WhatsApp Business Account ID."))
        val token = settings.systemToken ?: throw CrmMetaException(tr("Guarda primero el token del usuario del sistema."))
        val (subStatus, subBody) = request("$Graph/$waba/subscribed_apps", token, "POST")
        if (subStatus !in 200..299 || subBody["success"].str() != "true") throw CrmMetaException(tr("Meta rechazo la suscripcion de la app: {0}", graphHint(subBody, subStatus)))
        val (status, body) = request("$Graph/$waba/phone_numbers?fields=id,display_phone_number,verified_name,status,platform_type", token)
        if (status != 200) throw CrmMetaException(tr("Meta rechazo la lista de numeros: {0}", graphHint(body, status)))
        return body["data"].arr().mapNotNull { it.obj() }.map {
            WhatsAppNumber(it["id"].str(), it["display_phone_number"].str(), it["verified_name"].str(), it["status"].str(), it["platform_type"].str())
        }.filter { numericId.matches(it.id) }
    }

    internal fun graphHint(body: JsonObject, status: Int) = when (errorCode(body)) {
        190 -> tr("el token es invalido o vencio.")
        10, 100, 200 -> tr("{0} - revisa que el usuario del sistema tenga asignados la pagina, Instagram y la cuenta de WhatsApp, con los permisos pages_messaging, instagram_manage_messages, whatsapp_business_management y whatsapp_business_messaging.", errorMessage(body))
        else -> errorMessage(body).ifEmpty { "HTTP $status" }
    }

    /**
     * Public name of a Messenger / Instagram sender ("@user" on Instagram when it has no name); "" when
     * Meta does not give it. The participants of the conversation only need the messaging permission;
     * the profile itself also needs Business Asset User Profile Access, so it is the second try.
     */
    fun senderName(tenant: Connection, settings: CrmMetaSettings, senderId: String, platform: String): String {
        val token = settings.channelToken(platform) ?: return ""
        return try {
            val query = "platform=${if (platform == "instagram") "instagram" else "messenger"}&user_id=$senderId&fields=participants"
            val (threadStatus, threads) = request("$Graph/me/conversations?$query", token)
            if (threadStatus == 200) {
                threads["data"].arr().flatMap { it.obj()?.get("participants").obj()?.get("data").arr() }.mapNotNull { it.obj() }
                    .firstOrNull { it["id"].str() == senderId }
                    ?.let { person -> person["name"].str().ifEmpty { person["username"].str().takeIf { it.isNotEmpty() }?.let { "@$it" }.orEmpty() } }
                    ?.takeIf { it.isNotEmpty() }?.let { return it.take(200) }
            }
            val fields = if (platform == "instagram") "name,username" else "first_name,last_name,name"
            val (status, body) = request("$Graph/$senderId?fields=$fields", token)
            if (status != 200) {
                log(tenant, "nombre_error", "$platform $senderId: HTTP $status codigo ${errorCode(body)} ${errorMessage(body)}")
                return ""
            }
            body["name"].str().ifEmpty { body["username"].str().takeIf { it.isNotEmpty() }?.let { "@$it" } ?: "${body["first_name"].str()} ${body["last_name"].str()}".trim() }.take(200)
        } catch (failure: CrmMetaException) {
            ""
        }
    }

    /**
     * Asks Meta the name of the Messenger and Instagram contacts that still have none (up to [limit]
     * per platform). Names already set are never replaced.
     */
    fun fillNames(tenant: Connection, settings: CrmMetaSettings, actor: ActivityActor, limit: Int = 100): MetaNameFill {
        CrmHost.extensionInactiveReason(tenant, MetaExtensionId)?.let { throw CrmMetaException(it) }
        var reviewed = 0
        var filled = 0
        listOf("messenger", "instagram").filter { settings.channelToken(it) != null }.forEach { platform ->
            CrmHost.inboxUnnamedIdentities(tenant, platform, limit).forEach { senderId ->
                reviewed++
                val name = senderName(tenant, settings, senderId, platform)
                if (name.isNotEmpty() && CrmHost.inboxFillName(tenant, platform, senderId, name, actor)) {
                    filled++
                    log(tenant, "nombre_guardado", "$platform $senderId: $name")
                }
            }
        }
        return MetaNameFill(reviewed, filled, reviewed - filled)
    }

    /** Sends a WhatsApp text; returns the wamid. Meta errors become clear messages for the agent. */
    fun sendWhatsApp(settings: CrmMetaSettings, toDigits: String, text: String): String {
        val body = buildJsonObject {
            put("messaging_product", "whatsapp")
            put("recipient_type", "individual")
            put("to", toDigits)
            put("type", "text")
            putJsonObject("text") {
                put("preview_url", false)
                put("body", text.take(4096))
            }
        }
        val (status, response) = request("$Graph/${settings.phoneNumberId}/messages", settings.systemToken.orEmpty(), "POST", body)
        response["messages"].arr().firstOrNull().obj()?.get("id").str().takeIf { status in 200..299 && it.isNotEmpty() }?.let { return it }
        throw CrmMetaException(
            when (errorCode(response)) {
                131047 -> tr("Pasaron mas de 24 horas desde el ultimo mensaje del cliente: WhatsApp solo permite una plantilla aprobada. Responde desde la app de WhatsApp Business o espera a que escriba.")
                131026 -> tr("El numero del lead no puede recibir este mensaje (puede que no tenga WhatsApp).")
                131030 -> tr("El numero del lead no esta permitido para esta cuenta de WhatsApp.")
                190 -> tr("El token de Meta Business es invalido o vencio; actualizalo en Integraciones.")
                10, 200 -> tr("El token no tiene permiso para enviar mensajes desde este numero.")
                else -> tr("WhatsApp rechazo el mensaje: {0}", errorMessage(response).ifEmpty { "HTTP $status" })
            },
        )
    }

    // Splits a text in parts of up to [limit] characters, cutting at a line break or space when possible.
    fun split(text: String, limit: Int): List<String> {
        val parts = mutableListOf<String>()
        var rest = text.trim()
        while (rest.length > limit) {
            val chunk = rest.take(limit)
            val cut = maxOf(chunk.lastIndexOf('\n'), chunk.lastIndexOf(' ')).takeIf { it >= limit / 2 } ?: limit
            parts += rest.take(cut).trimEnd()
            rest = rest.drop(cut).trimStart()
        }
        if (rest.isNotEmpty()) parts += rest
        return parts
    }

    /**
     * Sends a Messenger or Instagram text with the Send API (2000 / 1000 characters per part). When
     * another app (Business Suite inbox) controls the thread, takes control once and retries.
     */
    fun sendPage(settings: CrmMetaSettings, recipient: String, text: String, platform: String): String {
        val instagram = platform == "instagram"
        val label = if (instagram) "Instagram" else "Messenger"
        val token = settings.channelToken(platform)
            ?: throw CrmMetaException(if (settings.sharedTokens) tr("Conecta la pagina de Facebook en Integraciones.") else tr("Escribe el token de {0} en Integraciones.", label))
        // Both reply as the page (Facebook login); Instagram messages are signed with the same App Secret.
        val base = "$Graph/me"
        var first = ""
        var tookControl = false
        split(text, if (instagram) 1000 else 2000).forEachIndexed { index, part ->
            val payload = buildJsonObject {
                putJsonObject("recipient") { put("id", recipient) }
                put("messaging_type", "RESPONSE")
                putJsonObject("message") { put("text", part) }
            }
            var (status, body) = request("$base/messages", token, "POST", payload)
            if (!instagram && !tookControl && controlledElsewhere(body)) {
                tookControl = true
                val (takeStatus, takeBody) = request("$base/take_thread_control", token, "POST", buildJsonObject {
                    putJsonObject("recipient") { put("id", recipient) }
                    put("metadata", "Respuesta desde el CRM")
                })
                if (takeStatus !in 200..299 || takeBody["success"].str() != "true") {
                    throw CrmMetaException(tr("Otra app (la bandeja o las automatizaciones de Meta Business Suite) controla esta conversacion y no se pudo tomar el control. Configura esta app como principal de la pagina en el enrutamiento de conversaciones o responde desde Business Suite."))
                }
                val retry = request("$base/messages", token, "POST", payload)
                status = retry.first
                body = retry.second
            }
            val id = body["message_id"].str()
            if (status !in 200..299 || id.isEmpty()) {
                val subcode = body["error"].obj()?.get("error_subcode").str().toIntOrNull() ?: 0
                val detail = errorMessage(body)
                val reason = when {
                    subcode == 2018278 || subcode == 2534022 -> tr("Pasaron mas de 24 horas desde el ultimo mensaje del cliente: {0} no permite responder desde el CRM. Contestale desde Meta Business Suite.", label)
                    errorCode(body) == 551 || subcode == 1545041 -> tr("Esta persona no esta disponible en {0} en este momento.", label)
                    errorCode(body) == 190 -> if (settings.sharedTokens) tr("El token de la pagina es invalido o vencio; guarda de nuevo Meta en Integraciones para obtenerlo otra vez.") else tr("El token de {0} es invalido o vencio; actualizalo en Integraciones.", label)
                    controlledElsewhere(body) -> tr("Otra app de Meta sigue controlando esta conversacion. Responde desde Business Suite o configura esta app como principal de la pagina.")
                    errorCode(body) in setOf(10, 200, 230) -> tr("Meta no permitio enviar el mensaje{0}.", if (detail.isNotEmpty()) tr(": {0}", detail) else "") + " " +
                        if (instagram) tr("Revisa que el token tenga instagram_manage_messages y que Instagram permita el acceso a los mensajes.") else tr("Revisa que el token de la pagina tenga el permiso pages_messaging.")
                    else -> tr("{0} rechazo el mensaje: {1}", label, detail.ifEmpty { "HTTP $status" })
                }
                throw CrmMetaException(if (index > 0) tr("{0} Las primeras partes del mensaje si se enviaron.", reason) else reason)
            }
            if (first.isEmpty()) first = id
        }
        return first
    }

    // Another app (the Business Suite inbox or its automations) controls the Messenger thread.
    private fun controlledElsewhere(body: JsonObject) = errorCode(body) == 10 &&
        (body["error"].obj()?.get("error_subcode").str() == "2018300" || errorMessage(body).contains("controlling this thread", ignoreCase = true))
}
