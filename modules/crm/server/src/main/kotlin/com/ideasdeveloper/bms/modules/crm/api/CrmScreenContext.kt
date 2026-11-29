package com.ideasdeveloper.bms.modules.crm.api

import com.ideasdeveloper.bms.server.modules.ModulePermissions
import java.sql.Connection
import java.time.LocalDate

/**
 * Lo que una extension recibe del CRM al construir una pantalla o ejecutar una accion: la empresa, quien actua y lo que ve.
 * Lo implementa el contexto interno de las pantallas del CRM; las extensiones solo dependen de esta interfaz.
 */
interface CrmScreenContext {
    val tenant: Connection
    val permissions: ModulePermissions
    val scope: CrmScope
    val users: List<CrmUser>
    val stages: List<CrmStage>
    val fields: List<CrmField>
    val publicBase: String
    val today: LocalDate
}
