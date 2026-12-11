// Guardas de las escrituras del Punto de venta: el permiso se comprueba en el servidor y "Ver como" nunca escribe.

package com.ideasdeveloper.bms.modules.pos

import com.ideasdeveloper.bms.modules.pos.api.Actor
import com.ideasdeveloper.bms.modules.pos.api.PosValidationException
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.viewas.ViewAsContext

internal object PosGuards {
    /** Que [actor] tenga alguno de [permissions] (el dueno del negocio y el del servidor los tienen todos). */
    fun require(actor: Actor, vararg permissions: String) {
        if (permissions.none { actor.can(it) }) throw PosValidationException(tr("No tienes permiso para esta accion."))
    }

    /** Si [permissions] (los de la peticion, antes de abrir la base) incluye [permission]: el dueno del negocio y el del servidor tienen todos. */
    fun allows(permissions: ModulePermissions, permission: String): Boolean = permissions.businessOwner || permissions.serverOwner || permissions.has(permission)

    /** Una escritura: exige el permiso y rechaza mientras se ve la app como otro usuario ([what] dice que se intentaba hacer). */
    fun write(actor: Actor, what: String, vararg permissions: String) {
        ViewAsContext.requireNotObserving(what)
        require(actor, *permissions)
    }
}
