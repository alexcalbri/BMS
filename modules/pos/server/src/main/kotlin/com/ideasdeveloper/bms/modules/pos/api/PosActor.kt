// Quien hace una operacion del Punto de venta: su identidad, sus permisos en vivo y su fila del registro de actividad.

package com.ideasdeveloper.bms.modules.pos.api

import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import java.util.UUID

/** [name] es el nombre visible; [activity] es quien figura en el registro de actividad de la empresa. */
data class Actor(val userId: UUID?, val name: String, val permissions: ModulePermissions, val activity: ActivityActor) {
    val isOwner: Boolean get() = permissions.businessOwner || permissions.serverOwner

    fun can(permission: String): Boolean = isOwner || permissions.has(permission)
}
