package com.ideasdeveloper.bms.modules.compras.api

import com.ideasdeveloper.bms.modules.compras.ComprasAttachments
import com.ideasdeveloper.bms.modules.compras.ComprasImportEngine
import com.ideasdeveloper.bms.modules.compras.ComprasMoney
import com.ideasdeveloper.bms.modules.compras.ComprasRepository
import com.ideasdeveloper.bms.modules.compras.ComprasScreens
import com.ideasdeveloper.bms.modules.compras.RequestDraft
import java.math.BigDecimal
import java.sql.Connection

/**
 * Lo que las fuentes de importacion de las extensiones usan del resto del modulo. Solo delega, con las mismas reglas que usa el
 * modulo para sus propias pantallas; las constantes son `const`: su valor no cambia nunca. Lo demas del modulo sigue siendo interno.
 */
object ComprasImportHost {
    /** Ruta de las pantallas del modulo (la de los formularios y botones de la pantalla Importar). */
    const val UiRoute = ComprasScreens.UiRoute

    /** Tope de bytes de un archivo importado. */
    const val MaxFileBytes = ComprasAttachments.MaxFileBytes

    /** Largo maximo del titulo y de la descripcion de una solicitud. */
    const val MaxTitle = RequestDraft.MaxTitle
    const val MaxDescription = RequestDraft.MaxDescription

    /** Moneda por omision de la empresa. */
    fun defaultCurrency(tenant: Connection): String = ComprasRepository.settings(tenant).defaultCurrency

    /** Moneda de 3 letras en mayusculas ("usd" -> "USD") o [ComprasValidationException]. */
    fun currency(text: String?): String = ComprasMoney.currency(text)

    /** Monto escrito por una persona ("1,234.50", "1.234,50"); null si esta en blanco; [ComprasValidationException] si no es valido. */
    fun parseAmount(text: String?): BigDecimal? = ComprasMoney.parseOptional(text)

    /** "USD 1,234.50". */
    fun formatAmount(amount: BigDecimal, currency: String): String = ComprasMoney.format(amount, currency)

    /**
     * Importa una solicitud en nombre de [startedBy]: idempotente por clave de origen, una transaccion por solicitud. Bloqueante
     * (JDBC y disco): usar en withContext(Dispatchers.IO).
     */
    fun apply(ctx: ComprasImportContext, startedBy: Actor, item: ImportedRequest): ImportResult = ComprasImportEngine.apply(ctx, startedBy, item)
}
