package com.ideasdeveloper.bms.modules.crm.api

import com.ideasdeveloper.bms.modules.crm.people.CrmGenericEmail
import com.ideasdeveloper.bms.modules.crm.providers.CrmLegacyIds
import com.ideasdeveloper.bms.modules.crm.providers.CrmProviderGuard
import com.ideasdeveloper.bms.modules.crm.setData
import com.ideasdeveloper.bms.modules.crm.CrmAttachments
import com.ideasdeveloper.bms.modules.crm.CrmFields
import com.ideasdeveloper.bms.modules.crm.CrmImportMcpTools
import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.McpToolCall
import com.ideasdeveloper.bms.server.modules.ModulePermissions
import com.ideasdeveloper.bms.server.modules.UserIdentity
import com.ideasdeveloper.bms.server.storage.ModuleFiles
import java.math.BigDecimal
import java.sql.Connection
import java.sql.PreparedStatement
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import com.ideasdeveloper.bms.modules.crm.people.CrmContacts
import com.ideasdeveloper.bms.modules.crm.people.CrmNotify
import com.ideasdeveloper.bms.modules.crm.CrmAutomationRequirements
import com.ideasdeveloper.bms.modules.crm.CrmExit
import com.ideasdeveloper.bms.modules.crm.CrmInbox
import com.ideasdeveloper.bms.modules.crm.CrmItems
import com.ideasdeveloper.bms.modules.crm.CrmLeadItemActions
import com.ideasdeveloper.bms.modules.crm.CrmScreens
import com.ideasdeveloper.bms.modules.crm.CrmMail
import com.ideasdeveloper.bms.modules.crm.CrmModuleExtensions
import com.ideasdeveloper.bms.modules.crm.CrmRepository
import com.ideasdeveloper.bms.modules.crm.automation.CrmPreflight
import com.ideasdeveloper.bms.modules.crm.CrmSecrets
import com.ideasdeveloper.bms.modules.crm.CrmStay
import com.ideasdeveloper.bms.modules.crm.CrmTemplateMailer
import com.ideasdeveloper.bms.modules.crm.leads.CrmReservations

/**
 * Superficie pública y estable del CRM para sus extensiones; cambia con cuidado (las extensiones se compilan contra ella).
 *
 * Solo delega en los objetos internos del CRM: no tiene lógica propia. Los secretos nunca salen crudos: los ajustes
 * de la extension de reservas ya llegan con la API key abierta, así que la extensión no toca CrmSecrets.
 */
object CrmHost {
    // ---- Leads y actividad ----

    fun lead(tenant: Connection, leadId: UUID): CrmLead? = CrmRepository.lead(tenant, leadId)

    fun addActivity(tenant: Connection, leadId: UUID, kind: String, text: String, actor: CrmActor, audit: CrmLeadAudit = CrmLeadAudit.Auto) =
        CrmRepository.addActivity(tenant, leadId, kind, text, actor, audit = audit)

    /** Archiva el lead si sigue abierto; devuelve las filas cambiadas (0 si ya estaba archivado). */
    fun archiveLeadIfOpen(tenant: Connection, leadId: UUID, actor: CrmActor): Int = CrmAudit.atomically(tenant) {
        val changed = tenant.prepareStatement("UPDATE crm_leads SET archived_at = CURRENT_TIMESTAMP WHERE id = ? AND archived_at IS NULL").use { it.setObject(1, leadId); it.executeUpdate() }
        if (changed > 0) CrmAudit.lead(tenant, actor.activity, leadId, null, com.ideasdeveloper.bms.server.activity.ActivityActions.Archived, { "Archivo el lead $it." })
        changed
    }

    // ---- Items del lead (habitaciones del PMS) ----

    /** Items del lead de una fuente (null = todas). */
    fun items(tenant: Connection, leadId: UUID, source: String? = null): List<CrmItem> = CrmItems.list(tenant, leadId, source)

    /** Habitaciones de la extension de reservas elegidas (source de las habitaciones, status=chosen) en el lead. */
    fun chosenRooms(tenant: Connection, leadId: UUID): List<CrmItem> =
        CrmItems.list(tenant, leadId, CloudbedsItemSource).filter { it.status == "chosen" }

    // El origen (crm_lead_items.source) de las habitaciones que asigna la extension de reservas: no cambia.
    private const val CloudbedsItemSource = CrmLegacyIds.RoomItemSource

    fun findItem(tenant: Connection, leadId: UUID, itemId: UUID): CrmItem? = CrmItems.find(tenant, leadId, itemId)

    /** Enlaza (o refresca) un item del lead; true si era nuevo. */
    fun linkItem(
        tenant: Connection,
        leadId: UUID,
        source: String,
        externalId: String,
        title: String,
        subtitle: String = "",
        url: String = "",
        price: BigDecimal? = null,
        status: String = "interested",
        startsOn: LocalDate? = null,
        endsOn: LocalDate? = null,
        data: Map<String, String> = emptyMap(),
    ): Boolean = CrmItems.link(tenant, leadId, source, externalId, title, subtitle, url, price, status, startsOn, endsOn, data)

    fun setItemStatus(tenant: Connection, item: CrmItem, status: String, price: BigDecimal? = item.price) = CrmItems.setStatus(tenant, item, status, price)

    fun setItemData(tenant: Connection, item: CrmItem, data: Map<String, String>) = CrmItems.setData(tenant, item, data)

    fun removeItem(tenant: Connection, item: CrmItem): Boolean = CrmItems.remove(tenant, item)

    /**
     * Cierra la venta de un item desde una herramienta MCP: la extension duena de su fuente lo marca vendido donde vive
     * ([CrmLeadProvider.itemSold]), el item pasa a vendido y el lead a ganado. [values]: price, date. Devuelve el mensaje de exito;
     * lanza [com.ideasdeveloper.bms.modules.crm.CrmActionNotice] (que [checked] convierte en un error de herramienta).
     */
    fun closeItemSale(call: McpToolCall, lead: CrmLead, item: CrmItem, values: Map<String, String>, actor: CrmActor): String =
        CrmLeadItemActions.markSold(CrmScreens.Context.load(call.tenant, call.permissions, call.access.serverMail), lead, item, values, actor)

    // ---- Plantillas, correo, notificaciones e inbox ----

    fun templates(tenant: Connection): List<CrmTemplate> = CrmMail.templates(tenant)

    fun renderFor(tenant: Connection, template: CrmTemplate, lead: CrmLead, vars: Map<String, String> = emptyMap()): RenderedMail =
        CrmTemplateMailer.renderFor(tenant, template, lead, vars)

    fun enqueueMail(tenant: Connection, kind: String, to: String, email: CrmEmail, leadId: UUID? = null) =
        CrmNotify.enqueue(tenant, kind, to, email, leadId)

    fun inboxAdd(
        tenant: Connection,
        leadId: UUID,
        direction: String,
        channel: String,
        subject: String,
        body: String,
        externalId: String?,
        status: String,
        error: String,
        userId: UUID?,
        author: String,
        actor: com.ideasdeveloper.bms.server.activity.ActivityActor,
        at: Instant? = null,
        // Plantilla y destinatario de un correo enviado desde una plantilla: solo para el registro de actividad.
        template: String? = null,
        to: String? = null,
    ) = CrmInbox.addMessage(tenant, leadId, direction, channel, subject, body, externalId, status, error, userId, author, actor, at, template, to)

    /** True si el contacto del canal aun no tiene nombre (solo el de relleno): vale la pena pedirlo al canal. */
    fun inboxNeedsName(tenant: Connection, channel: String, identity: String): Boolean = CrmInbox.needsName(tenant, channel, identity)

    /** Pone el nombre al contacto del canal si aun no tiene uno; true si lo cambio. */
    fun inboxFillName(tenant: Connection, channel: String, identity: String, name: String, actor: com.ideasdeveloper.bms.server.activity.ActivityActor? = null): Boolean =
        CrmInbox.fillName(tenant, channel, identity, name, actor ?: CrmInbox.inboundActor(channel))

    /** Identidades del canal cuyo contacto sigue sin nombre (hasta [limit]). */
    fun inboxUnnamedIdentities(tenant: Connection, channel: String, limit: Int): List<String> = CrmInbox.unnamedIdentities(tenant, channel, limit)

    /** La identidad del cliente en un canal (por ejemplo su PSID de Messenger), para responderle ahi; null si nunca escribio por el. */
    fun inboxIdentity(tenant: Connection, customerId: UUID, channel: String): String? = CrmInbox.identity(tenant, customerId, channel)

    /** Nombre visible de un canal ("whatsapp" -> "WhatsApp"). */
    fun inboxLabel(channel: String): String = CrmInbox.label(channel)

    /** Entrada única de un contacto de un canal externo (crea o actualiza el lead); [onNewLead] corre si el lead es nuevo. */
    fun receive(
        tenant: Connection, inbound: CrmInbound,
        // Quien el registro de actividad muestra; sin dato, la integracion del canal ("WhatsApp", "Sitio web"...).
        actor: com.ideasdeveloper.bms.server.activity.ActivityActor? = null,
        onNewLead: (UUID) -> Unit = {},
    ): CrmIntakeResult = CrmInbox.receive(tenant, inbound, actor, onNewLead)

    /** El lead abierto más reciente del cliente con ese correo, o null. */
    fun openLeadIdByEmail(tenant: Connection, email: String): UUID? {
        if (email.isBlank() || CrmGenericEmail.isGeneric(email)) return null
        return tenant.prepareStatement(
            """
            SELECT l.id FROM crm_leads l JOIN customers c ON c.id = l.customer_id
            WHERE lower(c.primary_email) = lower(?) AND lower(c.primary_email) NOT LIKE '%@${CrmGenericEmail.Domain}' AND l.closed_at IS NULL ORDER BY l.updated_at DESC LIMIT 1
            """.trimIndent()
        ).use { query ->
            query.setString(1, email)
            query.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null }
        }
    }

    /** El correo de avisos de cada usuario del CRM que lo tiene configurado. */
    fun userNotifyEmails(tenant: Connection): Map<UUID, String> = CrmNotify.userSettings(tenant).mapValues { it.value.email }

    /** Avisa a los responsables de un lead nuevo. */
    fun notifyNewLead(tenant: Connection, leadId: UUID) = CrmNotify.newLead(tenant, leadId)

    // ---- Salida y archivado ----

    const val ExitActivityText = CrmExit.ActivityText

    fun loadExit(tenant: Connection): CrmExitAutomation = CrmExit.load(tenant)

    fun archivesOnCheckout(config: CrmExitAutomation, archiveOnCheckout: Boolean, stageId: UUID, archived: Boolean, restored: Boolean = false): Boolean =
        CrmExit.archivesOnCheckout(config, archiveOnCheckout, stageId, archived, restored)

    /** Mueve el lead a la primera etapa de ganado si sigue abierto (no hace nada si ya está archivado o no hay etapa). */
    fun winLead(tenant: Connection, lead: CrmLead, stages: List<CrmStage>, actor: CrmActor) {
        // The reservation is already made; if an action of the new stage asks for a person (CrmPreflight), the lead keeps its stage and the history and the editors say so.
        stages.firstOrNull { it.kind == StageKind.Won }?.takeIf { lead.archivedAt == null }?.let { won ->
            if (CrmPreflight.refusal(tenant, lead, won, actor) == null) CrmRepository.moveLead(tenant, lead, won, stages, actor)
        }
    }

    // ---- Contactos ----

    /** True si [value] es un correo valido al que se puede escribir: un correo generico del CRM (por verificar) no lo es. */
    fun isEmail(value: String): Boolean = CrmContacts.sendable(value)

    /**
     * El correo de [value] para entregarlo a un sistema externo (una reserva, un servicio): vacio si es un correo generico del CRM, que nunca es el
     * correo de una persona. Sin cambiar nada de lo que el CRM guarda.
     */
    fun externalEmail(value: String): String = CrmGenericEmail.real(value)

    fun splitName(name: String): Pair<String, String> = CrmContacts.splitName(name)

    fun normalizePhone(raw: String): String = CrmContacts.normalizePhone(raw)

    // ---- Secretos ----

    /** True si el secreto guardado no se pudo abrir (llave cambiada): no debe enviarse. */
    fun isSecretUnreadable(value: String?): Boolean = CrmSecrets.isUnreadable(value)

    /** True si el valor de un formulario significa "no cambiar el secreto" (la mascara o el aviso de ilegible). */
    fun isSecretPlaceholder(value: String?): Boolean = CrmSecrets.isPlaceholder(value)

    /** Cifra un secreto para guardarlo en la base de la empresa (lanza [CrmValidationException] sin llave maestra). */
    fun sealSecret(tenant: Connection, raw: String?): String? = CrmSecrets.seal(tenant, raw)

    /** Lo que muestran las pantallas de un secreto guardado: vacio, la mascara o el aviso de ilegible. */
    fun maskSecret(value: String?): String = CrmSecrets.mask(value)

    /** Texto que se muestra en lugar de un secreto ilegible. */
    val UnreadableSecretText: String get() = CrmSecrets.UnreadableText

    /** Abre un secreto guardado; si no se puede abrir devuelve el texto marcado como ilegible (ver [isSecretUnreadable]). */
    fun openSecret(tenant: Connection, stored: String?): String? = CrmSecrets.open(tenant, stored)

    // ---- Estados de reserva ----

    /** Estados de una reserva que aún esperan su check-in. */
    val CheckInStatuses: Set<String> get() = CrmAutomationRequirements.CheckInStatuses

    // ---- Compuerta de la extensión ----

    /** Motivo por el que la extensión [extensionId] no está activa en la empresa, o null si lo está. */
    fun extensionInactiveReason(tenant: Connection, extensionId: String): String? = CrmExtensions.inactive(tenant, extensionId)

    fun extensionEnabled(tenant: Connection, extensionId: String): Boolean = CrmExtensions.isEnabled(tenant, extensionId)

    /** Enciende o apaga el correo de bienvenida de quien gestiona las reservas (CrmReservationProvider); sin proveedor no hace nada. */
    fun setWelcomeEnabled(tenant: Connection, enabled: Boolean, actor: com.ideasdeveloper.bms.server.activity.ActivityActor) {
        val provider = CrmModuleExtensions.reservationProvider() ?: return
        CrmProviderGuard.call(provider.extensionId, "setWelcomeEnabled", Unit) { provider.setWelcomeEnabled(tenant, enabled, actor) }
    }

    // ---- Listados externos (CrmListingProvider): el catalogo que conecta otra extension ----

    /** Hay un catalogo de listados enlazado, listo y con su extension activa en la empresa; false si ninguna extension lo da. */
    fun listingsActive(tenant: Connection): Boolean = CrmModuleExtensions.listingProvider()?.let { provider ->
        CrmProviderGuard.call(provider.extensionId, "listingsActive", false) { provider.listingsActive(tenant) }
    } ?: false

    /** El listado [id] del catalogo; lanza [CrmListingException] (tambien sin catalogo enlazado). */
    fun listing(tenant: Connection, id: Long): CrmListing = listingProvider().listing(tenant, id)

    /** Marca el listado [id] como vendido en el catalogo; lanza [CrmListingException]. */
    fun markListingSold(tenant: Connection, id: Long, price: BigDecimal?, date: LocalDate, actor: com.ideasdeveloper.bms.server.activity.ActivityActor) =
        listingProvider().markListingSold(tenant, id, price, date, actor)

    private fun listingProvider(): CrmListingProvider =
        CrmModuleExtensions.listingProvider() ?: throw CrmListingException(tr("No hay un catalogo de propiedades conectado."))

    // ---- Etapas y estadia ----

    fun stages(tenant: Connection): List<CrmStage> = CrmRepository.stages(tenant)

    /** Lo que dice el CRM de las fechas de estadia que lee (check-in y check-out), para las tarjetas de las extensiones. */
    fun staySummary(tenant: Connection, fields: List<CrmField>): String = CrmStay.summary(CrmStay.load(tenant), fields)

    // ---- Usuarios, alcance y consultas de leads (sustituyen a CrmRepository para las extensiones) ----

    fun users(tenant: Connection): List<CrmUser> = CrmRepository.users(tenant)

    fun scope(tenant: Connection, permissions: ModulePermissions): CrmScope = CrmRepository.scope(tenant, permissions)

    fun actor(tenant: Connection, permissions: ModulePermissions, identity: UserIdentity? = null): CrmActor = CrmRepository.actor(tenant, permissions, identity)

    /** Quien actua en una herramienta MCP: el usuario del agente, con el nombre del agente. */
    fun actorFor(call: McpToolCall): CrmActor = CrmImportMcpTools.actor(call)

    fun leads(tenant: Connection, scope: CrmScope, filter: CrmLeadFilter, limit: Int, offset: Int): List<CrmLead> = CrmRepository.leads(tenant, scope, filter, limit, offset)

    fun matchCustomer(tenant: Connection, email: String, phone: String): UUID? = CrmRepository.matchCustomer(tenant, email, phone)

    fun customerScopeSql(scope: CrmScope): Pair<String, List<Any>>? = CrmRepository.customerScopeSql(scope)

    fun customerInScope(tenant: Connection, scope: CrmScope, customerId: UUID): Boolean = CrmRepository.customerInScope(tenant, scope, customerId)

    // ---- Etiquetas y utilidades de items y reservas ----

    val itemStatusLabels: Map<String, String> get() = CrmItems.statusLabels

    /** El estado de un item en el idioma de quien lo lee. */
    fun itemStatusLabel(status: String): String = CrmItems.statusLabel(status)

    fun reservationStatusLabel(status: String): String = CrmReservations.statusLabel(status)

    val reservationStatusLabels: Map<String, String> get() = CrmReservations.statusLabels

    fun splitEvenly(total: BigDecimal, parts: Int): List<BigDecimal> = CrmReservations.splitEvenly(total, parts)

    // ---- Campos y archivos adjuntos ----

    fun fields(tenant: Connection): List<CrmField> = CrmFields.all(tenant)

    fun removeField(tenant: Connection, field: CrmField, actor: com.ideasdeveloper.bms.server.activity.ActivityActor): Int = CrmFields.remove(tenant, field, actor)

    const val DocumentsFieldKey = CrmFields.Documents

    val DocumentsFieldLabel: String get() = CrmFields.DocumentsLabel

    const val MaxAttachmentBytes = CrmAttachments.MaxFileBytes

    /** Guarda un archivo importado directamente en el campo de archivos de un lead (ver [CrmAttachments.importLinked]). */
    fun importLinkedAttachment(
        tenant: Connection,
        files: ModuleFiles,
        leadId: UUID,
        fieldKey: String,
        name: String,
        path: String,
        contentType: String,
        content: java.io.InputStream,
        sourceRef: String,
        uploadedBy: String,
        actor: com.ideasdeveloper.bms.server.activity.ActivityActor,
    ) = CrmAttachments.importLinked(tenant, files, leadId, fieldKey, name, path, contentType, content, sourceRef, uploadedBy, actor)

    // ---- Importacion y herramientas ----

    /** Los destinos de importacion que ofrecen las extensiones instaladas (ver [CrmImportTarget]). */
    fun importTargets(): List<CrmImportTarget> = CrmModuleExtensions.importTargets()

    /** Convierte los errores del CRM en un error de herramienta MCP; NO es inline: su cuerpo no se copia dentro de las extensiones. */
    fun <T> checked(block: () -> T): T = CrmImportMcpTools.checked(block)

    fun strings(call: McpToolCall, key: String): List<String> = CrmImportMcpTools.strings(call, key)

    // ---- Reservas ----

    fun saveReservation(tenant: Connection, leadId: UUID, result: CrmReservationResult, start: LocalDate, end: LocalDate, rooms: String, email: String) =
        CrmReservations.save(tenant, leadId, result, start, end, rooms, email)

    fun reservationsForLead(tenant: Connection, leadId: UUID): List<CrmReservation> = CrmReservations.forLead(tenant, leadId)

    fun queryReservations(tenant: Connection, condition: String, bind: (PreparedStatement) -> Unit = {}): List<CrmReservation> =
        CrmReservations.query(tenant, condition, bind)

    fun markReservationCheckedIn(tenant: Connection, reservationId: UUID) = CrmReservations.markCheckedIn(tenant, reservationId)

    fun markReservationWelcomeSent(tenant: Connection, reservationId: UUID) = CrmReservations.markWelcomeSent(tenant, reservationId)

    fun updateReservationStatus(tenant: Connection, reservationId: UUID, status: String) = CrmReservations.updateStatus(tenant, reservationId, status)
}
