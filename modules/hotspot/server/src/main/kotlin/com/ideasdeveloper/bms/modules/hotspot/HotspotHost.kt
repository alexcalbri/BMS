package com.ideasdeveloper.bms.modules.hotspot

import com.ideasdeveloper.bms.modules.hotspot.api.ControllerSettings
import com.ideasdeveloper.bms.modules.hotspot.api.HotspotControllerHost
import com.ideasdeveloper.bms.modules.hotspot.api.HotspotControllerValidation
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiField
import com.ideasdeveloper.bms.ui.UiForm
import com.ideasdeveloper.bms.ui.UiRequest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.sql.Connection

/**
 * Lo que el hotspot le entrega a UN controlador de red (BOUNDARY_CLEANUP.md 2.1): sus valores, guardarlos con la actividad registrada,
 * el formulario estandar y las rutas de sus pasos. Nada mas del hotspot sale de aqui.
 */
internal class HotspotHost(private val controllerId: String) : HotspotControllerHost {
    private fun controller() = HotspotModuleExtensions.providerFor(controllerId)
        ?: throw HotspotControllerValidation(tr("La extension del controlador de red no responde."))

    override fun settings(tenant: Connection): ControllerSettings = HotspotSettingsRepository.load(tenant).forController(controller())

    override fun store(tenant: Connection, actor: ActivityActor, changes: Map<String, String>): ControllerSettings {
        val controller = controller()
        val own = controller.fields.map { it.key }.toSet()
        val current = HotspotSettingsRepository.load(tenant)
        val updated = try {
            HotspotSettingsRepository.merge(current, JsonObject(changes.filterKeys { it in own }.mapValues { JsonPrimitive(it.value) }), controllerId)
        } catch (failure: HotspotValidationException) {
            throw HotspotControllerValidation(failure.message.orEmpty())
        }
        try {
            HotspotActivity.saveSettings(tenant, actor, current, updated)
        } catch (failure: HotspotValidationException) {
            throw HotspotControllerValidation(failure.message.orEmpty())
        }
        return updated.forController(controller)
    }

    override fun settingsForm(controllerId: String, fields: List<UiField>, canManage: Boolean, values: Map<String, String>): UiForm =
        HotspotScreens.settingsForm("settings", controllerId, fields, canManage, values)

    override fun stepRequest(controllerId: String, step: String, id: String?): UiRequest = UiRequest(
        route = "${HotspotScreens.UiRoute}/settings",
        params = buildMap {
            put(controllerId, step)
            if (id != null) put("id", id)
        },
        formId = controllerId,
    )

    override fun isActive(tenant: Connection, controllerId: String): Boolean = HotspotIntegrations.controller(tenant)?.id == controllerId
}
