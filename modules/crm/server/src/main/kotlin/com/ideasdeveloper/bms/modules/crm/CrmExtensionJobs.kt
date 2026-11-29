package com.ideasdeveloper.bms.modules.crm

import com.ideasdeveloper.bms.modules.crm.providers.CrmProviderGuard
import com.ideasdeveloper.bms.modules.crm.api.CrmExtensions
import com.ideasdeveloper.bms.server.extensions.ServerExtension
import com.ideasdeveloper.bms.server.modules.ModuleJob

/**
 * Los trabajos periodicos de las extensiones del CRM (ServerExtension.jobs). El planificador del Core solo ejecuta los de los modulos,
 * asi que el CRM las ofrece como suyas, con el id que la extension les puso (los ids de siempre: "encuentra24", "cloudbeds-welcome"...):
 *
 *  - un trabajo corre solo en las empresas donde su extension esta activa;
 *  - un [LinkageError] del trabajo se avisa a Core como fallo de la extension y no marca al CRM; cualquier otro fallo sigue el camino
 *    de siempre (el planificador lo registra);
 *  - un id que ya usa un trabajo del CRM (o una extension anterior) se ignora, para no pisar su ultima ejecucion.
 */
internal object CrmExtensionJobs {
    private val log = org.slf4j.LoggerFactory.getLogger("CrmExtensionJobs")

    fun of(extensions: List<ServerExtension>, takenIds: Collection<String>): List<ModuleJob> {
        val taken = takenIds.toMutableSet()
        return extensions.flatMap { extension ->
            val id = extension.manifest.id
            CrmProviderGuard.call(id, "jobs", emptyList()) { extension.jobs }.mapNotNull { job ->
                if (taken.add(job.id)) wrap(id, job) else null.also { log.warn("Trabajo ignorado de la extension {}: el id {} ya existe en el CRM.", id, job.id) }
            }
        }
    }

    private fun wrap(extensionId: String, job: ModuleJob) = ModuleJob(job.id, job.interval, job.dailyAt, job.scheduleFor, job.longRunning) { context ->
        if (CrmExtensions.isEnabled(context.tenant, extensionId)) {
            try {
                job.run(context)
            } catch (failure: LinkageError) {
                CrmProviderGuard.report(extensionId, "job:${job.id}", failure)
            }
        }
    }
}
