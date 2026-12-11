package com.ideasdeveloper.bms.printing

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonContentPolymorphicSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/*
 * Ticket neutro (Core 0.29.0): lo que un módulo describe y la app imprime. No sabe de impresoras: TicketLayout lo dibuja en
 * columnas de texto y EscPosEncoder lo convierte en bytes. Regla de compatibilidad, la misma de los nodos de UI: un tipo de línea
 * que no se conoce se lee como TicketUnknownLine y se ignora; nunca se cambia una línea existente, solo se añaden tipos.
 */

/** El documento: las líneas en orden, si se corta el papel al final y si se abre el cajón. */
@Serializable
data class TicketDocument(
    val lines: List<TicketLine>,
    val cut: Boolean = true,
    val openDrawer: Boolean = false,
)

object TicketAlign {
    const val Left = "left"
    const val Center = "center"
    const val Right = "right"
}

object TicketSize {
    const val Normal = "normal"
    const val Double = "double"
}

// ── Líneas ──

@Serializable(with = TicketLineSerializer::class)
sealed interface TicketLine {
    val type: String
}

/** Texto que se ajusta al ancho; [size] "double" usa la mitad de columnas. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class TicketText(
    val text: String,
    val align: String = TicketAlign.Left,
    val bold: Boolean = false,
    val size: String = TicketSize.Normal,
    @EncodeDefault override val type: String = "text",
) : TicketLine

/** Dos columnas en una línea: [left] a la izquierda y [right] a la derecha (importes). */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class TicketColumns(
    val left: String,
    val right: String,
    val bold: Boolean = false,
    @EncodeDefault override val type: String = "columns",
) : TicketLine

/** Una línea llena de [char] (un solo carácter). */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class TicketSeparator(
    val char: String = "-",
    @EncodeDefault override val type: String = "separator",
) : TicketLine

/** [lines] saltos de línea en blanco (0 a 20). */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class TicketFeed(
    val lines: Int = 1,
    @EncodeDefault override val type: String = "feed",
) : TicketLine

/** Código QR centrado con [data] (hasta 300 caracteres). */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class TicketQr(
    val data: String,
    @EncodeDefault override val type: String = "qr",
) : TicketLine

/** Línea de un servidor más nuevo: se ignora. */
@Serializable
data class TicketUnknownLine(override val type: String = "unknown") : TicketLine

object TicketLineSerializer : JsonContentPolymorphicSerializer<TicketLine>(TicketLine::class) {
    override fun selectDeserializer(element: JsonElement): KSerializer<out TicketLine> =
        when ((element as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull) {
            "text" -> TicketText.serializer()
            "columns" -> TicketColumns.serializer()
            "separator" -> TicketSeparator.serializer()
            "feed" -> TicketFeed.serializer()
            "qr" -> TicketQr.serializer()
            else -> TicketUnknownLine.serializer()
        }
}
