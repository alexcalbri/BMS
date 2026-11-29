package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.server.i18n.msg
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.security.SecretBox
import com.ideasdeveloper.bms.server.security.SecretDecryptionException
import com.ideasdeveloper.bms.server.security.SecretMigration
import com.ideasdeveloper.bms.server.security.SecretsUnavailableException
import java.sql.Connection
import com.ideasdeveloper.bms.modules.crm.CrmMail
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
/**
 * Cifrado de los secretos del CRM (tokens, claves de API, contrasenas de correo). Toda lectura pasa por [open] y toda
 * escritura por [seal]; las pantallas y las herramientas MCP siguen mostrando solo la mascara. La llave de datos es la de
 * la base de la conexion que se pasa (cada empresa tiene la suya, y el espacio del servidor tambien).
 */
object CrmSecrets {
    // La pone CrmServerModule.routes con ModuleAccessService.secrets; nula en pruebas sin cifrado.
    @Volatile
    var box: SecretBox? = null

    val UnavailableMessage = msg("No se pueden guardar secretos: falta la llave maestra del servidor (BMS_MASTER_KEY). Avisa al dueno del servidor.")

    // Un secreto cifrado que no se puede abrir (llave maestra ausente o distinta) se lee como "unreadable:" + el valor crudo:
    // asi nunca se confunde con vacio y un guardado posterior lo reescribe tal cual en vez de borrarlo.
    const val UnreadablePrefix = "unreadable:"
    const val UnreadableText = "No se puede leer el secreto guardado (revisa BMS_MASTER_KEY)"

    fun isUnreadable(value: String?): Boolean = value != null && value.startsWith(UnreadablePrefix)

    /** Lo que muestran las pantallas: vacio, la mascara, o el aviso de que el secreto guardado no se puede leer. */
    fun mask(value: String?): String = when {
        value.isNullOrBlank() -> ""
        isUnreadable(value) -> UnreadableText
        else -> CrmMail.SecretMask
    }

    /** Valores de un formulario que significan "no cambiar el secreto": la mascara y el aviso de ilegible. */
    fun isPlaceholder(value: String?): Boolean = value == CrmMail.SecretMask || value == UnreadableText

    /** Valor en claro; lo que aun esta sin cifrar (anterior a la migracion) se devuelve tal cual. Sin poder descifrarlo, [UnreadablePrefix] + crudo. */
    fun open(tenant: Connection, value: String?): String? {
        if (value.isNullOrEmpty()) return value
        val sealed = value.startsWith(SecretBox.SealedPrefix)
        if (!sealed) return value
        val secrets = box ?: return UnreadablePrefix + value
        return try {
            secrets.open(tenant, value)
        } catch (failure: SecretsUnavailableException) {
            UnreadablePrefix + value
        } catch (failure: SecretDecryptionException) {
            UnreadablePrefix + value
        }
    }

    /**
     * Valor para guardar, cifrado con la llave de la base. Vacio o nulo se guarda como esta; un secreto ilegible se reescribe tal cual
     * (el crudo). Sin caja de cifrado o sin llave no se guarda nada en claro: falla.
     */
    fun seal(tenant: Connection, value: String?): String? {
        if (value.isNullOrEmpty()) return value
        if (isUnreadable(value)) return value.removePrefix(UnreadablePrefix)
        val secrets = box ?: throw CrmValidationException(tr(UnavailableMessage))
        return try {
            secrets.seal(tenant, value)
        } catch (failure: SecretsUnavailableException) {
            throw CrmValidationException(tr(UnavailableMessage))
        }
    }

    /** Una columna de secretos de una tabla del CRM. */
    data class Column(val table: String, val idColumns: List<String>, val secretColumns: List<String>)

    /** Todas las columnas con secretos de la base de una empresa. */
    val tenantColumns = listOf(
        Column("crm_settings", listOf("id"), listOf("translation_api_key")),
        Column("crm_mail_settings", listOf("id"), listOf("imap_password")),
    )

    /** Columnas del espacio del servidor: ninguna (las apps de integraciones del dueno del servidor viven en sus extensiones, que las sellan al guardar). */
    val serverColumns: List<Column> = emptyList()

    /** Cifra lo que siga en claro en [columns]; devuelve cuantos valores cifro. Sin llave no hace nada. */
    fun sealAll(tenant: Connection, secrets: SecretBox, columns: List<Column>): Int {
        if (!secrets.available) return 0
        return columns.sumOf { SecretMigration.sealColumns(tenant, secrets, it.table, it.idColumns, it.secretColumns) }
    }

    /**
     * Una pasada del trabajo de arranque en una empresa: cifra los secretos del CRM que sigan en claro. Idempotente. Sin llave maestra no
     * hace nada y la marca queda pendiente, para cifrar despues. Devuelve cuantos secretos cifro.
     */
    fun migrateTenant(tenant: java.sql.Connection, secrets: SecretBox): Int {
        val done = tenant.prepareStatement("SELECT extensions_migrated_at IS NOT NULL FROM crm_settings WHERE id = 1").use { query ->
            query.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
        }
        if (done || !secrets.available) return 0
        // Los secretos de las extensiones los sella cada extension al guardar.
        val sealed = sealAll(tenant, secrets, tenantColumns)
        tenant.prepareStatement(
            "INSERT INTO crm_settings (id, extensions_migrated_at) VALUES (1, CURRENT_TIMESTAMP) ON CONFLICT (id) DO UPDATE SET extensions_migrated_at = CURRENT_TIMESTAMP"
        ).use { it.executeUpdate() }
        return sealed
    }
}

