package com.ideasdeveloper.bms.extensions.cloudbeds

import com.ideasdeveloper.bms.modules.crm.api.CrmActor
import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.modules.crm.api.CrmLead
import com.ideasdeveloper.bms.modules.crm.api.CrmPermissionIds
import com.ideasdeveloper.bms.server.modules.McpPreviewRow
import com.ideasdeveloper.bms.server.modules.McpSchema
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.server.modules.McpToolCall
import com.ideasdeveloper.bms.server.modules.McpToolException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.time.LocalDate
import java.util.UUID

/**
 * Herramientas MCP de Cloudbeds: ajustes (crm.settings) y habitaciones y reservas (crm.leads.manage). Conservan los nombres y textos que
 * tenian dentro del CRM (CRM_EXTENSION_API.md 2.4). La API key solo se escribe en la app: las herramientas usan la guardada, en el servidor.
 */
object CloudbedsMcpTools {
    private const val Confirm = " Confirma con el usuario antes."
    private const val NoCredentials = " Las credenciales (API keys, tokens, secretos) se configuran solo en la app."

    private val leadId = "lead" to McpSchema.uuid("Id del lead.")

    private val stayArguments: Map<String, JsonObject>
        get() = mapOf(
            "start" to McpSchema.date("Entrada."),
            "end" to McpSchema.date("Salida."),
            "adults" to McpSchema.integer("Adultos.", 1, 50),
            "children" to McpSchema.integer("Ninos.", 0, 50),
        )

    val tools = listOf(
        McpTool(
            name = "update_cloudbeds",
            title = "Cambiar integracion Cloudbeds",
            description = "Activa o desactiva Cloudbeds y cambia la propiedad, el metodo de pago de las reservas, el correo de bienvenida y si se archivan " +
                "los leads al salir del hotel. Solo cambia lo enviado.$NoCredentials$Confirm",
            permission = CrmPermissionIds.Settings,
            // Sends something out of the company or changes where it goes (the assistant's confirmation card says so).
            outbound = true,
            preview = { call -> updateCloudbedsPreview(call) },
            inputSchema = McpSchema.obj(
                mapOf(
                    "enabled" to McpSchema.boolean("Activar Cloudbeds."),
                    "propertyId" to McpSchema.string("ID numerico de la propiedad; vacio usa la de la API key."),
                    "paymentMethod" to McpSchema.string("Metodo de pago de las reservas.", CrmCloudbedsStore.paymentLabels.keys.toList()),
                    "welcomeEnabled" to McpSchema.boolean("Enviar correo de bienvenida antes del check-in."),
                    "welcomeTemplate" to McpSchema.string("Nombre de la plantilla de mensaje del correo de bienvenida."),
                    "welcomeDaysBefore" to McpSchema.integer("Dias antes del check-in.", 0, 60),
                    "welcomeHour" to McpSchema.integer("Hora de envio (0 a 23).", 0, 23),
                    "archiveOnCheckout" to McpSchema.boolean("Archivar el lead cuando el huesped sale del hotel."),
                    "defaultCountry" to McpSchema.string("Pais por defecto del huesped, codigo de 2 letras (US, NI); vacio lo quita. Lo usan las reservas automaticas."),
                ),
            ),
        ) { call -> gated(call) { updateCloudbeds(call) } },
        McpTool(
            name = "cloudbeds_test",
            title = "Probar conexion con Cloudbeds",
            description = "Comprueba la conexion con Cloudbeds con la API key guardada.",
            permission = CrmPermissionIds.Settings,
            preview = { call -> cloudbedsTestPreview(call) },
            // Sends something out of the company (the assistant's confirmation card says so).
            outbound = true,
        ) { call -> gated(call) { cloudbedsTest(call) } },
        McpTool(
            name = "search_rooms",
            title = "Buscar habitaciones libres",
            description = "Busca en Cloudbeds las habitaciones libres para unas fechas y huespedes, con el mejor total de su tipo. Sin fechas usa las del lead.",
            permission = CrmPermissionIds.Manage,
            readOnly = true,
            inputSchema = McpSchema.obj(stayArguments + leadId, required = listOf("lead")),
        ) { call -> gated(call) { searchRooms(call) } },
        McpTool(
            name = "assign_room",
            title = "Asignar habitacion a un lead",
            description = "Asigna a un lead visible una habitacion libre (roomId de search_rooms) para la estadia. Las habitaciones de una reserva comparten fechas.",
            permission = CrmPermissionIds.Manage,
            inputSchema = McpSchema.obj(stayArguments + leadId + ("roomId" to McpSchema.string("Id de la habitacion (search_rooms).")), required = listOf("lead", "roomId")),
        ) { call -> gated(call) { assignRoom(call) } },
        McpTool(
            name = "create_reservation",
            title = "Crear reserva en Cloudbeds",
            description = "Crea en Cloudbeds la reserva de las habitaciones elegidas del lead, con los datos de contacto del lead, y gana el lead. " +
                "Es una reserva real en el hotel: muestra el resumen al usuario y espera su confirmacion.",
            permission = CrmPermissionIds.Manage,
            // Sends something out of the company or changes where it goes (the assistant's confirmation card says so).
            outbound = true,
            preview = { call -> reservePreview(call) },
            inputSchema = McpSchema.obj(
                mapOf(
                    leadId,
                    "rooms" to buildJsonObject {
                        put("type", "array")
                        put("description", "Huespedes de cada habitacion elegida.")
                        put(
                            "items",
                            McpSchema.obj(
                                mapOf(
                                    "item" to McpSchema.uuid("Id de la habitacion elegida (get_lead_items)."),
                                    "adults" to McpSchema.integer("Adultos.", 1, 50),
                                    "children" to McpSchema.integer("Ninos.", 0, 50),
                                ),
                                required = listOf("item", "adults"),
                            ),
                        )
                    },
                    "country" to McpSchema.string("Pais del huesped, codigo de 2 letras; vacio usa el pais por defecto de Cloudbeds. Cloudbeds lo exige."),
                    "zip" to McpSchema.string("Codigo postal (opcional)."),
                    "payment" to McpSchema.string("Metodo de pago; por defecto el de la integracion.", CrmCloudbedsStore.paymentLabels.keys.toList()),
                ),
                required = listOf("lead", "rooms"),
            ),
        ) { call -> gated(call) { reserve(call) } },
    )

    private fun result(message: String) = buildJsonObject { put("result", message) }

    private fun text(value: String?) = value?.let(::JsonPrimitive) ?: JsonNull

    private fun shown(value: String?) = value?.takeIf { it.isNotBlank() } ?: "(vacio)"

    private fun change(label: String, before: String?, after: String?) = McpPreviewRow(label, "${shown(before)} -> ${shown(after)}")

    private fun yesNo(value: Boolean) = if (value) "Si" else "No"

    // Every error of the integration becomes a message the agent can act on.
    private fun <T> checked(block: () -> T): T = try {
        CrmHost.checked(block)
    } catch (failure: CloudbedsNotice) {
        throw McpToolException(failure.message.orEmpty())
    } catch (failure: CrmCloudbedsException) {
        throw McpToolException(failure.message.orEmpty())
    }

    // The tool fails with a clear message when the extension is not active in the company.
    private inline fun gated(call: McpToolCall, block: () -> JsonElement): JsonElement {
        CrmHost.extensionInactiveReason(call.tenant, CloudbedsExtensionId)?.let { throw McpToolException(it) }
        return block()
    }

    // The lead the user can see, as the room screens read it.
    private fun visibleLead(call: McpToolCall): CrmLead {
        val scope = CrmHost.scope(call.tenant, call.permissions)
        return CrmHost.lead(call.tenant, call.requiredUuid("lead"))?.takeIf { scope.canSee(it.interestId, it.ownerUserIds) }
            ?: throw McpToolException("Lead no encontrado o no visible para el usuario.")
    }

    // The stay as the room screens read it: dates and guests, defaulting to the lead's dates.
    private fun stayParams(call: McpToolCall): Map<String, String> = buildMap {
        call.date("start")?.let { put("start", it.toString()) }
        call.date("end")?.let { put("end", it.toString()) }
        if (call.has("adults")) put("adults", call.int("adults", 2, 1..50).toString())
        if (call.has("children")) put("children", call.int("children", 0, 0..50).toString())
    }

    private fun updateCloudbeds(call: McpToolCall): JsonElement {
        val keys = listOf("enabled", "propertyId", "paymentMethod", "welcomeEnabled", "welcomeTemplate", "welcomeDaysBefore", "welcomeHour", "archiveOnCheckout", "defaultCountry")
        if (keys.none(call::has)) throw McpToolException("Envia al menos un campo a cambiar.")
        val tenant = call.tenant
        val current = CloudbedsSettingsStore.load(CrmHost, tenant)
        val templates = CrmHost.templates(tenant)
        fun flag(key: String, saved: Boolean) = (if (call.has(key)) call.boolean(key) else saved).toString()
        val payment = if (call.has("paymentMethod")) {
            val wanted = call.string("paymentMethod", 40)
            CrmCloudbedsStore.paymentLabels.entries.firstOrNull { it.key == wanted || it.value.equals(wanted, ignoreCase = true) }?.key
                ?: throw McpToolException("Metodo de pago desconocido. Opciones: ${CrmCloudbedsStore.paymentLabels.keys.joinToString()}.")
        } else {
            current.paymentMethod
        }
        val template = if (call.has("welcomeTemplate")) {
            val wanted = call.string("welcomeTemplate", 200)
            templates.firstOrNull { it.name.equals(wanted, ignoreCase = true) }?.name
                ?: throw McpToolException("No existe la plantilla '$wanted'. Plantillas: ${templates.joinToString { it.name }}.")
        } else {
            templates.firstOrNull { it.id == current.welcomeTemplateId }?.name
        }
        // saveForm reads the whole form; without "apiKey" the stored key is kept.
        val values = buildMap {
            put("enabled", flag("enabled", current.enabled))
            put("propertyId", if (call.has("propertyId")) call.string("propertyId", 30) else current.propertyId.orEmpty())
            put("paymentMethod", CrmCloudbedsStore.paymentLabels[payment].orEmpty())
            put("welcomeEnabled", flag("welcomeEnabled", current.welcomeEnabled))
            template?.let { put("welcomeTemplate", it) }
            put("welcomeDaysBefore", (if (call.has("welcomeDaysBefore")) call.int("welcomeDaysBefore", 1, 0..60) else current.welcomeDaysBefore).toString())
            put("welcomeHour", (if (call.has("welcomeHour")) call.int("welcomeHour", 9, 0..23) else current.welcomeHour).toString())
            put("archiveOnCheckout", flag("archiveOnCheckout", current.archiveOnCheckout))
            put("defaultCountry", if (call.has("defaultCountry")) call.string("defaultCountry", 2) else current.defaultCountry)
        }
        checked { CloudbedsSettingsStore.saveForm(CrmHost, tenant, values, templates, call.activityActor) }
        return result("Cloudbeds guardado.")
    }

    private fun cloudbedsTest(call: McpToolCall): JsonElement =
        result("Conexion correcta con Cloudbeds: ${checked { CrmCloudbeds.test(CrmHost, call.tenant) }}.")

    private fun searchRooms(call: McpToolCall): JsonElement {
        val lead = visibleLead(call)
        val stay = checked { CrmCloudbedsScreens.stay(lead, stayParams(call), LocalDate.now()) }
        val rooms = checked { CrmCloudbeds.availability(CrmHost, call.tenant, stay.start, stay.end, stay.adults, stay.children) }
        return buildJsonObject {
            put("start", stay.start.toString())
            put("end", stay.end.toString())
            put("adults", stay.adults)
            put("children", stay.children)
            putJsonArray("rooms") {
                rooms.forEach { room ->
                    add(buildJsonObject {
                        put("roomId", room.roomId)
                        put("room", room.roomName)
                        put("type", room.roomTypeName)
                        put("maxGuests", room.maxGuests)
                        put("total", text(room.total?.toPlainString()))
                    })
                }
            }
        }
    }

    private fun assignRoom(call: McpToolCall): JsonElement {
        val lead = visibleLead(call)
        val params = stayParams(call)
        val stay = checked { CrmCloudbedsScreens.stay(lead, params, LocalDate.now()) }
        // Names, rate and capacity come from Cloudbeds again, never from the agent.
        val roomId = call.requiredString("roomId", 60)
        val room = checked { CrmCloudbeds.availability(CrmHost, call.tenant, stay.start, stay.end, stay.adults, stay.children) }.firstOrNull { it.roomId == roomId }
            ?: throw McpToolException("Esa habitacion no esta libre para esas fechas y huespedes; usa search_rooms.")
        val roomParams = params + mapOf(
            "start" to stay.start.toString(), "end" to stay.end.toString(), "adults" to stay.adults.toString(), "children" to stay.children.toString(),
            "room" to room.roomId, "type" to room.roomTypeId, "roomName" to room.roomName, "typeName" to room.roomTypeName,
            "total" to room.total?.toPlainString().orEmpty(), "max" to room.maxGuests.toString(),
        )
        return result(checked { CloudbedsItemActions.assignRoom(CrmHost, call.tenant, lead, roomParams, actor(call), LocalDate.now()).message })
    }

    private fun reserve(call: McpToolCall): JsonElement {
        val lead = visibleLead(call)
        val rooms = (call.arguments["rooms"] as? JsonArray) ?: throw McpToolException("'rooms' debe ser una lista.")
        // The reservation form: guests per chosen room, country, zip and the payment label.
        val values = mutableMapOf("country" to call.string("country", 2), "zip" to call.string("zip", 20))
        rooms.forEach { element ->
            val room = element as? JsonObject ?: throw McpToolException("Cada habitacion de 'rooms' debe ser un objeto.")
            fun field(key: String) = (room[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val item = runCatching { UUID.fromString(field("item")) }.getOrNull() ?: throw McpToolException("Cada habitacion necesita el id 'item'.")
            values["adults_$item"] = field("adults")
            values["children_$item"] = field("children")
        }
        if (call.has("payment")) {
            val wanted = call.string("payment", 40)
            values["payment"] = CrmCloudbedsStore.paymentLabels.entries.firstOrNull { it.key == wanted || it.value.equals(wanted, ignoreCase = true) }?.value
                ?: throw McpToolException("Metodo de pago desconocido. Opciones: ${CrmCloudbedsStore.paymentLabels.keys.joinToString()}.")
        }
        val reservation = checked { CloudbedsItemActions.reserve(CrmHost, call.tenant, CrmHost.stages(call.tenant), lead, values, actor(call), confirmedGenericEmail = true) }
        return result(reservation.message)
    }

    private fun actor(call: McpToolCall): CrmActor = CrmHost.actorFor(call)

    private fun updateCloudbedsPreview(call: McpToolCall): List<McpPreviewRow> {
        val keys = listOf("enabled", "propertyId", "paymentMethod", "welcomeEnabled", "welcomeTemplate", "welcomeDaysBefore", "welcomeHour", "archiveOnCheckout", "defaultCountry")
        if (keys.none(call::has)) throw McpToolException("Envia al menos un campo a cambiar.")
        val current = CloudbedsSettingsStore.load(CrmHost, call.tenant)
        val templates = CrmHost.templates(call.tenant)
        val rows = mutableListOf<McpPreviewRow>()
        if (call.has("enabled")) rows += change("Cloudbeds activo", yesNo(current.enabled), yesNo(call.boolean("enabled")))
        if (call.has("propertyId")) rows += change("Propiedad (id)", current.propertyId, call.string("propertyId", 30))
        if (call.has("paymentMethod")) rows += change("Metodo de pago de las reservas", CrmCloudbedsStore.paymentLabels[current.paymentMethod] ?: current.paymentMethod, call.string("paymentMethod", 40))
        if (call.has("welcomeEnabled")) rows += change("Correo de bienvenida", yesNo(current.welcomeEnabled), yesNo(call.boolean("welcomeEnabled")))
        if (call.has("welcomeTemplate")) rows += change("Plantilla de bienvenida", templates.firstOrNull { it.id == current.welcomeTemplateId }?.name, call.string("welcomeTemplate", 200))
        if (call.has("welcomeDaysBefore")) rows += change("Dias antes del check-in", current.welcomeDaysBefore.toString(), call.int("welcomeDaysBefore", 1, 0..60).toString())
        if (call.has("welcomeHour")) rows += change("Hora de envio", current.welcomeHour.toString(), call.int("welcomeHour", 9, 0..23).toString())
        if (call.has("archiveOnCheckout")) rows += change("Archivar al salir del hotel", yesNo(current.archiveOnCheckout), yesNo(call.boolean("archiveOnCheckout")))
        if (call.has("defaultCountry")) rows += change("Pais por defecto del huesped", current.defaultCountry, call.string("defaultCountry", 2))
        val welcomeOn = if (call.has("welcomeEnabled")) call.boolean("welcomeEnabled") else current.welcomeEnabled
        rows += McpPreviewRow(
            "Que se envia y a donde",
            "Las reservas se crean en la propiedad de Cloudbeds de arriba con los datos de contacto de cada lead." +
                if (welcomeOn) " Con el correo de bienvenida activo, cada huesped recibe la plantilla elegida en su correo antes del check-in." else "",
        )
        return rows
    }

    private fun cloudbedsTestPreview(call: McpToolCall): List<McpPreviewRow> = listOf(
        McpPreviewRow("Propiedad (id)", shown(CloudbedsSettingsStore.load(CrmHost, call.tenant).propertyId)),
        McpPreviewRow("Que se envia y a donde", "Una solicitud de prueba a Cloudbeds con la API key guardada. No envia datos de leads."),
    )

    private fun reservePreview(call: McpToolCall): List<McpPreviewRow> {
        val lead = visibleLead(call)
        val rooms = (call.arguments["rooms"] as? JsonArray) ?: throw McpToolException("'rooms' debe ser una lista.")
        val settings = CloudbedsSettingsStore.load(CrmHost, call.tenant)
        val rows = mutableListOf(
            McpPreviewRow("Huesped (lead)", lead.name),
            McpPreviewRow("Correo del huesped (se envia a Cloudbeds)", shown(lead.email.trim())),
            McpPreviewRow("Telefono del huesped (se envia a Cloudbeds)", shown(lead.phone)),
        )
        // Generic address: it is sent to Cloudbeds as the guest's email, so the agent must tell the user before confirming.
        CloudbedsGuestEmail.genericOf(CrmHost, lead.email)?.let { generic ->
            rows += McpPreviewRow(
                "Advertencia: correo generico",
                "El correo del lead es generico ($generic) y se enviara a Cloudbeds como correo del huesped. Se recomienda actualizar el correo del lead antes de reservar.",
            )
        }
        rooms.forEach { element ->
            val room = element as? JsonObject ?: throw McpToolException("Cada habitacion de 'rooms' debe ser un objeto.")
            fun field(key: String) = (room[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val id = runCatching { UUID.fromString(field("item")) }.getOrNull() ?: throw McpToolException("Cada habitacion necesita el id 'item'.")
            val item = CrmHost.findItem(call.tenant, lead.id, id) ?: throw McpToolException("Ese elemento no existe en el lead; revisa get_lead_items.")
            rows += McpPreviewRow(
                "Habitacion", "${item.title}, del ${item.startsOn ?: "?"} al ${item.endsOn ?: "?"}: ${field("adults").ifEmpty { "?" }} adulto(s), ${field("children").ifEmpty { "0" }} nino(s)" +
                    (item.price?.let { ", total $it" } ?: ""),
            )
        }
        rows += McpPreviewRow("Pais", call.string("country", 2).ifEmpty { "por defecto (${shown(settings.defaultCountry)})" })
        rows += McpPreviewRow("Metodo de pago", call.string("payment", 40).ifEmpty { CrmCloudbedsStore.paymentLabels[settings.paymentMethod] ?: settings.paymentMethod })
        rows += McpPreviewRow("Que se envia y a donde", "Se crea una reserva real en Cloudbeds (propiedad ${shown(settings.propertyId)}) con esos datos del huesped, y el lead pasa a ganado.")
        return rows
    }
}
