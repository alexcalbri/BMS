package com.ideasdeveloper.bms.app.core.session

import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode

// Cualquier 401 a una peticion con token significa que la sesion ya no vale (vencio o fue revocada):
// se cierra localmente y la app regresa al login avisando al usuario.
val SessionExpiry = createClientPlugin("SessionExpiry") {
    onResponse { response ->
        val authorization = response.call.request.headers[HttpHeaders.Authorization]
        if (authorization?.startsWith("Bearer ") == true && response.status == HttpStatusCode.Unauthorized) {
            // Solo cuenta si el token es el de la sesion activa: tras un cambio de empresa el anterior queda revocado.
            SessionStore.expireToken(authorization.removePrefix("Bearer ").trim())
        }
    }
}
