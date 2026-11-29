package com.ideasdeveloper.bms.extensions.cloudbeds

import com.ideasdeveloper.bms.server.i18n.msg
/** Constantes de Cloudbeds. Los ajustes los guarda esta extension en su propia tabla (ext_cloudbeds__settings). */
object CrmCloudbedsStore {
    /** Origen (source) de los items de lead que vienen de Cloudbeds. */
    const val Source = "cloudbeds"

    val paymentLabels = linkedMapOf("cash" to msg("Efectivo"), "credit" to msg("Tarjeta"), "ebanking" to msg("Transferencia"), "pay_pal" to "PayPal")

    /** A guest country as Cloudbeds takes it: ISO 3166-1 alpha-2. */
    val CountryCode = Regex("^[A-Z]{2}$")
}
