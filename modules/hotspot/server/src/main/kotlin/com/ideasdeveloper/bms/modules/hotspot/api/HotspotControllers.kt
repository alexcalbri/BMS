package com.ideasdeveloper.bms.modules.hotspot.api

import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.ui.UiField
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiRequest
import java.sql.Connection

/**
 * Lo unico del hotspot que una extension de controlador de red puede usar (BOUNDARY_CLEANUP.md 2.1). Todo lo que no esta en este
 * paquete es interno del hotspot y puede cambiar sin aviso.
 */
const val HotspotModuleId = "hotspot"

/** Permisos del hotspot que una extension puede comprobar o declarar en sus herramientas. */
object HotspotPermissionIds {
    const val SettingsView = "hotspot.settings.view"
    const val SettingsManage = "hotspot.settings.manage"
}

/** Tiempos y limites del acceso de un visitante; los fija el hotspot y el controlador solo los aplica. */
data class GuestLimits(val accessMinutes: Int, val dataLimitMb: Int, val rxKbps: Int, val txKbps: Int)

/**
 * Lo que el controlador recibe en cada llamada: sus valores propios por clave de formulario ("<id>ApiKey" -> valor abierto) y los
 * limites del acceso. Solo trae los campos que el propio controlador declaro en [NetworkControllerProvider.settingFields].
 *
 * Los valores pueden ser secretos: el texto de esta clase no los muestra nunca.
 */
class ControllerSettings(val values: Map<String, String?>, val limits: GuestLimits) {
    /** El valor de [key], o null si no esta guardado o esta en blanco. */
    fun value(key: String): String? = values[key]?.takeIf { it.isNotBlank() }

    override fun toString(): String = "ControllerSettings(keys=${values.keys.sorted()}, limits=$limits)"
}

/**
 * Resultado de pedirle al controlador que deje entrar a un dispositivo. [wrongNetwork] marca el rechazo porque el dispositivo no esta en
 * la red WiFi para la que se abrio el portal. [message] se guarda tal cual (siempre en espanol).
 */
data class GuestAuthorization(val authorized: Boolean, val message: String, val wrongNetwork: Boolean = false)

/** Un dispositivo invitado conectado ahora al controlador; [ssid] es "" si va por cable. */
data class ConnectedGuest(val mac: String, val ssid: String, val authorized: Boolean)

/** El controlador no pudo hacer lo pedido; su mensaje se muestra a quien configura. */
class NetworkControllerException(message: String) : Exception(message)

/**
 * Un ecosistema de red con el que el hotspot sabe trabajar (el de la extension instalada). Hay uno activo por empresa, elegido en Integraciones; el portal y
 * los ajustes solo hablan con esta interfaz.
 */
interface NetworkController {
    val id: String
    val name: String
    val description: String

    fun isConfigured(settings: ControllerSettings): Boolean

    /**
     * Deja entrar a [mac] solo si el controlador la ve conectada a [ssid] ("" para un invitado por cable), la red para la que el portal
     * eligio el acceso. Lo que no pueda confirmar se rechaza.
     */
    fun authorizeGuest(settings: ControllerSettings, mac: String, ssid: String): GuestAuthorization

    /** Termina el acceso de [mac]. `authorized = true` significa que el dispositivo ya no tiene acceso, tambien si ya no esta conectado. */
    fun disconnectGuest(settings: ControllerSettings, mac: String): GuestAuthorization

    /** SSID configurados en el controlador, para elegirlos en Redes WiFi. Lanza [NetworkControllerException]. */
    fun wifiNetworks(settings: ControllerSettings): List<String>

    /** Invitados conectados ahora, con el SSID de cada uno. Lanza [NetworkControllerException]. */
    fun connectedGuests(settings: ControllerSettings): List<ConnectedGuest>
}

/** Un campo de ajustes del controlador que el hotspot guarda por el. */
data class ControllerSettingField(
    /** Clave de formulario y de mezcla: "<id>ConsoleId". Debe empezar por el id del controlador. */
    val key: String,
    /** Columna heredada de hotspot_settings: "<id>_console_id". Debe empezar por "<id>_" y existir. */
    val column: String,
    /**
     * Con mascara "********": vacio o la mascara conserva lo guardado y el valor nunca se devuelve al cliente. Desde el hotspot 0.18.0 el
     * hotspot tambien lo guarda sellado con la llave de datos de la empresa (en la misma columna) y lo abre al leer: el controlador solo
     * recibe el valor abierto en [ControllerSettings] y no necesita sellar nada. Sin llave maestra el hotspot no guarda un valor nuevo.
     */
    val secret: Boolean = false,
)

/** Una validacion del hotspot que el controlador debe mostrar a quien configura. */
class HotspotControllerValidation(message: String) : Exception(message)

/** Lo que el hotspot ofrece al controlador para dibujar y guardar, sin exponer sus internos. */
interface HotspotControllerHost {
    /** Los valores guardados del controlador y los limites del acceso. */
    fun settings(tenant: Connection): ControllerSettings

    /**
     * Valida (con [NetworkControllerProvider.validate]), guarda y registra en una transaccion los [changes] de los campos del
     * controlador (la actividad la escribe el hotspot y luego [NetworkControllerProvider.recordConfiguration]). Lanza
     * [HotspotControllerValidation]. Devuelve lo guardado.
     */
    fun store(tenant: Connection, actor: ActivityActor, changes: Map<String, String>): ControllerSettings

    /** El formulario estandar de ajustes del hotspot con id = [controllerId]. */
    fun settingsForm(controllerId: String, fields: List<UiField>, canManage: Boolean, values: Map<String, String>): UiForm

    /** UiRequest("/modules/hotspot/ui/settings", params = {controllerId: step, "id": id}, formId = controllerId). */
    fun stepRequest(controllerId: String, step: String, id: String? = null): UiRequest

    /** Si [controllerId] es el controlador de red activo de la empresa. */
    fun isActive(tenant: Connection, controllerId: String): Boolean
}

/** Lo que recibe el controlador al dibujar su parte de la pantalla de ajustes o al ejecutar un paso. */
data class ControllerScreenContext(val tenant: Connection, val canManage: Boolean, val values: Map<String, String>, val host: HotspotControllerHost)

/** El resultado de un paso: un aviso con su tono (un valor de `UiTone`) y, si hace falta, un panel que el hotspot muestra tras las tarjetas del controlador. */
data class ControllerStepResult(val notice: String, val tone: String, val panel: UiNode? = null)

/**
 * Lo implementa una extension para aportar un [NetworkController] sin que el hotspot dependa de su codigo. El hotspot enlaza las
 * extensiones habilitadas al arrancar y llama cada parte con una guarda: si falla, se aisla esa extension y el hotspot sigue.
 */
interface NetworkControllerProvider {
    fun controller(): NetworkController

    /** Los campos de ajustes propios del controlador, guardados en columnas de hotspot_settings. */
    val settingFields: List<ControllerSettingField> get() = emptyList()

    /** Mensaje de error o null. Se llama con los valores ya mezclados del controlador. */
    fun validate(values: Map<String, String?>): String? = null

    /** Tarjetas de la pantalla de ajustes mientras este controlador esta activo; [panels] son los paneles del ultimo paso. */
    fun settingsCards(context: ControllerScreenContext, panels: List<UiNode>): List<UiNode> = emptyList()

    /** Un paso de configuracion (POST settings?<id>=<step>&id=...). [posted] es lo que envio el formulario <id>. Null si no hay pasos. */
    fun setupStep(context: ControllerScreenContext, actor: ActivityActor, step: String, id: String?, posted: Map<String, String>): ControllerStepResult? = null

    /** Herramientas MCP; su nombre DEBE empezar por "<id>_" (el hotspot las cualifica como hotspot_<nombre>). */
    fun mcpTools(host: HotspotControllerHost): List<McpTool> = emptyList()

    /** Frase que se anade a las instrucciones MCP del hotspot (por ejemplo, sobre sus credenciales). */
    val mcpInstructions: String get() = ""

    /** Registra los cambios de la configuracion de este controlador (sus claves, con los secretos sin valor), en la transaccion de [connection]. */
    fun recordConfiguration(connection: Connection, actor: ActivityActor, before: ControllerSettings, after: ControllerSettings) = Unit
}
