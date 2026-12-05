package com.ideasdeveloper.bms.app.features.shell.data

import com.ideasdeveloper.bms.app.core.version.VersionApi
import com.ideasdeveloper.bms.app.core.version.VersionResponse
import com.ideasdeveloper.bms.app.features.activitylog.data.ActivityLogApi
import com.ideasdeveloper.bms.app.features.auth.data.LoginResponse
import com.ideasdeveloper.bms.app.features.company.data.CompanyApi
import com.ideasdeveloper.bms.app.features.company.data.SwitchTargetsResponse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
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

    private val targetsLock = Mutex()
    private var targetsKey: Pair<Key, String?>? = null
    private var targetsValue: SwitchTargetsResponse? = null
    private var targetsAt: TimeMark? = null

    // Las empresas a las que puede cambiar la lista cambian con poca frecuencia, pero se pueden crear o renombrar desde la propia app:
    // la respuesta solo se reutiliza unos segundos (lo que tardan en pedirla a la vez el panel y la pantalla del modulo).
    private val targetsTtl = 5.seconds

    /**
     * Respuesta de /auth/switch-targets de la sesion y la empresa dadas. La reutilizan las pantallas que la piden casi a la vez
     * (el panel y la de un modulo); con otra sesion, otro token, otra empresa o pasados unos segundos se vuelve a pedir. Los
     * fallos (CompanyException) no se guardan y los ve cada quien que pide.
     */
    suspend fun switchTargets(serverUrl: String, session: LoginResponse, companyCode: String?): SwitchTargetsResponse {
        val key = keyOf(serverUrl, session) to companyCode
        return targetsLock.withLock {
            val value = targetsValue
            val at = targetsAt
            if (targetsKey == key && value != null && at != null && at.elapsedNow() < targetsTtl) return@withLock value
            val api = CompanyApi(serverUrl)
            val targets = try {
                api.switchTargets(session.accessToken, companyCode)
            } finally {
                api.close()
            }
            coroutineContext.ensureActive()
            targetsKey = key
            targetsValue = targets
            targetsAt = TimeSource.Monotonic.markNow()
            targets
        }
    }

    /** Olvida la lista de empresas guardada (al cambiar el nombre del servidor). */
    suspend fun forgetSwitchTargets() {
        // Bajo el mismo candado que la escritura: una consulta en vuelo no deja a medias la lista olvidada (la espera a que termine).
        targetsLock.withLock {
            targetsKey = null
            targetsValue = null
            targetsAt = null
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
