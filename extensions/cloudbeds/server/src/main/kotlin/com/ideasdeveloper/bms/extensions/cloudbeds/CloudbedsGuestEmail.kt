package com.ideasdeveloper.bms.extensions.cloudbeds

import com.ideasdeveloper.bms.modules.crm.api.CrmHost
import com.ideasdeveloper.bms.server.i18n.tr

/**
 * Que correo de huesped recibe Cloudbeds. Un lead sin correo real tiene un correo generico del CRM (fp1@verifyemail.com): a Cloudbeds SI se envia como
 * correo del huesped, pero solo despues de avisar y confirmar. La regla "nunca se escribe a un generico" no cambia: la bienvenida sigue sin enviarse.
 */
object CloudbedsGuestEmail {
    /** Parametro de la peticion de reservar con el que el cliente confirma el aviso del correo generico. */
    const val ConfirmParam = "confirmGenericEmail"

    /**
     * [send]: el correo que va a Cloudbeds y se guarda en la reserva. [needsConfirmation]: el correo es generico y falta la confirmacion: no se reserva.
     * [generic]: el correo del lead es generico (confirmado o no).
     */
    data class Decision(val send: String, val needsConfirmation: Boolean, val generic: Boolean)

    /** Logica pura: [email] es el correo del lead y [real] lo que queda de el sin los genericos (CrmHost.externalEmail). */
    fun decide(email: String, real: String, confirmed: Boolean): Decision {
        val generic = email.isNotBlank() && real.isEmpty()
        return when {
            !generic -> Decision(real, needsConfirmation = false, generic = false)
            confirmed -> Decision(email.trim(), needsConfirmation = false, generic = true)
            else -> Decision("", needsConfirmation = true, generic = true)
        }
    }

    fun decide(host: CrmHost, email: String, confirmed: Boolean): Decision = decide(email, host.externalEmail(email), confirmed)

    /** El correo generico del lead, o null si no lo es (vacio o real). */
    fun genericOf(host: CrmHost, email: String): String? = email.trim().takeIf { decide(host, it, confirmed = false).generic }

    /** El aviso que ve el usuario antes de reservar con un correo generico. */
    fun warning(email: String): String =
        tr("Este lead tiene un correo generico ({0}). Se enviara a Cloudbeds como correo del huesped. Se recomienda actualizar el correo del lead antes de reservar.", email)
}
