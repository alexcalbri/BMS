package com.ideasdeveloper.bms.server.viewas

import com.ideasdeveloper.bms.server.activity.ActivityActions
import com.ideasdeveloper.bms.server.activity.ActivityActor
import com.ideasdeveloper.bms.server.activity.CoreActivity
import com.ideasdeveloper.bms.server.admins.AuditActor
import com.ideasdeveloper.bms.server.auth.infrastructure.database.LoginDatabases
import java.sql.Connection

/**
 * The rows "ver como" leaves in the company's activity log (module core, entity user = the observed person, no content seen):
 * start, end and refused writes. The actor is always the REAL person: the user, the business owner behind a switcher session with the
 * server person, or the server person; the observed user never appears as the actor.
 */
internal class ViewAsActivity(private val databases: LoginDatabases) {
    /** The real person behind [record] as the log names them. */
    fun actor(tenant: Connection, record: ViewAsRecord): ActivityActor {
        if (!record.byServerPerson) {
            return CoreActivity.tenantPerson(tenant, record.realUserId) ?: ActivityActor.user(record.realUserId, "Usuario")
        }
        val person = databases.serverPerson(record.realUserId)
        val name = person?.name ?: if (record.realKind == AuditActor.ServerOwnerKind) "Dueno del servidor" else "Administrador del servidor"
        if (record.parentScope == ViewAsRecord.ParentCompany) {
            // A switcher session: the business owner user of the company, opened by the server person.
            val owner = CoreActivity.tenantPerson(tenant, record.viewerUserId)
            return ActivityActor.switcher(record.viewerUserId, owner?.name ?: "Business owner", record.realKind, record.realUserId, name)
        }
        return ActivityActor.fromAudit(AuditActor(person?.login ?: name, record.realUserId, record.realKind), name)
    }

    fun started(tenant: Connection, record: ViewAsRecord, targetName: String) =
        write(tenant, record, targetName, ActivityActions.ViewAsStarted, "Empezo a ver la app como $targetName (solo lectura).")

    fun ended(tenant: Connection, record: ViewAsRecord, targetName: String, reason: String) {
        val why = when (reason) {
            ViewAsRecord.Exit -> "salio"
            ViewAsRecord.Expired -> "caduco"
            ViewAsRecord.Refused -> "no se pudo completar"
            else -> "se cerro porque cambio una condicion (sesion de origen, permisos o la persona observada)"
        }
        write(tenant, record, targetName, ActivityActions.ViewAsEnded, "Dejo de ver la app como $targetName ($why).")
    }

    fun writeRefused(tenant: Connection, record: ViewAsRecord, targetName: String, attempt: String) =
        write(tenant, record, targetName, ActivityActions.ViewAsWriteRefused, "Intento $attempt mientras veia la app como $targetName; se rechazo.")

    private fun write(tenant: Connection, record: ViewAsRecord, targetName: String, action: String, summary: String) {
        CoreActivity.recordEvent(tenant, actor(tenant, record).copy(origin = ActivityActor.Origins.ViewAs), "user", record.targetUserId.toString(), targetName, action, summary)
    }
}
