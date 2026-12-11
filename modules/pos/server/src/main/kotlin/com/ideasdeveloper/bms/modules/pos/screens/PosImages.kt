// Imagenes de los productos: subida (valida el contenido, no el nombre), lectura y retiro. El archivo vive en el almacenamiento del modulo de la empresa;
// el producto guarda solo donde esta. Solo JPEG, PNG y WebP de hasta 1 MB, reconocidos por sus primeros bytes.

package com.ideasdeveloper.bms.modules.pos.screens

import com.ideasdeveloper.bms.modules.pos.PosGuards
import com.ideasdeveloper.bms.modules.pos.api.Actor
import com.ideasdeveloper.bms.modules.pos.api.PosModule
import com.ideasdeveloper.bms.modules.pos.api.PosValidationException
import com.ideasdeveloper.bms.modules.pos.catalog.PosCatalogService
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.storage.StoredFileRef
import com.ideasdeveloper.bms.ui.UiFileRef
import java.io.ByteArrayInputStream
import java.sql.Connection
import java.util.UUID

object PosImages {
    /** El tipo de contenido de [bytes] si es una imagen aceptada (JPEG, PNG o WebP), o nulo. */
    fun contentType(bytes: ByteArray): String? = when {
        bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> "image/jpeg"
        bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)) -> "image/png"
        bytes.size >= 12 && String(bytes, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(bytes, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "image/webp"
        else -> null
    }

    /** Guarda [bytes] como imagen del producto [productId], borra la anterior y devuelve la referencia que la app conserva en el campo. */
    fun upload(tenant: Connection, actor: Actor, ctx: PosContext, productId: UUID, bytes: ByteArray): UiFileRef {
        // Primero el permiso y "Ver como": nada se guarda si quien sube no puede cambiar el catalogo.
        PosGuards.write(actor, "cambiar la imagen de un producto", PosModule.CatalogManage)
        if (bytes.isEmpty()) throw PosValidationException(tr("El archivo esta vacio."))
        if (bytes.size > PosCatalogScreens.ImageMaxBytes) throw PosValidationException(tr("La imagen supera el maximo de 1 MB."))
        val type = contentType(bytes) ?: throw PosValidationException(tr("La imagen debe ser JPEG, PNG o WebP."))
        // Antes de guardar el archivo se comprueba que el producto existe y que el actor puede cambiarlo.
        PosCatalogService.product(tenant, actor, productId)
        val stored = ctx.files.put("producto-$productId", type, ByteArrayInputStream(bytes), PosCatalogScreens.ImageMaxBytes)
        val previous = try {
            PosCatalogService.setImage(tenant, actor, productId, stored)
        } catch (failure: Exception) {
            runCatching { ctx.files.delete(stored) }
            throw failure
        }
        previous?.let { runCatching { ctx.files.delete(it) } }
        return UiFileRef(productId.toString(), tr("Imagen"), "", stored.size)
    }

    /** Quita la imagen del producto y borra su archivo. */
    fun remove(tenant: Connection, actor: Actor, ctx: PosContext, productId: UUID) {
        val previous = PosCatalogService.setImage(tenant, actor, productId, null)
        previous?.let { runCatching { ctx.files.delete(it) } }
    }

    /** La imagen del producto: su tipo y sus bytes, o nulo si no tiene. */
    fun read(tenant: Connection, actor: Actor, ctx: PosContext, productId: UUID): Pair<String, ByteArray>? {
        val product = PosCatalogService.product(tenant, actor, productId)
        val backend = product.imageBackend ?: return null
        val ref = product.imageRef ?: return null
        val bytes = ctx.files.open(StoredFileRef(backend, ref, 0))?.use { it.readBytes() } ?: return null
        return (contentType(bytes) ?: return null) to bytes
    }
}
