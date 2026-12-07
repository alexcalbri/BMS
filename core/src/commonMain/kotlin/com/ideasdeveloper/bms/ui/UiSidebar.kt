package com.ideasdeveloper.bms.ui

import kotlinx.serialization.Serializable

/*
 * Barra lateral de navegacion (GET /modules/navigation, Core 0.19.0). El servidor entrega el arbol ya filtrado por permisos y
 * traducido; la app lo dibuja tal cual y no nombra ningun modulo.
 *
 * Jerarquias segun quien pregunta:
 * - usuario normal (o cualquiera con una empresa elegida): modulo -> funcion;
 * - business owner con grupo de empresas, con "Todas": empresa -> modulo -> funcion;
 * - server owner y administradores del servidor, con "Todas": grupo de empresas -> empresa -> modulo -> funcion.
 *
 * Los ids son estables (la app guarda con ellos que esta plegado). Un tipo de nodo desconocido se ignora, con sus hijos.
 * Solo hay nombres de empresa, modulo y funcion: ningun dato de negocio.
 */
@Serializable
data class UiSidebar(
    // Empresa de la sesion; nulo en una sesion de servidor que no esta en el espacio del servidor.
    val sessionCompany: String? = null,
    // Opcion elegida: el codigo de una empresa o [UiSidebarOption.AllId].
    val selected: String,
    // Nulo si quien pregunta solo puede ver una empresa: no hay selector.
    val selector: UiSidebarSelector? = null,
    val nodes: List<UiSidebarNode> = emptyList(),
    // Verdadero si habia mas empresas de las que el servidor lista por peticion (piden una por una con `company`).
    val truncated: Boolean? = null,
    // Core 0.28.3: los modulos que la app muestra en su menu de ajustes y no en la barra (module.json "placement": "settings"),
    // como nodos de modulo con sus funciones, de las empresas leidas en esta respuesta. Nulo con un servidor anterior o si no hay.
    val settings: List<UiSidebarNode>? = null,
)

@Serializable
data class UiSidebarSelector(val options: List<UiSidebarOption>)

@Serializable
data class UiSidebarOption(
    // Codigo de la empresa, o [AllId] para «Todas».
    val id: String,
    val label: String,
    // [UiSidebarOptionType.Company] o [UiSidebarOptionType.All].
    val type: String,
) {
    companion object {
        const val AllId = "*"
    }
}

object UiSidebarOptionType {
    const val Company = "company"
    const val All = "all"
}

object UiSidebarNodeType {
    /** Empresas de un mismo business owner (solo para el server owner y sus administradores, con «Todas»). */
    const val OwnerGroup = "ownerGroup"
    const val Company = "company"
    const val Module = "module"
    const val Function = "function"
}

/**
 * Un nodo del arbol. Grupo de empresas, empresa y modulo se pliegan; la funcion es la hoja que se abre.
 * Los campos que no sirven a un tipo van nulos (y no viajan).
 */
@Serializable
data class UiSidebarNode(
    // Estable: g:<grupo>, c:<empresa>, m:<empresa>:<modulo>, f:<empresa>:<modulo>:<funcion>.
    val id: String,
    // Uno de [UiSidebarNodeType].
    val type: String,
    // Ya traducida al idioma del usuario.
    val label: String,
    val children: List<UiSidebarNode> = emptyList(),
    // Empresa (company, module y function).
    val companyCode: String? = null,
    // Modulo (module y function).
    val moduleId: String? = null,
    // Solo en una empresa: falso = sus modulos no vienen en esta respuesta, se piden al desplegarla con `?company=<codigo>`.
    val loaded: Boolean? = null,
    // Solo en una funcion: lo que la app ejecuta dentro del modulo (UiNavigate con la pantalla y sus parametros); nulo = abrir el modulo de la forma de siempre.
    val action: UiAction? = null,
    // Solo en una funcion de OTRA empresa distinta a la de la sesion: la app cambia primero a ella (POST /auth/switch-company, con la verificacion en dos pasos de siempre) y despues ejecuta [action].
    val switchToCompany: String? = null,
)
