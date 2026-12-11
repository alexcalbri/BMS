// Errores del Punto de venta que se pueden mostrar a la persona.

package com.ideasdeveloper.bms.modules.pos.api

/** Error de validacion o de regla de negocio: el mensaje (ya traducido) se muestra tal cual. */
class PosValidationException(message: String) : RuntimeException(message)
