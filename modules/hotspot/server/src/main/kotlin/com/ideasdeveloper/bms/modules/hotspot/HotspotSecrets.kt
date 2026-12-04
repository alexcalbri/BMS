package com.ideasdeveloper.bms.modules.hotspot

import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.security.SecretBox
import com.ideasdeveloper.bms.server.security.SecretDecryptionException
import com.ideasdeveloper.bms.server.security.SecretMigration
import com.ideasdeveloper.bms.server.security.SecretsUnavailableException
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap

/**
 * Sellado en reposo de los campos secretos de los controladores de red (los `settingFields` con `secret = true`, BOUNDARY_CLEANUP.md 10, P-L1).
 * El hotspot sella al guardar y abre al leer con la llave de datos de la empresa; la extension solo ve el valor ya abierto en [com.ideasdeveloper.bms.modules.hotspot.api.ControllerSettings].
 * El valor sellado es el de [SecretBox] (`enc:v1:<base64>`), en la misma columna; lo que no lleva ese prefijo es un valor anterior en claro, que se
 * usa tal cual y se sella en el siguiente guardado y en [sealPending]. Nada de lo que hay aqui escribe un valor en un mensaje o un log.
 */
object HotspotSecrets {
    private val log = LoggerFactory.getLogger(HotspotSecrets::class.java)

    // La pone HotspotServerModule.routes con ModuleAccessService.secrets; nula en pruebas sin cifrado.
    @Volatile
    var box: SecretBox? = null

    val UnavailableMessage = msg("No se puede guardar la API key: falta la llave maestra del servidor (BMS_MASTER_KEY). Avisa al dueno del servidor.")
    private val InvalidMessage = msg("El valor del secreto no es valido.")
    private val UnsealableMessage = msg("No se puede guardar la API key: la llave maestra del servidor no abre la llave de datos de la empresa (BMS_MASTER_KEY distinta). Avisa al dueno del servidor.")
    private val UnreadableText = msg("No se puede leer la API key guardada (revisa BMS_MASTER_KEY)")

    /** El texto que el formulario muestra en lugar de una key sellada que no se puede abrir; enviado de vuelta sin cambios, la conserva. */
    val UnreadableFormText: String get() = tr(UnreadableText)
    fun isUnreadableFormText(value: String): Boolean = value == UnreadableFormText || value == UnreadableText

    /**
     * Un valor tecleado nunca puede ser un valor ya sellado: el hotspot solo recibe secretos abiertos (y los que no se pueden abrir los conserva
     * aparte). Se rechaza antes de cualquier otro cambio; el mensaje no repite el valor.
     */
    fun rejectSealedPrefix(typed: String) {
        if (typed.startsWith(SecretBox.SealedPrefix)) throw HotspotValidationException(tr(InvalidMessage))
    }

    /** El resultado de leer una columna secreta: [value] abierto (o en claro heredado), o [unreadableRaw] si esta sellado y no se puede abrir. */
    class Opened(val value: String?, val unreadableRaw: String? = null)

    private val warnedAt = ConcurrentHashMap<String, Long>()
    private const val WarnEveryMillis = 5 * 60 * 1000L

    /** Abre [raw]. Sellado sin poder abrirlo (sin llave maestra o con otra): falla en cerrado (valor null) y avisa en el log, sin el valor. */
    fun open(tenant: Connection, key: String, raw: String?): Opened {
        if (raw.isNullOrEmpty() || !raw.startsWith(SecretBox.SealedPrefix)) return Opened(raw)
        val secrets = box
        try {
            if (secrets == null) throw SecretsUnavailableException()
            return Opened(secrets.open(tenant, raw))
        } catch (failure: SecretsUnavailableException) {
            warn(tenant, key, "falta BMS_MASTER_KEY")
        } catch (failure: SecretDecryptionException) {
            warn(tenant, key, "la llave maestra o la de datos no abre el valor")
        }
        return Opened(null, raw)
    }

    private fun warn(tenant: Connection, key: String, reason: String) {
        val database = runCatching { tenant.catalog }.getOrNull().orEmpty()
        val now = System.currentTimeMillis()
        val last = warnedAt[database + key]
        if (last != null && now - last < WarnEveryMillis) return
        warnedAt[database + key] = now
        log.error("Hotspot {}: no se puede abrir el secreto {} del controlador de red ({}); el controlador queda sin configurar hasta escribirlo de nuevo o restaurar la llave.", database, key, reason)
    }

    /** Falla con un mensaje claro si no se puede sellar un valor nuevo (sin llave maestra no se guarda nada en claro). */
    fun requireKey() {
        if (box?.available != true) throw HotspotValidationException(tr(UnavailableMessage))
    }

    /**
     * El valor a guardar de [plain]: sellado. Sin llave solo se acepta el valor en claro que ya estaba guardado ([storedRaw], dato anterior que
     * no cambia); uno nuevo falla y no se guarda.
     */
    fun seal(tenant: Connection, plain: String, storedRaw: () -> String?): String {
        // Ningun camino de escritura (formulario, MCP, extension) sella o guarda un valor tecleado con el prefijo reservado.
        rejectSealedPrefix(plain)
        val secrets = box
        if (secrets != null && secrets.available) {
            try {
                return secrets.seal(tenant, plain)
            } catch (failure: SecretsUnavailableException) {
                // Cae al caso sin llave.
            } catch (failure: IllegalArgumentException) {
                // Un valor con el prefijo reservado que no abre con la llave de esta empresa.
                throw HotspotValidationException(tr(InvalidMessage))
            } catch (failure: SecretDecryptionException) {
                // Otra BMS_MASTER_KEY: no hay forma de sellar. Un valor en claro que ya estaba guardado se conserva tal cual (no guarda nada
                // nuevo en claro y otros ajustes siguen guardandose); uno nuevo se rechaza con un mensaje claro.
                if (storedRaw() == plain) return plain
                throw HotspotValidationException(tr(UnsealableMessage))
            }
        }
        if (storedRaw() == plain) return plain
        throw HotspotValidationException(tr(UnavailableMessage))
    }

    /**
     * Sella las columnas secretas de los controladores enlazados que sigan en claro. Idempotente (lo ya sellado no se toca) y sin efecto sin
     * llave maestra. Nunca lanza: un fallo se registra (sin el valor) y la empresa sigue. Devuelve cuantos valores sello.
     */
    fun sealPending(tenant: Connection, secrets: SecretBox, companyCode: String): Int {
        if (!secrets.available) return 0
        return try {
            val existing = tenant.prepareStatement("SELECT column_name FROM information_schema.columns WHERE table_schema = current_schema() AND table_name = 'hotspot_settings'").use { query ->
                query.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
            }
            val columns = HotspotModuleExtensions.fields().filter { it.secret && it.column in existing && it.column !in ReservedSettingsColumns }.map { it.column }.distinct()
            if (columns.isEmpty()) 0 else SecretMigration.sealColumns(tenant, secrets, "hotspot_settings", listOf("id"), columns)
        } catch (failure: Exception) {
            // Solo la clase: el mensaje de un fallo de SQL o de cifrado podria acercarse al valor.
            log.error("Hotspot {}: no se pudieron sellar los secretos del controlador de red ({}).", companyCode, failure.javaClass.simpleName)
            0
        }
    }
}
