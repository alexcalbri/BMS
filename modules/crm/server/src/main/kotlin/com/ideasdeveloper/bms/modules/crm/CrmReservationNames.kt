package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.modules.crm.providers.CrmProviderGuard
import com.ideasdeveloper.bms.server.i18n.tr

/**
 * Como llama el CRM, en sus textos, al sistema de reservas: el nombre que le da la extension enlazada que lo gestiona
 * ([com.ideasdeveloper.bms.modules.crm.api.CrmReservationProvider.reservationSystemName], p. ej. "Cloudbeds") o, sin extension,
 * un texto generico. El CRM no nombra a ninguna extension en sus textos: con la extension instalada la gente ve lo mismo de siempre.
 */
object CrmReservationNames {
    /** El nombre de la extension enlazada, o null si no hay extension de reservas o no dice su nombre. */
    fun name(): String? {
        val provider = CrmModuleExtensions.reservationProvider() ?: return null
        return CrmProviderGuard.call(provider.extensionId, "reservationSystemName", "") { provider.reservationSystemName }.trim().takeIf { it.isNotEmpty() }
    }

    /** [block] con el nombre de la extension, o null sin ella: `named { tr("... {0} ...", it) } ?: tr("texto generico")`. */
    inline fun <T> named(block: (String) -> T): T? = name()?.let(block)

    /** "Cloudbeds" o, sin extension, "el sistema de reservas" (en el idioma de quien lee). */
    fun system(): String = name() ?: tr("el sistema de reservas")

    /** Como [system] para el inicio de una frase: "Cloudbeds" o "El sistema de reservas". */
    fun systemCapital(): String = name() ?: tr("El sistema de reservas")

    /** Como [system] para un texto que se guarda o va a un agente, siempre en el idioma de origen (espanol). */
    fun systemSource(): String = name() ?: "el sistema de reservas"

    /** Como [systemSource] para el inicio de una frase. */
    fun systemSourceCapital(): String = name() ?: "El sistema de reservas"

    /** El texto de la accion [id] que da su extension, o [generic] si ninguna la atiende (o si falla: un texto no debe romper la pantalla). */
    fun actionLabel(id: String, generic: String): String = try {
        CrmModuleExtensions.providerFor(id)?.actionSpecs()?.firstOrNull { it.id == id }?.label?.takeIf { it.isNotBlank() } ?: generic
    } catch (failure: Exception) {
        generic
    } catch (failure: LinkageError) {
        generic
    }
}
