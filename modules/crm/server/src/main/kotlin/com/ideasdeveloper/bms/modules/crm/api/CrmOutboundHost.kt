package com.ideasdeveloper.bms.modules.crm.api

import com.ideasdeveloper.bms.modules.crm.CrmOutboundSource
import com.ideasdeveloper.bms.server.outbound.OutboundSource

/**
 * Lo que una extension que envia leads a un servicio externo (un OutboundSink del CRM) necesita del lado del CRM: la fuente de
 * registros de salida del Core (sus tipos de registro, los campos del lead y el mapeo de una importacion anterior). Solo delega.
 */
object CrmOutboundHost {
    /** Tipo de registro de salida del lead (OutboundRecordType.id). */
    const val LeadType = CrmOutboundSource.LeadType

    /** La fuente de salida del CRM, para las pantallas y herramientas genericas de envio del Core. */
    val source: OutboundSource get() = CrmOutboundSource
}
