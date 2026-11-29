package com.ideasdeveloper.bms.modules.crm.providers

/**
 * Valores heredados que no cambian cuando las integraciones salen del CRM a sus extensiones (CRM_EXTENSION_API.md 2.4): los ids de
 * pantalla sin prefijo y los nombres de herramientas MCP sin el prefijo "<extensionId>_". Son listas FIJAS: una extension no puede
 * declarar los suyos.
 */
object CrmLegacyIds {
    /** Id antiguo -> seccion del proveedor. */
    val screenAliases: Map<String, String> = mapOf(
        "rooms" to "cloudbeds_rooms",
        "properties" to "wordpress_properties",
    )

    /** Herramientas MCP sin prefijo que cada extension sigue ofreciendo con su nombre de siempre. */
    val toolNames: Map<String, Set<String>> = mapOf(
        "meta" to setOf("update_meta", "meta_connect_page", "meta_fill_names", "meta_connect_whatsapp"),
        "wordpress" to setOf(
            "update_wordpress", "wordpress_test", "wordpress_sync_agents", "wordpress_map_agent", "search_properties", "link_property", "close_property_sale",
        ),
        "encuentra24" to setOf("update_encuentra24", "encuentra24_sync"),
        "cloudbeds" to setOf("update_cloudbeds", "cloudbeds_test", "search_rooms", "assign_room", "create_reservation"),
    )

    /** Si [extensionId] puede ofrecer una herramienta con ese nombre: lleva su prefijo o esta en su lista heredada. */
    fun toolNameAllowed(extensionId: String, name: String): Boolean = name.startsWith(extensionId + "_") || name in toolNames[extensionId].orEmpty()

    /** Orden de las tarjetas de la pestana Integraciones (las de otras extensiones van despues, en el de enlace). */
    val integrationCardOrder: List<String> = listOf("meta", "encuentra24", "wordpress", "cloudbeds")

    /** Orden de los bloques de get_integrations (las de otras extensiones van despues, en el de enlace). */
    val describeOrder: List<String> = listOf("meta", "wordpress", "encuentra24", "cloudbeds")

    /**
     * Orden de las herramientas MCP de la zona de Integraciones, las del CRM y las que antes vivian en el CRM y ahora aportan las
     * extensiones: las herramientas (con esos nombres) de una extension se colocan donde siempre estuvieron. Las de nombre nuevo van al final.
     */
    val integrationToolOrder: List<String> = listOf(
        "get_integrations",
        "update_meta", "meta_connect_page", "meta_fill_names", "meta_connect_whatsapp",
        "update_wordpress", "wordpress_test", "wordpress_sync_agents", "wordpress_map_agent",
        "update_encuentra24", "encuentra24_sync",
        "update_cloudbeds", "cloudbeds_test",
        "get_lead_items", "search_properties", "link_property", "add_lead_item", "set_lead_item_status", "remove_lead_item", "close_property_sale",
        "search_rooms", "assign_room", "create_reservation",
    )

    // ---- Ids y rotulos de datos que las empresas ya tienen guardados (valen aunque la extension correspondiente no este instalada) ----

    /** Acciones de automatizacion guardadas en las reglas (crm_automations): las ejecuta la extension de reservas con estos ids de siempre. */
    const val ReservationCreateAction = "cloudbeds_reserve"
    const val ReservationCheckInAction = "cloudbeds_checkin"

    /** Clave del JSON de list_automations que dice si las reservas estan activas (la leen los agentes: no cambia). */
    const val ReservationsActiveKey = "cloudbedsActive"

    /** Origen (crm_lead_items.source) de las habitaciones que asigna la extension de reservas. */
    const val RoomItemSource = "cloudbeds"

    /** Canales de mensajes ya guardados (crm_messages.channel) y su rotulo; se siguen rotulando aunque la extension que los trae no este instalada. */
    val storedChannelLabels: Map<String, String> = linkedMapOf(
        "whatsapp" to "WhatsApp",
        "messenger" to "Messenger",
        "instagram" to "Instagram",
        "encuentra24" to "Encuentra24",
    )

    /** [items] con los ids de [order] primero y en ese orden, y el resto detras en su orden. */
    fun <T> sorted(items: List<T>, order: List<String>, id: (T) -> String): List<T> =
        items.withIndex().sortedBy { (index, item) -> order.indexOf(id(item)).let { if (it < 0) order.size + index else it } }.map { it.value }
}
