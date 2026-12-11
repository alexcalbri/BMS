// Registro de actividad de la empresa para el Punto de venta: cada escritura deja una fila con quien la hizo, en la misma transaccion del cambio.
// Los textos guardados son castellano fijo. La descripcion de un producto nunca entra al registro: solo cuanto mide.

package com.ideasdeveloper.bms.modules.pos

import com.ideasdeveloper.bms.modules.pos.api.Actor
import com.ideasdeveloper.bms.modules.pos.api.PosModule
import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityChange
import com.ideasdeveloper.bms.server.activity.ActivityChanges
import com.ideasdeveloper.bms.server.activity.ActivityEntry
import com.ideasdeveloper.bms.server.activity.ActivityLog
import com.ideasdeveloper.bms.server.texts.RecordTextForm
import java.sql.Connection

internal object PosActivity {
    // ── Tipos de entidad ──

    const val Product = "producto"
    const val Category = "categoria"
    const val Variant = "variante"
    const val ModifierGroup = "grupo de modificadores"
    const val Modifier = "modificador"
    const val TaxRate = "tasa"
    const val Exemption = "exoneracion"
    const val Station = "estacion"
    const val Settings = "ajustes"
    const val Series = "serie"

    // ── Campos que se comparan ──

    val ProductLabels = mapOf(
        "name" to "Nombre", "shortName" to "Nombre corto", "description" to "Descripcion", "sku" to "SKU", "category" to "Categoria",
        "priceNet" to "Precio sin impuesto", "openPrice" to "Precio abierto", "station" to "Estacion de preparacion", "taxes" to "Impuestos",
        "modifierGroups" to "Grupos de modificadores",
    )
    val CategoryLabels = mapOf("name" to "Nombre", "labelColor" to "Color", "station" to "Estacion de preparacion")
    val VariantLabels = mapOf("name" to "Nombre", "priceNet" to "Precio sin impuesto")
    val ModifierGroupLabels = mapOf("name" to "Nombre", "minSelect" to "Minimo", "maxSelect" to "Maximo")
    val ModifierLabels = mapOf("name" to "Nombre", "priceDeltaNet" to "Diferencia sin impuesto")
    val TaxRateLabels = mapOf("name" to "Nombre", "percent" to "Porcentaje", "isDefault" to "Por defecto", "sortOrder" to "Orden")
    val StationLabels = mapOf("name" to "Nombre")
    val SettingsLabels = mapOf(
        "currency" to "Moneda", "pricesIncludeTax" to "Precios con impuesto", "timeZone" to "Zona horaria", "serviceChargePercent" to "Cargo por servicio (%)",
        "serviceChargeTaxable" to "El cargo por servicio lleva impuesto", "tipSuggestions" to "Propinas sugeridas (%)",
    )
    val SeriesLabels = mapOf("prefix" to "Prefijo", "padding" to "Relleno", "reset" to "Reinicio", "nextValue" to "Siguiente numero")

    // El unico texto libre del catalogo: se registra su largo, no su contenido.
    private val TextFields = listOf("description")

    // ── Filas ──

    /** Una fila de [entityType] hecha por [actor]; [action] es una de ActivityActions. */
    fun write(tenant: Connection, actor: Actor, entityType: String, entityId: String?, label: String, action: String, summary: String, changes: List<ActivityChange> = emptyList()) {
        ActivityLog.record(tenant, actor.activity, ActivityEntry(PosModule.id, entityType, entityId, label, action, summary, changes))
    }

    /** Una fila de alta con los valores iniciales. */
    fun created(tenant: Connection, actor: Actor, entityType: String, entityId: String, label: String, summary: String, values: Map<String, Any?>, labels: Map<String, String>) {
        write(tenant, actor, entityType, entityId, label, ActivityActions.Created, summary, lengthsOnly(ActivityChanges.created(values, labels), emptyMap(), values))
    }

    /** Una fila de edicion con lo que cambio; sin cambios no escribe nada. */
    fun updated(tenant: Connection, actor: Actor, entityType: String, entityId: String, label: String, summary: String, before: Map<String, Any?>, after: Map<String, Any?>, labels: Map<String, String>) {
        val changes = lengthsOnly(ActivityChanges.diff(before, after, labels), before, after)
        if (changes.isNotEmpty()) write(tenant, actor, entityType, entityId, label, ActivityActions.Updated, summary, changes)
    }

    // ── Ayudas privadas ──

    private fun lengthsOnly(changes: List<ActivityChange>, before: Map<String, Any?>, after: Map<String, Any?>): List<ActivityChange> =
        RecordTextForm.lengthsOnly(changes, before, after, TextFields)
}
