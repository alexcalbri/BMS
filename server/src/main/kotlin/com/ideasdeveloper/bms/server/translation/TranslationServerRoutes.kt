package com.ideasdeveloper.bms.server.translation

import com.ideasdeveloper.bms.TranslationCompanyRequest
import com.ideasdeveloper.bms.TranslationCompanyUsage
import com.ideasdeveloper.bms.TranslationKeyRequest
import com.ideasdeveloper.bms.TranslationServerSettingsRequest
import com.ideasdeveloper.bms.TranslationServerSettingsResponse
import com.ideasdeveloper.bms.TranslationTestResponse
import com.ideasdeveloper.bms.TranslationUsageResponse
import com.ideasdeveloper.bms.server.admins.ServerActor
import com.ideasdeveloper.bms.server.admins.ServerActorResolver
import com.ideasdeveloper.bms.server.admins.serverActor
import com.ideasdeveloper.bms.server.company.api.CompanyErrorResponse
import com.ideasdeveloper.bms.server.i18n.tr
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneOffset
import javax.sql.DataSource

private val ServerJson = Json { ignoreUnknownKeys = true }

/** What the translator's server routes need; null in the route matrix test. */
class TranslationServerAdmin(
    val config: ServerTranslationConfig,
    val quotas: TranslationQuotas,
    val central: DataSource,
    private val http: TranslationHttp = TranslationHttps.Default,
    private val clock: () -> Instant = Instant::now,
) {
    /** The settings as the API shows them: never the key, only whether it is set and its hint. */
    fun settings(): TranslationServerSettingsResponse {
        val settings = config.read()
        return TranslationServerSettingsResponse(
            provider = settings.provider, model = settings.model, keySet = settings.keySet, keyHint = settings.keyHint,
            monthlyChars = settings.monthlyChars, ownDailyChars = settings.ownDailyChars,
            status = config.status().name, secretsAvailable = config.secretsAvailable,
        )
    }

    // Server person -> when they last tried the translator: one try every [TestIntervalMillis] (each one is paid to the provider).
    private val lastTests = java.util.concurrent.ConcurrentHashMap<java.util.UUID, Long>()

    /**
     * Translates a fixed phrase with the server's key, at most once every [TestIntervalMillis] per person (null: too soon). What is sent counts in the use
     * of the server of the month. Never answers the key, nor anything of the provider's answer but the translated phrase: an error is a fixed sentence (its
     * detail, without the key, only in the log).
     */
    fun test(actor: ServerActor): TranslationTestResponse? {
        val now = clock().toEpochMilli()
        var allowed = false
        lastTests.compute(actor.userId) { _, last -> if (last != null && now - last < TestIntervalMillis) last else now.also { allowed = true } }
        if (!allowed) return null
        if (lastTests.size > 1_000) lastTests.entries.removeIf { now - it.value >= TestIntervalMillis }
        return test()
    }

    private fun test(): TranslationTestResponse {
        val key = try {
            config.credentials()
        } catch (failure: TranslationKeyUnreadableException) {
            return TranslationTestResponse(false, tr("No se puede leer la clave guardada: revisa BMS_MASTER_KEY."))
        } ?: return TranslationTestResponse(false, tr("El servidor no tiene una clave de traductor."))
        val translator = when (key.provider) {
            TranslationProviderIds.Claude -> ClaudeMachineTranslator(http, key.apiKey, key.model)
            else -> GoogleMachineTranslator(http, key.apiKey)
        }
        // Counted before asking (like every request the server pays): a try that fails was sent too.
        runCatching { ServerTranslationUsage.count(central, clock().atZone(ZoneOffset.UTC).toLocalDate(), TestPhrase.length.toLong()) }
        return try {
            val translated = translator.texts(listOf(TestPhrase), "es", "en").first().trim()
            TranslationTestResponse(translated.isNotEmpty(), if (translated.isNotEmpty()) tr("Funciona: «{0}» se tradujo como «{1}».", TestPhrase, translated) else tr("El proveedor respondió vacío."))
        } catch (failure: Exception) {
            // The fixed sentence of our own exception (never the body of the provider nor the key) goes to the log; the person sees a sentence of the catalog.
            log.warn("La prueba del traductor del servidor fallo: {}", (failure as? TranslationProviderException)?.message ?: failure.javaClass.simpleName)
            TranslationTestResponse(false, tr("El proveedor no respondió bien: revisa la clave, el proveedor y el saldo de la cuenta."))
        }
    }

    // Code -> name of the companies that may use the translator (active, not the one of the server).
    private fun names(): Map<String, String> = central.connection.use { connection ->
        connection.prepareStatement("SELECT code, name FROM companies WHERE is_active AND NOT is_server_workspace").use { query ->
            query.executeQuery().use { rows -> buildMap { while (rows.next()) put(rows.getString(1), rows.getString(2)) } }
        }
    }

    /** The active companies that use the key of the server: the ones whose adjusted quotas count against the budget. */
    fun eligible(): Set<String> = quotas.activeCompanies().toSet() - config.ownKeyCompanies()

    fun currentMonth(): YearMonth = YearMonth.from(clock().atZone(ZoneOffset.UTC))

    // Code -> name of every company but the one of the server, inactive ones too (a past month shows what they used); and the codes of every company that
    // exists, the one of the server included (a code that is not there is of a company deleted since).
    private fun allNames(): Pair<Map<String, String>, Set<String>> = central.connection.use { connection ->
        connection.prepareStatement("SELECT code, name, is_server_workspace FROM companies").use { query ->
            query.executeQuery().use { rows ->
                val names = HashMap<String, String>()
                val codes = HashSet<String>()
                while (rows.next()) {
                    codes += rows.getString(1)
                    if (!rows.getBoolean(3)) names[rows.getString(1)] = rows.getString(2)
                }
                names to codes
            }
        }
    }

    /**
     * Use of [month] by company, only the companies of the actor's scope. The current month with the quota and the mode of each active company (and the quota
     * an administrator fixed, as saved); a past month only with what each company used then, inactive ones included: today's quotas and companies are not
     * the ones of that month; with every company in scope also the companies deleted since, each named «Empresa eliminada (code)», so the total of the server
     * is the sum of its rows (plus the tests of the translator). [TranslationUsageResponse.canManageQuotas] only with every company in scope.
     */
    fun usage(actor: ServerActor, month: YearMonth): TranslationUsageResponse {
        val first = month.atDay(1)
        val rows = ServerTranslationUsage.read(central, first).associateBy { it.companyCode }
        val manage = actor.companyScope == null
        if (month.isBefore(currentMonth())) {
            val (existing, codes) = allNames()
            val names = if (manage) rows.keys.filter { it != ServerTranslationUsage.Total && it !in codes }.associateWith { tr("Empresa eliminada ({0})", it) } + existing else existing
            val companies = rows.values.filter { it.companyCode != ServerTranslationUsage.Total && it.companyCode in names && actor.mayActOn(it.companyCode) }
                .sortedBy { names.getValue(it.companyCode).lowercase() }
                .map { row -> TranslationCompanyUsage(row.companyCode, names.getValue(row.companyCode), usedChars = row.characters, requests = row.requests, warned = row.warned, exhausted = row.exhausted) }
            val serverUsed = if (manage) rows[ServerTranslationUsage.Total]?.characters ?: 0L else companies.sumOf { it.usedChars }
            return TranslationUsageResponse(month.toString(), null, serverUsed, companies, canManageQuotas = manage, past = true)
        }
        val names = names()
        val adjusted = config.adjustments()
        val companies = quotas.all().values.filter { it.code in names && actor.mayActOn(it.code) }.sortedBy { names.getValue(it.code).lowercase() }.map { quota ->
            val row = rows[quota.code]
            TranslationCompanyUsage(
                quota.code, names.getValue(quota.code), quota.mode.name.lowercase(), quota.monthlyChars, row?.characters ?: 0L, row?.requests ?: 0L,
                row?.warned ?: false, row?.exhausted ?: false, adjustedChars = adjusted[quota.code]?.takeIf { quota.mode == QuotaMode.Adjusted },
            )
        }
        // The total is the server's; an administrator who sees some companies only gets the sum of theirs.
        val serverUsed = if (manage) rows[ServerTranslationUsage.Total]?.characters ?: 0L else companies.sumOf { it.usedChars }
        return TranslationUsageResponse(month.toString(), config.budget(), serverUsed, companies, canManageQuotas = manage)
    }

    fun companyExists(code: String): Boolean = code in names()

    /** Fixes (or clears, with null) the quota of [code] and answers the use of the current month. */
    fun setQuota(code: String, monthlyChars: Long?, actor: ServerActor): TranslationUsageResponse {
        config.setAdjustment(code, monthlyChars, eligible(), actor.audit)
        return usage(actor, currentMonth())
    }

    companion object {
        const val TestPhrase = "Hola, ¿cómo está?"
        const val TestIntervalMillis = 10_000L
        private val log = org.slf4j.LoggerFactory.getLogger(TranslationServerAdmin::class.java)
        const val MaxMonthsBack = 12
    }
}

/**
 * Server routes of the translator (TRADUCTOR_SERVIDOR_DISENO.md §1): server.translation.manage in ServerRoutePolicies; the settings and the
 * key need every company in scope, and so does the quota of a company (it changes the share of the others); the usage keeps to the
 * administrator's scope.
 */
fun Route.translationServerRoutes(authorizer: ServerActorResolver, admin: TranslationServerAdmin?) {
    val notServerUser = tr("Debes iniciar sesión como server_owner.")

    suspend fun ApplicationCall.unavailable() =
        respond(HttpStatusCode.ServiceUnavailable, CompanyErrorResponse("TRANSLATION_UNAVAILABLE", tr("El traductor del servidor no está disponible.")))

    suspend fun ApplicationCall.settingsFailure(failure: TranslationSettingsException) =
        respond(HttpStatusCode.fromValue(failure.status), CompanyErrorResponse(failure.code, failure.message.orEmpty()))

    get("/server/translation/settings") {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        call.serverActor(authorizer, notServerUser) ?: return@get
        val translation = admin ?: return@get call.unavailable()
        call.respond(HttpStatusCode.OK, withContext(Dispatchers.IO) { translation.settings() })
    }

    put("/server/translation/settings") {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        val actor = call.serverActor(authorizer, notServerUser) ?: return@put
        val translation = admin ?: return@put call.unavailable()
        val request = call.json<TranslationServerSettingsRequest>()
            ?: return@put call.respond(HttpStatusCode.BadRequest, CompanyErrorResponse("INVALID_REQUEST", tr("Debes enviar un JSON válido.")))
        try {
            withContext(Dispatchers.IO) {
                translation.config.update(request.provider, request.model, request.monthlyChars, request.ownDailyChars, actor.audit, translation.eligible())
            }
        } catch (failure: TranslationSettingsException) {
            return@put call.settingsFailure(failure)
        }
        call.respond(HttpStatusCode.OK, withContext(Dispatchers.IO) { translation.settings() })
    }

    put("/server/translation/key") {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        val actor = call.serverActor(authorizer, notServerUser) ?: return@put
        val translation = admin ?: return@put call.unavailable()
        val request = call.json<TranslationKeyRequest>()
            ?: return@put call.respond(HttpStatusCode.BadRequest, CompanyErrorResponse("TRANSLATION_KEY_INVALID", tr("Debes enviar provider y apiKey.")))
        try {
            withContext(Dispatchers.IO) { translation.config.setKey(request.provider, request.apiKey, actor.audit, request.acceptDisclosure) }
        } catch (failure: TranslationSettingsException) {
            return@put call.settingsFailure(failure)
        }
        call.respond(HttpStatusCode.OK, withContext(Dispatchers.IO) { translation.settings() })
    }

    delete("/server/translation/key") {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        val actor = call.serverActor(authorizer, notServerUser) ?: return@delete
        val translation = admin ?: return@delete call.unavailable()
        withContext(Dispatchers.IO) { translation.config.removeKey(actor.audit) }
        call.respond(HttpStatusCode.OK, withContext(Dispatchers.IO) { translation.settings() })
    }

    post("/server/translation/test") {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        val actor = call.serverActor(authorizer, notServerUser) ?: return@post
        val translation = admin ?: return@post call.unavailable()
        val answer = withContext(Dispatchers.IO) { translation.test(actor) }
            ?: return@post call.respond(HttpStatusCode.TooManyRequests, CompanyErrorResponse("TRANSLATION_TEST_TOO_SOON", tr("Espera unos segundos antes de probar otra vez.")))
        call.respond(HttpStatusCode.OK, answer)
    }

    get("/server/translation/usage") {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        val actor = call.serverActor(authorizer, notServerUser) ?: return@get
        val translation = admin ?: return@get call.unavailable()
        val current = translation.currentMonth()
        val month = call.request.queryParameters["month"]?.let { raw ->
            runCatching { YearMonth.parse(raw.trim()) }.getOrNull()?.takeIf { !it.isAfter(current) && !it.isBefore(current.minusMonths(TranslationServerAdmin.MaxMonthsBack.toLong())) }
                ?: return@get call.respond(HttpStatusCode.BadRequest, CompanyErrorResponse("MONTH_INVALID", tr("El mes debe ser AAAA-MM, del actual a 12 meses atrás.")))
        } ?: current
        call.respond(HttpStatusCode.OK, withContext(Dispatchers.IO) { translation.usage(actor, month) })
    }

    put("/server/translation/companies/{code}") {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        val actor = call.serverActor(authorizer, notServerUser) ?: return@put
        val translation = admin ?: return@put call.unavailable()
        val code = call.parameters["code"].orEmpty().trim()
        val request = call.json<TranslationCompanyRequest>()
            ?: return@put call.respond(HttpStatusCode.BadRequest, CompanyErrorResponse("INVALID_REQUEST", tr("Debes enviar un JSON válido.")))
        val answer = try {
            withContext(Dispatchers.IO) {
                if (!translation.companyExists(code)) return@withContext null
                translation.setQuota(code, request.monthlyChars, actor)
            }
        } catch (failure: TranslationSettingsException) {
            return@put call.settingsFailure(failure)
        } ?: return@put call.respond(HttpStatusCode.NotFound, CompanyErrorResponse("COMPANY_NOT_FOUND", tr("Empresa no encontrada.")))
        call.respond(HttpStatusCode.OK, answer)
    }
}

private suspend inline fun <reified T> ApplicationCall.json(): T? {
    val text = runCatching { receiveText() }.getOrNull()?.takeIf { it.isNotBlank() && it.length <= 10_000 } ?: return null
    return runCatching { ServerJson.decodeFromString<T>(text) }.getOrNull()
}
