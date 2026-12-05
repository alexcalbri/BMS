package com.ideasdeveloper.bms.app.features.shell.data

import com.ideasdeveloper.bms.app.core.version.VersionApi
import com.ideasdeveloper.bms.app.core.version.VersionResponse
import com.ideasdeveloper.bms.app.features.activitylog.data.ActivityLogApi
import com.ideasdeveloper.bms.app.features.auth.data.LoginResponse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Consultas de arranque que piden a la vez la barra lateral (AdminEntries) y el panel (DashboardScreen): se hacen una sola vez.
 * Solo se guarda la ultima respuesta, ligada a la sesion exacta (servidor, token, empresa, rol y permisos): otra sesion, otra empresa
 * o un usuario observado («Ver como», con otro token) no reutilizan nada. Las dos pantallas piden en paralelo; la segunda espera a la
 * primera y recibe su resultado.
 */
internal object StartupProbes {
    private data class Key(
        val serverUrl: String,
        val token: String?,
        val companyCode: String?,
        val role: String?,
        val permissions: List<String>,
    )

    private fun keyOf(serverUrl: String, session: LoginResponse?) =
        Key(serverUrl, session?.accessToken, session?.companyCode, session?.role, session?.serverPermissions.orEmpty())

    private val activityLock = Mutex()
    private var activityKey: Key? = null
    private var activityValue = false

    private val versionLock = Mutex()
    private var versionKey: Key? = null
    private var versionValue: VersionResponse? = null

    /** Verdadero si el servidor tiene registro de actividad y el usuario puede leer el de [companyCode] (una sola consulta por sesion). */
    suspend fun activityLogAvailable(serverUrl: String, session: LoginResponse, companyCode: String): Boolean {
        val key = keyOf(serverUrl, session)
        return activityLock.withLock {
            if (activityKey == key) return@withLock activityValue
            val api = ActivityLogApi(serverUrl)
            val available = try {
                api.supported() && (session.role == "business_owner" || api.canReadCompany(session.accessToken, companyCode))
            } finally {
                api.close()
            }
            // Una cancelacion a medias daria un falso que no es real: no se guarda.
            coroutineContext.ensureActive()
            activityKey = key
            activityValue = available
            available
        }
    }

    /** Respuesta de /version pedida con la sesion; no se guarda si falla (null) para poder reintentar. */
    suspend fun version(serverUrl: String, session: LoginResponse?): VersionResponse? {
        val key = keyOf(serverUrl, session)
        return versionLock.withLock {
            if (versionKey == key) versionValue?.let { return@withLock it }
            val api = VersionApi(serverUrl)
            val version = try {
                api.version(session?.accessToken)
            } finally {
                api.close()
            }
            coroutineContext.ensureActive()
            if (version != null) {
                versionKey = key
                versionValue = version
            }
            version
        }
    }
}
