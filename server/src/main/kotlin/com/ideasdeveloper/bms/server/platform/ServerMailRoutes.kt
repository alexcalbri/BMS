package com.ideasdeveloper.bms.server.platform

import com.ideasdeveloper.bms.server.admins.ServerActor
import com.ideasdeveloper.bms.server.admins.ServerActorResolver
import com.ideasdeveloper.bms.server.admins.serverActor
import com.ideasdeveloper.bms.server.company.api.CompanyErrorResponse
import com.ideasdeveloper.bms.server.company.application.ProvisioningAudit
import com.ideasdeveloper.bms.server.company.application.auditDetails
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.mail.LocalRelayFrom
import com.ideasdeveloper.bms.server.mail.MailException
import com.ideasdeveloper.bms.server.mail.MailLimitException
import com.ideasdeveloper.bms.server.mail.MailSender
import com.ideasdeveloper.bms.server.mail.SmtpSettings
import com.ideasdeveloper.bms.server.viewas.ViewAsContext
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import jakarta.mail.internet.InternetAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

// Estado del correo del servidor y su correo de prueba (GET /server/mail y POST /server/mail/test), con el permiso de ajustes del servidor.

private val log = LoggerFactory.getLogger("ServerMailRoutes")

// ── Respuestas ──

/** Lo que `scripts/ubuntu/mail-relay.sh` deja en /var/lib/bms-status/mail.json, ya validado: solo palabras fijas y numeros. */
@Serializable
data class ServerMailStatus(
    val checkedAt: String,
    val mode: String,
    val from: String,
    val selector: String,
    val spf: String,
    val dkim: String,
    val dmarc: String,
    val ptr: String,
    val port25: String,
    val queue: Int,
    val bounced24h: Int,
)

/** [mode] "external" (SMTP_*), "local" (correo propio del servidor) o "none"; [status] es el de mail.json, o null si no existe o no se entiende. */
@Serializable
data class ServerMailResponse(val mode: String, val from: String, val status: ServerMailStatus?)

/** Resultado del correo de prueba; [message] es una frase fija del catalogo. */
@Serializable
data class ServerMailTestResponse(val ok: Boolean, val message: String)

// ── Servicio ──

/**
 * Lo que necesitan las rutas del correo del servidor. [settings] es el SMTP resuelto al arrancar (nunca se devuelve su host, usuario ni
 * contrasena); [emailOf] da el correo de la cuenta de quien actua; [record] deja la prueba en la auditoria sin direcciones.
 */
class ServerMailAdmin(
    private val settings: SmtpSettings?,
    private val statusFile: Path = DefaultStatusFile,
    private val emailOf: (ServerActor) -> String?,
    private val record: (ServerActor, String) -> Unit,
    private val send: (SmtpSettings, String, String, String) -> Unit = { smtp, to, subject, body -> MailSender.sendText(smtp, to, subject, body) },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    // Persona del servidor -> cuando pidio su ultima prueba: una cada [TestIntervalMillis].
    private val lastTests = ConcurrentHashMap<UUID, Long>()

    val mode: String get() = when {
        settings?.localRelay == true -> "local"
        settings != null -> "external"
        else -> "none"
    }

    fun overview() = ServerMailResponse(mode, settings?.from.orEmpty(), readStatus(statusFile))

    sealed interface TestResult {
        data class Done(val response: ServerMailTestResponse) : TestResult
        data object TooSoon : TestResult
        data object NoEmail : TestResult
        data object Observing : TestResult
    }

    /** Envia una prueba SOLO al correo de la cuenta de [actor], a lo sumo una cada 60 s por persona. */
    fun test(actor: ServerActor): TestResult {
        // "Ver como" es solo lectura: no se envia nada.
        if (ViewAsContext.active) return TestResult.Observing
        val now = clock()
        var allowed = false
        lastTests.compute(actor.userId) { _, last -> if (last != null && now - last < TestIntervalMillis) last else now.also { allowed = true } }
        if (!allowed) return TestResult.TooSoon
        if (lastTests.size > 1_000) lastTests.entries.removeIf { now - it.value >= TestIntervalMillis }
        val smtp = settings?.forSystem() ?: return TestResult.Done(ServerMailTestResponse(false, tr("No hay correo configurado en el servidor.")))
        val to = emailOf(actor)?.trim()?.takeIf { valid(it) } ?: return TestResult.NoEmail
        val response = try {
            send(smtp, to, tr("Prueba de correo de BMS"), tr("Este es un correo de prueba enviado desde tu servidor BMS. Si lo recibes, el correo del servidor funciona."))
            ServerMailTestResponse(true, tr("Correo de prueba enviado a tu cuenta. Revisa tu bandeja de entrada y el correo no deseado."))
        } catch (failure: MailLimitException) {
            ServerMailTestResponse(false, failure.message ?: tr("Se alcanzó el límite de correos del servidor; configura el SMTP de la empresa."))
        } catch (failure: MailException) {
            // Frase fija para la persona; el detalle (sin direcciones) solo en el registro del servidor.
            log.warn("No se pudo enviar el correo de prueba ({}).", failure.cause?.javaClass?.simpleName ?: failure.javaClass.simpleName)
            ServerMailTestResponse(false, tr("No se pudo enviar el correo de prueba. Revisa el correo del servidor."))
        }
        // La auditoria no guarda direcciones ni texto libre: solo el nivel y el resultado.
        runCatching { record(actor, auditDetails("mode" to mode, "ok" to response.ok)) }.onFailure { log.warn("No se pudo auditar el correo de prueba.") }
        return TestResult.Done(response)
    }

    companion object {
        const val TestIntervalMillis = 60_000L
        val DefaultStatusFile: Path = Path.of("/var/lib/bms-status/mail.json")
        private const val StatusMaxBytes = 8_192L
        private val checks = setOf("ok", "missing", "warn", "unknown")
        private val parser = Json { ignoreUnknownKeys = true }

        /** El servicio con la base central: el correo de la cuenta sale de application_users y la prueba queda en provisioning_audit_log. */
        fun of(settings: SmtpSettings?, central: DataSource) = ServerMailAdmin(
            settings,
            emailOf = { actor ->
                central.connection.use { connection ->
                    connection.prepareStatement("SELECT email FROM application_users WHERE id = ?").use { query ->
                        query.setObject(1, actor.userId)
                        query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
                    }
                }
            },
            record = { actor, details ->
                central.connection.use { connection -> ProvisioningAudit.insert(connection, actor.audit, "mail.test_sent", null, null, details) }
            },
        )

        private fun valid(address: String): Boolean =
            address.length <= 254 && runCatching { InternetAddress(address, true) }.isSuccess && address.none { it == '\r' || it == '\n' }

        /** mail.json tal como lo deja el script, con cada campo comprobado; null si no existe, es muy grande o no se entiende. */
        internal fun readStatus(file: Path): ServerMailStatus? = try {
            if (!Files.isRegularFile(file) || Files.size(file) > StatusMaxBytes) null else clean(parser.decodeFromString<ServerMailStatus>(Files.readString(file)))
        } catch (failure: Exception) {
            null
        }

        // Cualquier valor fuera de las palabras fijas del script se cambia por "unknown" o vacio: lo que llega a la app es siempre inofensivo.
        private fun clean(raw: ServerMailStatus): ServerMailStatus = raw.copy(
            checkedAt = raw.checkedAt.takeIf { runCatching { Instant.parse(it) }.isSuccess }.orEmpty(),
            mode = raw.mode.takeIf { it == "local" || it == "none" } ?: "none",
            from = raw.from.takeIf { LocalRelayFrom.validFrom(it) }.orEmpty(),
            selector = raw.selector.takeIf { Regex("bms[0-9]{6}").matches(it) }.orEmpty(),
            spf = raw.spf.takeIf { it in checks } ?: "unknown",
            dkim = raw.dkim.takeIf { it in checks } ?: "unknown",
            dmarc = raw.dmarc.takeIf { it in checks } ?: "unknown",
            ptr = raw.ptr.takeIf { it in checks } ?: "unknown",
            port25 = raw.port25.takeIf { it in checks } ?: "unknown",
            queue = raw.queue.coerceAtLeast(0),
            bounced24h = raw.bounced24h.coerceAtLeast(0),
        )
    }
}

// ── Rutas ──

/** [admin] es null en la prueba de la matriz de rutas: pasa la puerta de permisos y responde 503. */
internal fun Route.serverMailRoutes(authorizer: ServerActorResolver, admin: ServerMailAdmin?) {
    val notServerUser = tr("Debes iniciar sesión como server_owner.")

    get("/server/mail") {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        call.serverActor(authorizer, notServerUser) ?: return@get
        val mail = admin ?: return@get call.respond(HttpStatusCode.ServiceUnavailable, CompanyErrorResponse("MAIL_UNAVAILABLE", tr("El correo del servidor no está disponible.")))
        call.respond(HttpStatusCode.OK, withContext(Dispatchers.IO) { mail.overview() })
    }

    post("/server/mail/test") {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        val actor = call.serverActor(authorizer, notServerUser) ?: return@post
        val mail = admin ?: return@post call.respond(HttpStatusCode.ServiceUnavailable, CompanyErrorResponse("MAIL_UNAVAILABLE", tr("El correo del servidor no está disponible.")))
        when (val result = withContext(Dispatchers.IO) { mail.test(actor) }) {
            is ServerMailAdmin.TestResult.Done -> call.respond(HttpStatusCode.OK, result.response)
            ServerMailAdmin.TestResult.TooSoon -> call.respond(HttpStatusCode.TooManyRequests, CompanyErrorResponse("MAIL_TEST_TOO_SOON", tr("Espera unos segundos antes de enviar otra prueba.")))
            ServerMailAdmin.TestResult.NoEmail -> call.respond(HttpStatusCode.BadRequest, CompanyErrorResponse("MAIL_TEST_NO_EMAIL", tr("Tu cuenta no tiene un correo válido: añádelo en tu perfil.")))
            ServerMailAdmin.TestResult.Observing -> call.respond(HttpStatusCode.Forbidden, CompanyErrorResponse("READ_ONLY", tr("No se puede enviar correo mientras se ve la app como otro usuario.")))
        }
    }
}
