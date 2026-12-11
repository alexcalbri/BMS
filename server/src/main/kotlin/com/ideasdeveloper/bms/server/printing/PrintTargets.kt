package com.ideasdeveloper.bms.server.printing

import com.ideasdeveloper.bms.PrintingIds
import com.ideasdeveloper.bms.server.i18n.localized
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.AlwaysEnabledModules
import com.ideasdeveloper.bms.server.modules.ModuleAccessDecision
import com.ideasdeveloper.bms.server.modules.ModuleAccessErrorResponse
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.modules.ModuleRegistry
import com.ideasdeveloper.bms.server.modules.ServerMcpModuleId
import com.ideasdeveloper.bms.server.navigation.CompanyAccessSlot
import com.ideasdeveloper.bms.server.navigation.CompanyScope
import com.ideasdeveloper.bms.server.navigation.NavigationQuery
import com.ideasdeveloper.bms.server.navigation.ScopeCaller
import com.ideasdeveloper.bms.server.navigation.ScopeCompany
import com.ideasdeveloper.bms.server.navigation.ScopeResolution
import com.ideasdeveloper.bms.server.navigation.respondDenied
import com.ideasdeveloper.bms.ui.UiJson
import com.ideasdeveloper.bms.ui.UiPrintTarget
import com.ideasdeveloper.bms.ui.UiPrintTargetGroup
import com.ideasdeveloper.bms.ui.UiPrintTargets
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import java.util.Optional

/*
 * Destinos de impresión (Core 0.29.0): lo que cada módulo declara para que la app asigne una impresora del equipo a cada uno
 * (GET /modules/print-targets). El servidor no abre ninguna conexión a impresoras ni guarda nada: solo describe y deja leer.
 */

// ── Contrato del módulo ──

/**
 * Los destinos de impresión de un módulo para un usuario ("Recibos", "Cocina"): lo que el usuario puede imprimir ahí, ya filtrado
 * por sus permisos. Se declara en [com.ideasdeveloper.bms.server.modules.ServerModule.printTargets] con un getter.
 *
 * El Core lo llama una vez por petición, solo para módulos instalados, activos en la empresa y que el usuario puede usar, con la
 * conexión de ESA empresa. Devuelve solo claves y nombres (nada de datos del negocio). Las claves cumplen
 * [PrintingIds.TargetKeyPattern]; una que no cumpla se ignora. Los textos pasan por `tr`. Un módulo que falla o tarda más de
 * [PrintTargetLimits.moduleMillis] queda fuera de la respuesta y se registra; nunca rompe a los demás.
 */
interface ModulePrintTargets {
    fun targets(tenant: Connection, access: ModulePermissions): List<UiPrintTarget>
}

// ── Servicio ──

/** Límites de una petición: un módulo que tarda más se deja fuera (y la base cancela sus consultas a la vez). */
data class PrintTargetLimits(
    val moduleMillis: Long = 2_000,
    // Todo lo de la empresa: el acceso y sus módulos.
    val companyMillis: Long = 5_000,
    // Destinos que se conservan por módulo.
    val targetsPerModule: Int = 50,
)

sealed interface PrintTargetsResult {
    data class Found(val targets: UiPrintTargets) : PrintTargetsResult
    data class Denied(val decision: ModuleAccessDecision) : PrintTargetsResult
    data object NotFound : PrintTargetsResult
    data object Unavailable : PrintTargetsResult
}

/**
 * Reúne los destinos de los módulos de la empresa de la sesión con la misma regla de la navegación: la conexión y los permisos del
 * usuario EN esa empresa, módulos activos y permitidos, tope de tiempo por módulo. `canConfigure` sale del permiso en vivo
 * `empresa.printers.manage` (declarado por Empresa, módulo base): el Core lo lee, no nombra a ningún otro módulo.
 */
class PrintTargetService(
    private val registry: ModuleRegistry,
    private val scope: CompanyScope,
    private val limits: PrintTargetLimits = PrintTargetLimits(),
) {
    private val log = LoggerFactory.getLogger(PrintTargetService::class.java)

    suspend fun targets(call: io.ktor.server.application.ApplicationCall): PrintTargetsResult {
        val resolved = when (val result = scope.resolve(call, NavigationQuery.Default)) {
            is ScopeResolution.Denied -> return PrintTargetsResult.Denied(result.decision)
            ScopeResolution.NotFound -> return PrintTargetsResult.NotFound
            is ScopeResolution.Found -> result
        }
        val company = resolved.single ?: return PrintTargetsResult.NotFound
        return load(resolved.caller, company)
    }

    private suspend fun load(caller: ScopeCaller, company: ScopeCompany): PrintTargetsResult {
        // Una conexión por empresa para el acceso y todos sus módulos; se devuelve al terminar (o cuando termine el hilo que aún la tenga).
        val slot = CompanyAccessSlot()
        return try {
            val outcome = withTimeoutOrNull(limits.companyMillis) {
                val granted = runInterruptible(Dispatchers.IO) { scope.accessIn(caller, company)?.let(slot::offer) }
                    ?: return@withTimeoutOrNull PrintTargetsResult.NotFound
                val user = granted.user
                val groups = mutableListOf<UiPrintTargetGroup>()
                for (moduleId in user.enabledModuleIds().sorted()) {
                    if (moduleId in Hidden) continue
                    val definition = registry.definition(moduleId) ?: continue
                    val declared = registry.printTargets(moduleId) ?: continue
                    val permissions = user.permissions(moduleId) ?: continue
                    val read = try {
                        withTimeoutOrNull(limits.moduleMillis) {
                            Optional.ofNullable(runInterruptible(Dispatchers.IO) { granted.read(limits.moduleMillis) { connection -> declared.targets(connection, permissions) } })
                        }
                            ?.orElse(null)
                            .also { if (it == null) log.warn("Destinos de impresion: el modulo '{}' de la empresa '{}' tardo mas de {} ms y se omite.", moduleId, company.code, limits.moduleMillis) }
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Throwable) {
                        if (failure is VirtualMachineError) throw failure
                        log.warn("Destinos de impresion: el modulo '{}' de la empresa '{}' fallo y se omite ({}).", moduleId, company.code, failure.javaClass.simpleName)
                        null
                    }
                    val targets = read.orEmpty().filter { KeyPattern.matches(it.key) && it.label.isNotBlank() }.distinctBy { it.key }
                        .take(limits.targetsPerModule).map { UiPrintTarget(it.key, it.label.trim().take(120)) }
                    if (targets.isNotEmpty()) groups += UiPrintTargetGroup(moduleId, definition.localized().displayName, targets)
                }
                val canConfigure = user.permissions(CompanyModuleId)?.has(PrintingIds.ManagePrinters) == true
                PrintTargetsResult.Found(UiPrintTargets(groups.sortedWith(compareBy({ it.moduleName.lowercase() }, { it.moduleId })), canConfigure))
            }
            outcome ?: PrintTargetsResult.Unavailable.also { log.warn("Destinos de impresion: la empresa '{}' tardo mas de {} ms.", company.code, limits.companyMillis) }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            log.warn("Destinos de impresion: no se pudo leer la empresa '{}' ({}).", company.code, failure.javaClass.simpleName)
            PrintTargetsResult.Unavailable
        } finally {
            slot.close()
        }
    }

    private companion object {
        // Empresa declara el permiso de configurar impresoras; los módulos base no ofrecen destinos.
        const val CompanyModuleId = "empresa"
        val Hidden: Set<String> = AlwaysEnabledModules + ServerMcpModuleId
        val KeyPattern = Regex(PrintingIds.TargetKeyPattern)
    }
}

// ── Ruta ──

/** GET /modules/print-targets: los destinos de impresión del usuario y si puede configurar las impresoras (UiPrintTargets). Solo lectura. */
fun Route.printTargetRoutes(service: PrintTargetService) {
    get("/modules/print-targets") {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        val result = try {
            service.targets(call)
        } catch (_: SQLException) {
            PrintTargetsResult.Unavailable
        }
        when (result) {
            is PrintTargetsResult.Found -> call.respondText(UiJson.encodeToString(UiPrintTargets.serializer(), result.targets), ContentType.Application.Json)
            is PrintTargetsResult.Denied -> call.respondDenied(result.decision)
            PrintTargetsResult.NotFound -> call.respond(HttpStatusCode.NotFound, ModuleAccessErrorResponse("company_not_found", tr("La empresa no está disponible.")))
            PrintTargetsResult.Unavailable -> call.respond(
                HttpStatusCode.ServiceUnavailable,
                ModuleAccessErrorResponse("print_targets_unavailable", tr("No se pudieron cargar los destinos de impresión. Inténtalo más tarde.")),
            )
        }
    }
}
