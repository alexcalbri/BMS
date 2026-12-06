package com.ideasdeveloper.bms.modules.membresia

import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.http.receiveBoundedBytes
import com.ideasdeveloper.bms.server.i18n.localizedFor
import com.ideasdeveloper.bms.server.i18n.localizedPayload
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModuleAccessErrorResponse
import com.ideasdeveloper.bms.server.modules.ModuleAccessService
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.modules.requireModuleAccess
import com.ideasdeveloper.bms.ui.UiJson
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiScreen
import com.ideasdeveloper.bms.ui.UiSuggestions
import com.ideasdeveloper.bms.ui.UiTone
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.io.IOException
import java.math.BigDecimal
import java.sql.Connection
import java.sql.SQLException
import com.ideasdeveloper.bms.server.texts.RecordTextForm
import java.time.DateTimeException
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import com.ideasdeveloper.bms.modules.membresia.api.MembresiaImportContext
import com.ideasdeveloper.bms.modules.membresia.api.MembresiaImportReply
import com.ideasdeveloper.bms.modules.membresia.api.MembresiaModule
import com.ideasdeveloper.bms.modules.membresia.api.Plan

/**
 * Rutas de las pantallas nativas. Cada ruta comprueba el permiso especifico despues de requireModuleAccess y todo el
 * JDBC corre en Dispatchers.IO (respondTenant).
 */
object MembresiaRoutes {
    private val log = LoggerFactory.getLogger(MembresiaRoutes::class.java)

    private const val MaxQueryLength = 80
    private const val MaxBodyLength = 100_000

    // Permiso que exige cada accion POST.
    private val actionPermission = mapOf(
        "checkin" to MembresiaModule.Visits,
        "guest" to MembresiaModule.Visits,
        "crear" to MembresiaModule.Manage,
        "renovar" to MembresiaModule.Manage,
        "editar" to MembresiaModule.Manage,
        "cancelar" to MembresiaModule.Manage,
        "plan-guardar" to MembresiaModule.Plans,
        "plan-activo" to MembresiaModule.Plans,
        "ajustes-guardar" to MembresiaModule.Plans,
        "importar" to MembresiaModule.Import,
    )

    fun install(route: Route, access: ModuleAccessService) {
        route.route(MembresiaModule.UiRoute) {
            // Sugerencias de la busqueda de recepcion (solo clientes con membresia).
            get("/suggest/members") {
                val permissions = call.requireModuleAccess(access, MembresiaModule.Id) ?: return@get
                if (!permissions.has(MembresiaModule.View)) return@get call.forbidden()
                val text = call.request.queryParameters["q"].orEmpty().trim().take(MaxQueryLength)
                call.respondTenant(access, UiSuggestions.serializer()) { tenant ->
                    if (text.length < 2) return@respondTenant UiSuggestions()
                    val today = LocalDate.now()
                    val expiringDays = MembresiaRepository.settings(tenant).expiringDays
                    MembresiaScreens.suggestions(MembresiaRepository.searchMembers(tenant, text, today, expiringDays, limit = 10, onlyMembers = true), today, expiringDays)
                }
            }

            // Sugerencias del cliente al crear una membresia (cualquier cliente visible).
            get("/suggest/customers") {
                val permissions = call.requireModuleAccess(access, MembresiaModule.Id) ?: return@get
                if (!permissions.has(MembresiaModule.Manage)) return@get call.forbidden()
                val text = call.request.queryParameters["q"].orEmpty().trim().take(MaxQueryLength)
                call.respondTenant(access, UiSuggestions.serializer()) { tenant ->
                    if (text.length < 2) return@respondTenant UiSuggestions()
                    val today = LocalDate.now()
                    val expiringDays = MembresiaRepository.settings(tenant).expiringDays
                    MembresiaScreens.suggestions(MembresiaRepository.searchMembers(tenant, text, today, expiringDays, limit = 10, onlyMembers = false), today, expiringDays)
                }
            }

            get("/{screen}") {
                val permissions = call.requireModuleAccess(access, MembresiaModule.Id) ?: return@get
                val rights = MembresiaAccess.from(permissions)
                val requested = call.parameters["screen"].orEmpty()
                val screen = if (requested == "home") MembresiaScreens.home(rights) ?: return@get call.forbidden() else requested
                if (!MembresiaScreens.isScreen(screen)) return@get call.respond(HttpStatusCode.NotFound, ModuleAccessErrorResponse("UNKNOWN_SCREEN", tr("Sección no encontrada.")))
                if (!MembresiaScreens.allowed(rights, screen)) return@get call.forbidden()
                val params = call.request.queryParameters.entries().associate { it.key to it.value.firstOrNull().orEmpty() }
                val env = ImportEnv(access, permissions, access.companyCode(call).orEmpty())
                call.respondTenant(access, UiScreen.serializer()) { tenant ->
                    render(tenant, rights, screen, params, today = LocalDate.now(), env = env)
                }
            }

            post("/{screen}") {
                val permissions = call.requireModuleAccess(access, MembresiaModule.Id) ?: return@post
                val action = call.parameters["screen"].orEmpty()
                val required = actionPermission[action]
                    ?: return@post call.respond(HttpStatusCode.NotFound, ModuleAccessErrorResponse("UNKNOWN_ACTION", tr("Acción no encontrada.")))
                if (!permissions.has(required)) return@post call.forbidden()
                val values = call.formValues() ?: return@post call.respond(HttpStatusCode.PayloadTooLarge, ModuleAccessErrorResponse("BODY_TOO_LARGE", tr("Los datos enviados son demasiado grandes.")))
                val env = ImportEnv(access, permissions, access.companyCode(call).orEmpty())
                call.respondTenant(access, UiScreen.serializer()) { tenant ->
                    perform(access, tenant, permissions, action, values, LocalDate.now(), env)
                }
            }
        }
    }

    // ---------------------------------------------------------------- pantallas

    /** Lo que necesitan la pantalla Importar y el menu: acceso, permisos y empresa. */
    private class ImportEnv(val access: ModuleAccessService, val permissions: ModulePermissions, val companyCode: String) {
        fun context(tenant: Connection, today: LocalDate) =
            MembresiaImportContext(access, tenant, companyCode, permissions, MembresiaService.authorName(access, tenant, permissions), today)
    }

    private fun notice(text: String, tone: String = UiTone.Info) = UiNotice(text, tone)

    private fun failure(text: String) = UiNotice(text, UiTone.Danger)

    private fun uuid(text: String?): UUID? = text?.trim()?.takeIf { it.length == 36 }?.let { runCatching { UUID.fromString(it) }.getOrNull() }

    private fun date(text: String?): LocalDate? = text?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

    /** Arma la pantalla pedida con los datos de la empresa; un id invalido o inexistente vuelve a la pantalla de inicio con un aviso. */
    private fun render(
        tenant: Connection,
        baseRights: MembresiaAccess,
        screen: String,
        params: Map<String, String>,
        today: LocalDate,
        notice: UiNotice? = null,
        values: Map<String, String>? = null,
        overrideReason: String? = null,
        env: ImportEnv? = null,
    ): UiScreen {
        val importSources = if (env != null && baseRights.import) MembresiaImportSources.enabled(tenant, env.companyCode) else emptyList()
        val rights = baseRights.copy(importEnabled = importSources.isNotEmpty())
        val settings = MembresiaRepository.settings(tenant)
        val expiringDays = settings.expiringDays
        // Lo que el Core sabe de los textos libres, para mostrarlos traducidos (sin env no hay quien lea: se muestra lo guardado).
        val texts = env?.let { MembresiaTexts.Reader(it.access.textTranslation.records, it.companyCode) }
        fun fallback(message: String): UiScreen {
            val home = MembresiaScreens.home(rights) ?: "recepcion"
            return render(tenant, rights, if (home == screen) "ajustes" else home, emptyMap(), today, failure(message))
        }
        return when (screen) {
            "recepcion" -> {
                val query = (params["q"] ?: params["name"]).orEmpty().trim().take(MaxQueryLength)
                val results = if (query.length >= 2) MembresiaRepository.searchMembers(tenant, query, today, expiringDays, limit = 20) else emptyList()
                MembresiaScreens.recepcion(
                    rights, query, results,
                    MembresiaRepository.countsByStatus(tenant, today, expiringDays, listOf(DisplayStatus.ACTIVA, DisplayStatus.POR_VENCER)),
                    MembresiaRepository.visitsCountOn(tenant, today), today, expiringDays, notice,
                )
            }
            "miembro" -> {
                val customerId = uuid(params["customer"]) ?: return fallback(tr("El miembro no es válido."))
                val detail = MembresiaRepository.member(tenant, customerId, today, expiringDays) ?: return fallback(tr("El miembro no existe o no está disponible."))
                val wifiCode = if (rights.visits || rights.manage) MembresiaRepository.customerCode(tenant, customerId) else null
                MembresiaScreens.miembro(rights, texts?.let { detail.copy(visits = MembresiaTexts.visits(it, tenant, detail.visits)) } ?: detail, today, expiringDays, notice, overrideReason, wifiCode)
            }
            "miembros" -> {
                val status = DisplayStatus.fromKey(params["estado"])
                MembresiaScreens.miembros(
                    rights, status, MembresiaRepository.memberships(tenant, status, today, expiringDays),
                    MembresiaRepository.countsByStatus(tenant, today, expiringDays), today, expiringDays, notice,
                )
            }
            "niveles" -> MembresiaScreens.niveles(rights, MembresiaRepository.activeByPlan(tenant, today), today, expiringDays, notice)
            "visitas" -> MembresiaScreens.visitas(rights, today, MembresiaRepository.visitsOn(tenant, today).let { visits -> texts?.let { MembresiaTexts.visits(it, tenant, visits) } ?: visits }, notice)
            "nueva" -> {
                val customer = uuid(params["customer"])?.let { MembresiaRepository.visibleCustomer(tenant, it) }
                MembresiaScreens.nueva(
                    rights, MembresiaRepository.plans(tenant), settings, MembresiaRepository.hostCandidates(tenant),
                    values ?: MembresiaScreens.nuevaValues(today, customer), notice,
                )
            }
            "renovar" -> {
                val membership = uuid(params["id"])?.let { MembresiaRepository.membership(tenant, it) } ?: return fallback(tr("La membresía no existe."))
                MembresiaScreens.renovar(rights, membership, MembresiaRepository.plans(tenant), settings, today, values, notice)
            }
            "editar" -> {
                val membership = uuid(params["id"])?.let { MembresiaRepository.membership(tenant, it) } ?: return fallback(tr("La membresía no existe."))
                MembresiaScreens.editar(rights, membership, settings, MembresiaRepository.hostCandidates(tenant), values, notice, texts?.let { MembresiaTexts.membership(it, tenant, membership) })
            }
            "planes" -> {
                val plans = MembresiaRepository.plans(tenant, includeInactive = true)
                val editing = uuid(params["edit"] ?: params["id"])?.let { id -> plans.firstOrNull { it.id == id } }
                val view = editing?.let { plan -> texts?.let { MembresiaTexts.plan(it, tenant, plan) } }
                MembresiaScreens.planes(rights, plans, settings.currency, editing, values ?: (MembresiaScreens.planValues(editing) + view?.values().orEmpty()), notice, view)
            }
            "ingresos" -> {
                val rows = MembresiaRepository.revenueRows(tenant, today)
                MembresiaScreens.ingresos(rights, MembresiaRules.revenueByMonth(rows, today, 12, settings.currency), MembresiaRules.revenueByPlan(rows, today, 12, settings.currency), settings.currency, notice)
            }
            "importar" -> {
                val selected = importSources.firstOrNull { it.sourceId == params["source"] } ?: importSources.singleOrNull()
                val nodes = if (env != null && selected != null) localizedFor(selected, MembresiaImportSources.guarded(selected, "screen", emptyList()) { selected.screen(env.context(tenant, today), params) }) else emptyList()
                MembresiaScreens.importar(rights, importSources.map { it.sourceId to it.title }, selected?.sourceId, nodes, notice)
            }
            "ajustes" -> MembresiaScreens.ajustes(rights, values ?: MembresiaScreens.ajustesValues(settings), notice)
            else -> fallback(tr("Sección no encontrada."))
        }
    }

    // ---------------------------------------------------------------- acciones

    private fun perform(
        access: ModuleAccessService,
        tenant: Connection,
        permissions: ModulePermissions,
        action: String,
        values: Map<String, String>,
        today: LocalDate,
        env: ImportEnv,
    ): UiScreen {
        val rights = MembresiaAccess.from(permissions)
        fun show(screen: String, params: Map<String, String>, notice: UiNotice, form: Map<String, String>? = null, override: String? = null) =
            render(tenant, rights, screen, params, today, notice, form, override, env)
        fun member(customerId: UUID, notice: UiNotice, override: String? = null) =
            show("miembro", mapOf("customer" to customerId.toString()), notice, override = override)
        val author = MembresiaService.authorName(access, tenant, permissions)
        val texts = MembresiaTexts.Reader(access.textTranslation.records, permissions.companyCode)
        // Quien hace el cambio para el registro de actividad ("Agente de ..." si llega por un agente).
        val actor = permissions.activityActor
        return try {
            when (action) {
                "checkin" -> checkIn(tenant, values, author, actor, today, ::member, ::show)
                "guest" -> guest(tenant, values, author, actor, today, ::member, ::show)
                "crear" -> create(access, tenant, values, author, actor, today, ::member, ::show)
                "renovar" -> {
                    val id = uuid(values["id"]) ?: return show("recepcion", emptyMap(), failure(tr("La membresía no es válida.")))
                    val plans = MembresiaRepository.plans(tenant)
                    val settings = MembresiaRepository.settings(tenant)
                    val errors = mutableListOf<String>()
                    val plan = values["plan"].orEmpty().takeIf { it.isNotBlank() }?.let { label -> plans.firstOrNull { MembresiaScreens.planLabel(it, settings.currency) == label } }
                    if (values["plan"].orEmpty().isNotBlank() && plan == null) errors += tr("Elige un plan de la lista.")
                    val startsOn = parseOptionalDate(values["startsOn"], tr("El inicio no es una fecha válida (AAAA-MM-DD)."), errors)
                    val amount = parseOptionalAmount(values["amount"], errors)
                    if (errors.isNotEmpty()) return show("renovar", mapOf("id" to id.toString()), failure(errors.joinToString(" ")), values)
                    try {
                        val renewed = MembresiaService.renew(tenant, id, RenewalInput(plan?.id, startsOn, amount), author, actor, today)
                            ?: return show("recepcion", emptyMap(), failure(tr("Membresía no encontrada.")))
                        member(renewed.customerId, notice(tr("Membresía renovada: {0} a {1}.", renewed.startsOn, renewed.endsOn), UiTone.Success))
                    } catch (invalid: MembresiaValidationException) {
                        show("renovar", mapOf("id" to id.toString()), failure(invalid.errors.joinToString(" ")), values)
                    }
                }
                "editar" -> {
                    val id = uuid(values["id"]) ?: return show("recepcion", emptyMap(), failure(tr("La membresía no es válida.")))
                    val hosts = MembresiaRepository.hostCandidates(tenant)
                    val errors = mutableListOf<String>()
                    val endsOn = date(values["endsOn"]) ?: run { errors += tr("El fin no es una fecha válida (AAAA-MM-DD)."); null }
                    val amount = MembresiaRules.parseAmount(values["amount"]) ?: run { errors += tr("El monto no es válido."); null }
                    if (errors.isNotEmpty() || endsOn == null || amount == null) {
                        return show("editar", mapOf("id" to id.toString()), failure(errors.joinToString(" ")), values)
                    }
                    val currentMembership = MembresiaRepository.membership(tenant, id)
                    val host = hostOf(values["host"], hosts, currentMembership)
                    // Las notas que vuelven sin tocar conservan el espanol guardado; las que cambian pierden su original.
                    val resolved = MembresiaTexts.resolve(texts, tenant, MembresiaTextSpecs.Membership, id, "notes", currentMembership?.notes.orEmpty(), values, values)
                    try {
                        val edited = MembresiaRepository.transaction(tenant) {
                            MembresiaService.edit(
                                tenant, id,
                                MembershipEdit(endsOn, amount, values["source"].orEmpty().trim(), host?.userId, host?.name.orEmpty(), values["unit"].orEmpty(), (values + resolved.values)["notes"].orEmpty()),
                                actor, today,
                            )?.also { RecordTextForm.reset(tenant, MembresiaTextSpecs.Membership, id, resolved.reset) }
                        } ?: return show("recepcion", emptyMap(), failure(tr("Membresía no encontrada.")))
                        member(edited.customerId, notice(tr("Cambios guardados."), UiTone.Success))
                    } catch (invalid: MembresiaValidationException) {
                        show("editar", mapOf("id" to id.toString()), failure(invalid.errors.joinToString(" ")), values)
                    }
                }
                "cancelar" -> {
                    val id = uuid(values["id"]) ?: return show("recepcion", emptyMap(), failure(tr("La membresía no es válida.")))
                    try {
                        val cancelled = MembresiaService.cancel(tenant, id, values["reason"].orEmpty(), actor)
                            ?: return show("recepcion", emptyMap(), failure(tr("Membresía no encontrada o ya cancelada.")))
                        member(cancelled.customerId, notice(tr("Membresía cancelada."), UiTone.Success))
                    } catch (invalid: MembresiaValidationException) {
                        val membership = MembresiaRepository.membership(tenant, id)
                        if (membership == null) show("recepcion", emptyMap(), failure(invalid.errors.joinToString(" "))) else member(membership.customerId, failure(invalid.errors.joinToString(" ")))
                    }
                }
                "plan-guardar" -> savePlan(tenant, texts, values, actor, ::show)
                "plan-activo" -> {
                    val id = uuid(values["id"]) ?: return show("planes", emptyMap(), failure(tr("El plan no es válido.")))
                    val active = values["active"] == "true"
                    val changed = MembresiaRepository.setPlanActive(tenant, id, active, actor)
                    if (!changed) show("planes", emptyMap(), failure(tr("El plan no existe.")))
                    else show("planes", emptyMap(), notice(if (active) tr("Plan activado.") else tr("Plan desactivado."), UiTone.Success))
                }
                "ajustes-guardar" -> {
                    val days = values["expiringDays"].orEmpty().trim().toIntOrNull()
                    if (days == null) return show("ajustes", emptyMap(), failure(tr("Los días de aviso deben ser un número.")), values)
                    val settings = MembresiaSettings(values["currency"].orEmpty().trim().uppercase(), days, MembresiaRules.parseSources(values["sources"].orEmpty()))
                    try {
                        MembresiaRepository.saveSettings(tenant, settings, actor)
                        show("ajustes", emptyMap(), notice(tr("Ajustes guardados."), UiTone.Success))
                    } catch (invalid: MembresiaValidationException) {
                        show("ajustes", emptyMap(), failure(invalid.errors.joinToString(" ")), values)
                    }
                }
                "importar" -> {
                    val source = MembresiaImportSources.find(values["source"].orEmpty())?.takeIf { it.enabled(tenant, env.companyCode) }
                        ?: return show("importar", emptyMap(), failure(tr("La fuente de importación no está disponible.")))
                    val reply = MembresiaImportSources.guarded(source, "action", MembresiaImportReply(tr("No se pudo completar la operación."), error = true)) {
                        source.action(env.context(tenant, today), values["op"].orEmpty(), values)
                    }
                    show("importar", reply.params + ("source" to source.sourceId), notice(reply.notice, if (reply.error) UiTone.Danger else UiTone.Success))
                }
                else -> show("recepcion", emptyMap(), failure(tr("Acción no encontrada.")))
            }
        } catch (invalid: MembresiaValidationException) {
            // Cualquier validacion no prevista: se vuelve a la pantalla de inicio con el motivo.
            show(MembresiaScreens.home(rights) ?: "recepcion", emptyMap(), failure(invalid.errors.joinToString(" ")))
        }
    }

    private fun checkIn(
        tenant: Connection,
        values: Map<String, String>,
        author: String,
        actor: ActivityActor,
        today: LocalDate,
        member: (UUID, UiNotice, String?) -> UiScreen,
        show: (String, Map<String, String>, UiNotice, Map<String, String>?, String?) -> UiScreen,
    ): UiScreen {
        val customerId = uuid(values["customer"]) ?: return show("recepcion", emptyMap(), failure(tr("El cliente no es válido.")), null, null)
        return when (val outcome = MembresiaService.checkIn(tenant, customerId, values["override"] == "true", author, actor, today)) {
            CheckInOutcome.NoMember -> show("recepcion", emptyMap(), failure(tr("El cliente no existe o no está disponible.")), null, null)
            CheckInOutcome.NoMembership -> member(customerId, notice(tr("Este cliente aún no tiene membresía."), UiTone.Warning), null)
            is CheckInOutcome.Done -> when (val result = outcome.result) {
                is VisitResult.Recorded -> {
                    val exhausted = MembresiaRules.visitsLeft(outcome.membership) == 0
                    val text = when {
                        result.overridden -> tr("Visita registrada igual (con aviso).")
                        exhausted -> tr("Visita registrada. Era la última visita incluida en su plan.")
                        else -> tr("Visita registrada")
                    }
                    member(customerId, notice(text, if (exhausted && !result.overridden) UiTone.Warning else UiTone.Success), null)
                }
                VisitResult.AlreadyToday -> member(customerId, notice(tr("Ya tenía visita hoy"), UiTone.Info), null)
                is VisitResult.NeedsOverride -> member(customerId, notice(result.reason, UiTone.Warning), result.reason)
                is VisitResult.Refused -> member(customerId, failure(result.reason), null)
            }
        }
    }

    private fun guest(
        tenant: Connection,
        values: Map<String, String>,
        author: String,
        actor: ActivityActor,
        today: LocalDate,
        member: (UUID, UiNotice, String?) -> UiScreen,
        show: (String, Map<String, String>, UiNotice, Map<String, String>?, String?) -> UiScreen,
    ): UiScreen {
        val customerId = uuid(values["customer"]) ?: return show("recepcion", emptyMap(), failure(tr("El cliente no es válido.")), null, null)
        return try {
            when (val outcome = MembresiaService.guestPass(tenant, customerId, values["guestName"].orEmpty(), author, actor, today)) {
                GuestPassOutcome.NoMember -> show("recepcion", emptyMap(), failure(tr("El cliente no existe o no está disponible.")), null, null)
                GuestPassOutcome.NoMembership -> member(customerId, notice(tr("Este cliente aún no tiene membresía."), UiTone.Warning), null)
                is GuestPassOutcome.Done -> when (val result = outcome.result) {
                    GuestPassResult.Recorded -> member(customerId, notice(tr("Invitado registrado. Pases restantes: {0}.", MembresiaRules.guestPassesLeft(outcome.membership)), UiTone.Success), null)
                    is GuestPassResult.Refused -> member(customerId, failure(result.reason), null)
                }
            }
        } catch (invalid: MembresiaValidationException) {
            member(customerId, failure(invalid.errors.joinToString(" ")), null)
        }
    }

    private fun create(
        access: ModuleAccessService,
        tenant: Connection,
        values: Map<String, String>,
        author: String,
        actor: ActivityActor,
        today: LocalDate,
        member: (UUID, UiNotice, String?) -> UiScreen,
        show: (String, Map<String, String>, UiNotice, Map<String, String>?, String?) -> UiScreen,
    ): UiScreen {
        val settings = MembresiaRepository.settings(tenant)
        val plans = MembresiaRepository.plans(tenant)
        val hosts = MembresiaRepository.hostCandidates(tenant)
        val errors = mutableListOf<String>()
        val plan = values["plan"].orEmpty().let { label -> plans.firstOrNull { MembresiaScreens.planLabel(it, settings.currency) == label } }
        if (plan == null) errors += tr("Elige un plan de la lista.")
        val startsOn = parseOptionalDate(values["startsOn"], tr("El inicio no es una fecha válida (AAAA-MM-DD)."), errors)
        val amount = parseOptionalAmount(values["amount"], errors)
        val existing = uuid(values["customerId"])
        val name = values["name"].orEmpty().trim()
        if (existing == null && name.isEmpty()) errors += tr("Escribe o elige el cliente.")
        if (errors.isNotEmpty() || plan == null) return show("nueva", emptyMap(), failure(errors.joinToString(" ")), values, null)
        val host = hostOf(values["host"], hosts)
        val input = MembershipInput(
            customerId = existing ?: UUID(0L, 0L),
            planId = plan.id,
            startsOn = startsOn,
            amount = amount,
            source = values["source"].orEmpty().trim(),
            hostUserId = host?.userId,
            hostName = host?.name.orEmpty(),
            unit = values["unit"].orEmpty(),
            notes = values["notes"].orEmpty(),
        )
        val newCustomer = if (existing == null) NewCustomerInput(name, values["email"].orEmpty(), values["phone"].orEmpty()) else null
        return try {
            val created = MembresiaService.create(access, tenant, input, newCustomer, author, actor, today)
            member(created.customerId, notice(tr("Membresía creada: {0}, {1} a {2}.", created.planName, created.startsOn, created.endsOn), UiTone.Success), null)
        } catch (invalid: MembresiaValidationException) {
            show("nueva", emptyMap(), failure(invalid.errors.joinToString(" ")), values, null)
        }
    }

    private fun savePlan(
        tenant: Connection,
        texts: MembresiaTexts.Reader,
        values: Map<String, String>,
        actor: ActivityActor,
        show: (String, Map<String, String>, UiNotice, Map<String, String>?, String?) -> UiScreen,
    ): UiScreen {
        val rawId = values["id"]
        val id = uuid(rawId)
        if (!rawId.isNullOrBlank() && id == null) return show("planes", emptyMap(), failure(tr("El plan no es válido.")), null, null)
        val errors = mutableListOf<String>()
        val price = MembresiaRules.parseAmount(values["price"]) ?: run { errors += tr("El precio no es válido."); null }
        val duration = values["durationDays"].orEmpty().trim().toIntOrNull() ?: run { errors += tr("La duración debe ser un número de días."); null }
        val includedText = values["includedVisits"].orEmpty().trim()
        val included = includedText.toIntOrNull()
        if (includedText.isNotEmpty() && included == null) errors += tr("Las visitas incluidas deben ser un número o quedar vacías.")
        val passes = values["guestPasses"].orEmpty().trim().ifEmpty { "0" }.toIntOrNull() ?: run { errors += tr("Los pases de invitado deben ser un número."); null }
        val order = values["displayOrder"].orEmpty().trim().ifEmpty { "0" }.toIntOrNull() ?: run { errors += tr("El orden debe ser un número."); null }
        val formParams = id?.let { mapOf("edit" to it.toString()) }.orEmpty()
        if (errors.isNotEmpty() || price == null || duration == null || passes == null || order == null) {
            return show("planes", formParams, failure(errors.joinToString(" ")), values, null)
        }
        val resolved = id?.let { MembresiaTexts.resolve(texts, tenant, MembresiaTextSpecs.Plan, it, "description", MembresiaRepository.plans(tenant, includeInactive = true).firstOrNull { plan -> plan.id == it }?.description.orEmpty(), values, values) }
        val input = PlanInput(
            name = values["name"].orEmpty(),
            description = (values + resolved?.values.orEmpty())["description"].orEmpty(),
            price = price,
            durationDays = duration,
            includedVisits = included,
            guestPasses = passes,
            wifiAccess = values["wifi"] == "true",
            displayOrder = order,
        )
        return try {
            val saved = MembresiaRepository.transaction(tenant) {
                MembresiaRepository.savePlan(tenant, id, input, actor).also { if (id != null && resolved != null) RecordTextForm.reset(tenant, MembresiaTextSpecs.Plan, id, resolved.reset) }
            }
            show("planes", emptyMap(), notice(tr("Plan {0} guardado.", saved.name), UiTone.Success), null, null)
        } catch (invalid: MembresiaValidationException) {
            show("planes", formParams, failure(invalid.errors.joinToString(" ")), values, null)
        }
    }

    private fun parseOptionalDate(text: String?, message: String, errors: MutableList<String>): LocalDate? {
        if (text.isNullOrBlank()) return null
        return date(text) ?: run { errors += message; null }
    }

    private fun parseOptionalAmount(text: String?, errors: MutableList<String>): BigDecimal? {
        if (text.isNullOrBlank()) return null
        return MembresiaRules.parseAmount(text) ?: run { errors += tr("El monto no es válido (hasta 2 decimales)."); null }
    }

    // Anfitrion elegido; si ya no es candidato pero es el actual de la membresia, se conserva (user id y nombre).
    private fun hostOf(name: String?, hosts: List<HostCandidate>, current: Membership? = null): HostCandidate? {
        val label = name?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        hosts.firstOrNull { it.name == label }?.let { return it }
        val kept = current?.takeIf { it.hostName == label && it.hostUserId != null } ?: return null
        return HostCandidate(kept.hostUserId!!, kept.hostName)
    }

    // ---------------------------------------------------------------- http

    private suspend fun ApplicationCall.forbidden() =
        respond(HttpStatusCode.Forbidden, ModuleAccessErrorResponse("missing_permission", tr("No tienes permiso para esta acción.")))

    /**
     * Valores del formulario (cuerpo JSON) y parametros de la ruta; los parametros del boton mandan sobre el cuerpo.
     * Null si el cuerpo supera [MaxBodyLength] bytes (se comprueba Content-Length y, si falta, se lee con tope).
     */
    private suspend fun ApplicationCall.formValues(): Map<String, String>? {
        // A read that fails (the client went away) counts as an empty body, as before; the cap is the Core's.
        val bytes = try {
            receiveBoundedBytes(MaxBodyLength) ?: return null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            ByteArray(0)
        }
        val fromBody = try {
            UiJson.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
                .mapNotNull { (key, value) -> runCatching { value.jsonPrimitive.contentOrNull }.getOrNull()?.let { key to it } }.toMap()
        } catch (_: SerializationException) {
            emptyMap()
        } catch (_: IllegalArgumentException) {
            emptyMap()
        }
        val fromQuery = request.queryParameters.entries().associate { it.key to it.value.firstOrNull().orEmpty() }
        return fromBody + fromQuery
    }

    // Abre la base de la empresa autorizada, corre [block] en IO y responde su resultado como JSON.
    private suspend fun <T> ApplicationCall.respondTenant(access: ModuleAccessService, serializer: KSerializer<T>, block: (Connection) -> T) {
        val companyCode = access.companyCode(this)
            ?: return respond(HttpStatusCode.BadRequest, ModuleAccessErrorResponse("MISSING_COMPANY", tr("La empresa es requerida.")))
        val connection = withContext(Dispatchers.IO) { access.tenantConnectionForCompany(companyCode) }
            ?: return respond(HttpStatusCode.Forbidden, ModuleAccessErrorResponse("TENANT_UNAVAILABLE", tr("No se pudo abrir la empresa.")))
        try {
            val result = connection.use { tenant -> withContext(Dispatchers.IO) { block(tenant) } }
            respondText(UiJson.encodeToString(serializer, localizedPayload(result)), ContentType.Application.Json)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SQLException) {
            log.error("Membresías: falló una pantalla de la empresa {}", companyCode, failure)
            respond(HttpStatusCode.InternalServerError, ModuleAccessErrorResponse("DATABASE_ERROR", tr("No se pudo completar la operación.")))
        } catch (failure: DateTimeException) {
            log.warn("Membresías: fecha inválida en la empresa {}", companyCode, failure)
            respond(HttpStatusCode.BadRequest, ModuleAccessErrorResponse("INVALID_REQUEST", tr("Los datos enviados no son válidos.")))
        } catch (failure: IllegalArgumentException) {
            log.warn("Membresías: datos inválidos en la empresa {}", companyCode, failure)
            respond(HttpStatusCode.BadRequest, ModuleAccessErrorResponse("INVALID_REQUEST", tr("Los datos enviados no son válidos.")))
        } catch (failure: IllegalStateException) {
            log.error("Membresías: estado inesperado en la empresa {}", companyCode, failure)
            respond(HttpStatusCode.InternalServerError, ModuleAccessErrorResponse("UNEXPECTED_STATE", tr("No se pudo completar la operación.")))
        }
    }
}
