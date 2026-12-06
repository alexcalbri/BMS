package com.ideasdeveloper.bms.server.translation

import com.ideasdeveloper.bms.server.i18n.BaseTranslation
import com.ideasdeveloper.bms.server.i18n.JdbcTextIntakeUsage
import com.ideasdeveloper.bms.server.i18n.TextIntakeUsage
import com.ideasdeveloper.bms.server.i18n.TextTranslator
import com.ideasdeveloper.bms.server.i18n.TranslationQuotaException
import com.ideasdeveloper.bms.server.i18n.TranslatorPausedException
import java.security.MessageDigest
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * The translator of the server (TRADUCTOR_SERVIDOR_DISENO.md, TRADUCCION_FASES_FINALES.md F-A): the provider Core registers as `core`, for every
 * module. Each company is served, in this order, with (1) its own key (mode "own", paid by it; when it is paused it does NOT fall back to the
 * server's), (2) the key of the server (every company has it: there is no switch per company), (3) nothing (null: the originals are shown and
 * the queues wait).
 *
 * What the server pays counts against the monthly quota of the company and the monthly budget of the server (control
 * `server_translation_usage`), reserved before every request; the daily table of the company (tenant `text_intake_usage`) keeps counting
 * without a limit. A company with a key of its own is out of the split and only has a daily safety limit. A failure of the provider pauses that
 * company's translator for [Cooldown]. Nothing here logs or stores a text or a key.
 */
class CoreTextTranslator(
    private val server: ServerTranslationConfig,
    private val company: CompanyTranslationConfig,
    private val central: DataSource,
    private val companyCodeOf: (Connection) -> String?,
    private val quotas: TranslationQuotas,
    // Called when a reservation crosses 80 % of the quota of a company or exhausts it; never inside a transaction of the tenant: it must only enqueue.
    private val onThreshold: (code: String, threshold: QuotaThreshold, used: Long, quota: Long) -> Unit = { _, _, _, _ -> },
    private val http: TranslationHttp = TranslationHttps.Default,
    private val intakeHttp: TranslationHttp = TranslationHttps.Intake,
    private val tenantUsage: TextIntakeUsage = JdbcTextIntakeUsage,
    private val clock: () -> Instant = Instant::now,
) : TextTranslator {
    /** Who answers a request: [key] (in clear, for this request), the database it is for and the company code (null when unknown). */
    private class Route(val key: ResolvedKey, val database: String, val code: String?) {
        val serverPays get() = key.source == "server"
    }

    private sealed interface Resolution {
        class Use(val route: Route) : Resolution
        class Unavailable(val status: TranslatorStatus) : Resolution
    }

    // Database name -> company code, once known (a company's code does not change).
    private val codes = ConcurrentHashMap<String, String>()

    // Database name -> whether its own-key mirror in server_settings was already checked for the state seen last.
    private val mirrored = ConcurrentHashMap<String, Boolean>()

    // SHA-256 of database + provider + key -> when the provider failed: one pause per company, never shared by two that use the same key.
    private val failures = ConcurrentHashMap<String, Instant>()

    private fun codeOf(tenant: Connection): String? {
        val database = tenant.catalog.orEmpty()
        codes[database]?.let { return it }
        val code = runCatching { companyCodeOf(tenant) }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        if (database.isNotEmpty()) codes[database] = code
        return code
    }

    /**
     * The daily characters the company of [tenant] may ask TextIntake for: the safety limit of a company with a key of its own; no limit when the
     * server pays (its monthly quota is reserved in [translateToBase]; the daily table still counts).
     */
    fun companyCap(tenant: Connection): Long = if (usesOwnKey(tenant)) server.ownDailyCap() else Unlimited

    private fun usesOwnKey(tenant: Connection): Boolean = try {
        company.read(tenant).mode == "own"
    } catch (failure: SQLException) {
        false
    }

    private fun resolve(tenant: Connection): Resolution {
        val database = tenant.catalog.orEmpty()
        val own = try {
            company.ownKey(tenant)
        } catch (failure: TranslationKeyUnreadableException) {
            return Resolution.Unavailable(TranslatorStatus.KeyUnreadable)
        }
        val code = codeOf(tenant)
        mirrorOwnKey(database, code, own != null)
        if (own != null) return Resolution.Use(Route(own, database, code))
        if (code == null) return Resolution.Unavailable(TranslatorStatus.NotConfigured)
        val key = try {
            server.credentials()
        } catch (failure: TranslationKeyUnreadableException) {
            return Resolution.Unavailable(TranslatorStatus.KeyUnreadable)
        } ?: return Resolution.Unavailable(TranslatorStatus.NotConfigured)
        return Resolution.Use(Route(key, database, code))
    }

    // The server splits its budget without the companies of their own key: it learns who they are from here (a mirror that corrects itself).
    private fun mirrorOwnKey(database: String, code: String?, own: Boolean) {
        if (code == null || mirrored.put(database, own) == own) return
        try {
            if ((code in server.ownKeyCompanies()) != own) server.setOwnKey(code, own)
        } catch (failure: Exception) {
            mirrored.remove(database)
        }
    }

    private fun route(tenant: Connection): Route? = (resolve(tenant) as? Resolution.Use)?.route

    private fun today(): LocalDate = clock().atZone(ZoneOffset.UTC).toLocalDate()

    // ---- The pause after a failure ----

    private fun pauseKey(route: Route): String = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest("${route.database}\u0000${route.key.provider}\u0000${route.key.apiKey}".toByteArray(Charsets.UTF_8)),
    )

    private fun coolingDown(route: Route): Boolean = failures[pauseKey(route)]?.let { clock().isBefore(it.plus(Cooldown)) } ?: false

    // Only a failure of the provider itself pauses it (network, key, quota, server): a text it cannot handle or a limit of ours never do.
    private fun <T> asking(route: Route, block: () -> T): T = try {
        block().also { failures.remove(pauseKey(route)) }
    } catch (failure: TranslationProviderException) {
        failures[pauseKey(route)] = clock()
        throw failure
    }

    private fun machine(route: Route, http: TranslationHttp): MachineTranslator = when (route.key.provider) {
        TranslationProviderIds.Google -> GoogleMachineTranslator(http, route.key.apiKey)
        TranslationProviderIds.Claude -> ClaudeMachineTranslator(http, route.key.apiKey, route.key.model)
        else -> throw TranslationProviderException("no hay traductor configurado")
    }

    // ---- The limits ----

    private enum class Reserved { Yes, CompanyCap, ServerCap }

    /**
     * Reserves [characters] before the request. A company with its own key against its daily safety limit; one the server pays against its monthly
     * quota and the budget of the server (the daily table of the tenant counts without a limit).
     */
    private fun reserve(tenant: Connection, route: Route, characters: Long): Reserved {
        val day = today()
        if (!route.serverPays) {
            return if (tenantUsage.reserve(tenant, day, characters, server.ownDailyCap())) Reserved.Yes else Reserved.CompanyCap
        }
        tenantUsage.reserve(tenant, day, characters, Unlimited)
        val reservation = reserveServer(route, day, characters)
        if (!reservation.reserved) {
            runCatching { tenantUsage.release(tenant, day, characters) }
            return if (reservation.serverFull) Reserved.ServerCap else Reserved.CompanyCap
        }
        return Reserved.Yes
    }

    private fun reserveServer(route: Route, day: LocalDate, characters: Long): Reservation {
        val code = route.code ?: throw IllegalStateException("company unknown")
        val quota = quotas.quota(code)
        // A quota of 0 (the server's company, a split not known yet, a budget of 0) is not "spent": no notice, no mark of the month.
        if (quota <= 0L) return Reservation(false)
        val reservation = ServerTranslationUsage.reserve(central, day, code, characters, quota, server.budget())
        reservation.crossed?.let { threshold -> runCatching { onThreshold(code, threshold, reservation.used, quota) } }
        return reservation
    }

    // ---- TextTranslator ----

    override fun translate(tenant: Connection, texts: List<String>, source: String, target: String): List<String>? {
        val route = route(tenant) ?: return null
        if (coolingDown(route)) return null
        if (reserve(tenant, route, texts.sumOf { it.length }.toLong()) != Reserved.Yes) return null
        return asking(route) { machine(route, http).texts(texts, source, target) }
    }

    override fun translateToBase(tenant: Connection, texts: List<String>, target: String): List<BaseTranslation>? {
        val route = route(tenant) ?: return null
        // Not "no translator" (null): the texts would be taken as untranslatable instead of waiting. Nothing is sent: TextIntake gives the reservation back.
        if (coolingDown(route)) throw TranslatorPausedException("traductor en pausa")
        // The daily safety limit of an own key was reserved by TextIntake; the monthly quota of the server's key is reserved here.
        if (route.serverPays && !reserveServer(route, today(), texts.sumOf { it.length }.toLong()).reserved) {
            throw TranslationQuotaException("cuota mensual agotada")
        }
        return asking(route) { machine(route, intakeHttp).toBase(texts, target) }
    }

    override fun translateDocument(tenant: Connection, subject: String, body: String, isHtml: Boolean, source: String, target: String): Pair<String, String>? {
        val route = route(tenant) ?: return null
        if (coolingDown(route)) return null
        if (reserve(tenant, route, (subject.length + body.length).toLong()) != Reserved.Yes) return null
        return asking(route) { machine(route, http).document(subject, body, isHtml, source, target) }
    }

    override fun status(tenant: Connection): TranslatorStatus {
        val route = when (val resolution = resolve(tenant)) {
            is Resolution.Unavailable -> return resolution.status
            is Resolution.Use -> resolution.route
        }
        if (coolingDown(route)) return TranslatorStatus.Paused
        val day = today()
        if (!route.serverPays) {
            val used = try {
                tenantUsage.used(tenant, day)
            } catch (failure: SQLException) {
                0L
            }
            return if (used >= server.ownDailyCap()) TranslatorStatus.CompanyCapReached else TranslatorStatus.Ready
        }
        val code = route.code ?: return TranslatorStatus.NotConfigured
        if (ServerTranslationUsage.used(central, day, code) >= quotas.quota(code)) return TranslatorStatus.CompanyCapReached
        if (ServerTranslationUsage.serverTotal(central, day) >= server.budget()) return TranslatorStatus.ServerCapReached
        return TranslatorStatus.Ready
    }

    override fun changedAt(tenant: Connection): Instant? = listOfNotNull(server.keyChangedAt(), company.keyChangedAt(tenant)).maxOrNull()

    /**
     * Deletes the consumption of the server of more than 13 months (`server_translation_usage`), at most once a day in this process: the job that
     * cleans the texts of every company calls it, and only the first call of the day does anything. The number of rows deleted.
     */
    fun purgeOldUsage(): Int {
        val day = today()
        val last = lastPurge.get()
        if (last == day || !lastPurge.compareAndSet(last, day)) return 0
        return ServerTranslationUsage.purge(central, ServerTranslationUsage.monthOf(day).minusMonths(UsageMonthsKept))
    }

    companion object {
        /** Months of consumption the server keeps. */
        const val UsageMonthsKept = 13L

        // The day of the last purge of this process (static: every translator of the process shares it).
        private val lastPurge = java.util.concurrent.atomic.AtomicReference<LocalDate?>(null)

        /** After a failure of the provider it is not called again for the company in this time. */
        val Cooldown: Duration = Duration.ofMinutes(10)

        /** No limit: what the daily table of the tenant counts when the server pays (its quota is the monthly one). */
        const val Unlimited = 1_000_000_000_000_000L
    }
}
