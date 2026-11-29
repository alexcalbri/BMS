package com.ideasdeveloper.bms.modules.crm.api

import com.ideasdeveloper.bms.server.i18n.localizedFor
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.McpTool
import com.ideasdeveloper.bms.ui.UiNode
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiText
import com.ideasdeveloper.bms.ui.UiTone
import java.sql.Connection
import com.ideasdeveloper.bms.modules.crm.mcp.CrmAutomationMcpTools
import com.ideasdeveloper.bms.modules.crm.mcp.CrmMcpTools
import com.ideasdeveloper.bms.modules.crm.mcp.CrmSettingsMcpTools
import com.ideasdeveloper.bms.modules.crm.CrmScreens

/** Una pantalla que aporta una extension al CRM; [id] lleva el prefijo "<extensionId>_" y [permission] es un permiso del CRM. */
data class CrmExtensionSection(val id: String, val label: String, val permission: String, val inMenu: Boolean = true)

/** Lo que devuelve una accion de una extension: la pantalla que se muestra despues, con su aviso y sus parametros. */
data class CrmExtensionActionResult(
    val screen: String,
    val notice: UiNotice?,
    val params: Map<String, String> = emptyMap(),
    val submitted: Map<String, String>? = null,
)

/**
 * Una extension que aporta pantallas, acciones, herramientas MCP y un bloque en la ficha del lead.
 * El CRM controla el permiso de cada seccion y que la extension este activa en la empresa; un fallo del proveedor
 * se muestra como aviso y nunca rompe el CRM.
 */
interface CrmScreenProvider {
    val extensionId: String

    /** Secciones con ids que empiezan por "<extensionId>_". */
    val sections: List<CrmExtensionSection>

    fun screen(context: CrmScreenContext, screen: String, params: Map<String, String>, submitted: Map<String, String>?): List<UiNode>

    /**
     * Los errores de negocio se devuelven como aviso en el resultado ([CrmExtensionActionResult.notice]); una excepcion
     * [CrmValidationException] se muestra tal cual y cualquier otro fallo se reporta al usuario con un aviso generico.
     */
    fun action(
        context: CrmScreenContext,
        actor: CrmActor,
        screen: String,
        op: String,
        params: Map<String, String>,
        values: Map<String, String>,
    ): CrmExtensionActionResult

    val mcpTools: List<McpTool> get() = emptyList()

    fun leadPanel(context: CrmScreenContext, lead: CrmLead): List<UiNode> = emptyList()

    /**
     * Ids de pantalla antiguos sin prefijo que esta extension atiende: "rooms" -> "cloudbeds_rooms". El CRM solo acepta los de su
     * lista fija de ids antiguos, para que una extension no pueda secuestrar un id.
     */
    val screenAliases: Map<String, String> get() = emptyMap()
}


