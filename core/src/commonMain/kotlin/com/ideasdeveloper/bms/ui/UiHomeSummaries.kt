package com.ideasdeveloper.bms.ui

import kotlinx.serialization.Serializable

/*
 * Resumenes de la vista principal (GET /home/summaries, Core 0.20.0). Cada modulo declara los resumenes que ofrece; el servidor entrega el
 * catalogo que el usuario puede ver, cuales eligio (o los predeterminados) y su valor, ya traducido; la app los dibuja tal cual y no
 * nombra ningun modulo. Con una empresa elegida el valor es de esa empresa; con «Todas» es la SUMA de las empresas que el usuario ve y
 * [UiSummaryItem.companies] trae el desglose, uno por empresa, para abrir la vista combinada (una seccion por empresa).
 *
 * El destino ([UiSummaryItem.action], [UiSummaryCompany.action]) es relativo al modulo, como la accion de una funcion de la barra lateral:
 * la app la abre como UiOpenModule(moduleId, ...) en la empresa indicada, cambiando antes de empresa si `switchToCompany` no es nulo.
 */
@Serializable
data class UiHomeSummaries(
    // Empresa de la sesion; nulo en una sesion de servidor que no esta en el espacio del servidor.
    val sessionCompany: String? = null,
    // Empresa de la respuesta (su codigo) o [UiSidebarOption.AllId] para «Todas».
    val selected: String,
    // Lo que el usuario puede ver (de las empresas de la respuesta), ordenado por modulo y orden de declaracion.
    val catalog: List<UiSummaryDefinition> = emptyList(),
    // Ids globales (`<modulo>.<id>`) que el usuario ve, en su orden: los que eligio o, si no ha elegido, los predeterminados. Solo los que existen hoy.
    val chosen: List<String> = emptyList(),
    // Verdadero si [chosen] es una eleccion guardada del usuario; falso: son los predeterminados.
    val customized: Boolean = false,
    // Un elemento por id de [chosen] que tiene valor, en el mismo orden.
    val items: List<UiSummaryItem> = emptyList(),
    // Verdadero si falto alguna empresa o modulo (fallo o tardo mas de 2 s): los valores pueden estar incompletos.
    val partial: Boolean? = null,
)

@Serializable
data class UiSummaryDefinition(
    // Global: `<moduleId>.<id local>`.
    val id: String,
    val moduleId: String,
    val moduleName: String,
    val label: String,
    // Lo marca el modulo: se muestra mientras el usuario no haya elegido.
    val default: Boolean = false,
    // UiLabelColor; nulo = el de la app.
    val color: String? = null,
    // Nombre de icono generico; nulo = ninguno.
    val icon: String? = null,
)

@Serializable
data class UiSummaryItem(
    val id: String,
    val moduleId: String,
    val label: String,
    val color: String? = null,
    val icon: String? = null,
    // Con una empresa: su valor. Con «Todas»: la suma de [companies].
    val value: Long,
    // Con una empresa: el destino en el modulo (pantalla y filtro). Nulo con «Todas»: cada empresa trae el suyo.
    val action: UiAction? = null,
    // Con una empresa distinta a la de la sesion: la app cambia primero a ella.
    val switchToCompany: String? = null,
    // Solo con «Todas»: el desglose, una entrada por empresa que respondio (aunque su valor sea 0).
    val companies: List<UiSummaryCompany>? = null,
)

@Serializable
data class UiSummaryCompany(
    val companyCode: String,
    val companyName: String,
    val value: Long,
    val action: UiAction? = null,
    val switchToCompany: String? = null,
)

/** Cuerpo de PUT /home/summaries/selection: los ids globales que el usuario quiere ver, en orden (vacio = ninguno). */
@Serializable
data class UiSummarySelection(val ids: List<String> = emptyList())
