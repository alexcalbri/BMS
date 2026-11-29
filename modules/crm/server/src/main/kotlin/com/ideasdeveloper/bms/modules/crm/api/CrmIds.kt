package com.ideasdeveloper.bms.modules.crm.api

/** Ids de los permisos del propio CRM (los mismos de siempre): las secciones y herramientas de una extension piden uno de ellos. */
object CrmPermissionIds {
    const val View = "crm.view"
    const val Manage = "crm.leads.manage"
    const val Delete = "crm.leads.delete"
    const val Reception = "crm.reception"
    const val SeeAll = "crm.leads.all"
    const val Settings = "crm.settings"
    const val Assign = "crm.assign"
}

/** Rutas de las pantallas del CRM, para las peticiones de los botones y formularios de una extension. */
object CrmRoutes {
    const val UiRoute = "/modules/crm/ui"

    /** Ruta de la sugerencia de clientes de un campo de formulario (UiSuggest). */
    const val CustomerSuggestRoute = "$UiRoute/suggest/customers"
}

/** Id del modulo CRM (el de siempre): lo que una extension pasa al Core para abrir las empresas de este modulo. */
const val CrmModuleId = "crm"
