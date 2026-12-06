package com.ideasdeveloper.bms.modules.crm.routes

import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.ui.UiNotice
import com.ideasdeveloper.bms.ui.UiScreen
import com.ideasdeveloper.bms.ui.UiTone
import com.ideasdeveloper.bms.modules.crm.CrmImport
import com.ideasdeveloper.bms.modules.crm.api.CrmImportException
import com.ideasdeveloper.bms.modules.crm.screens.CrmImportScreens
import com.ideasdeveloper.bms.modules.crm.CrmStay
import com.ideasdeveloper.bms.modules.crm.CrmTranslate
import com.ideasdeveloper.bms.modules.crm.api.CrmValidationException
import com.ideasdeveloper.bms.modules.crm.importing.CrmImportParse

/** Las acciones de pantalla de las integraciones y las importaciones; [handle] devuelve nulo si la accion no es de este grupo. */
internal object CrmIntegrationActions {
    fun handle(request: CrmActionRequest, key: String): UiScreen? = with(request) {
        when (key) {
            "integrations:staySave" -> {
                val lost = try {
                    CrmStay.save(tenant, CrmStay.parseSelection(values, context.fields), actor.activity)
                } catch (failure: CrmValidationException) {
                    return show("integrations", UiNotice(failure.message.orEmpty(), UiTone.Danger), emptyMap())
                }
                show("integrations", UiNotice(tr("Fechas de estadia guardadas.{0}", CrmStay.lostNote(lost)), if (lost > 0) UiTone.Warning else UiTone.Success), emptyMap())
            }
            "integrations:translationSave" -> {
                try {
                    CrmTranslate.save(tenant, CrmTranslate.merge(CrmTranslate.load(tenant), CrmTranslate.company(tenant), values, context.fields), actor.activity)
                } catch (failure: CrmValidationException) {
                    return show("integrations", UiNotice(failure.message.orEmpty(), UiTone.Danger), emptyMap(), values)
                }
                show("integrations", UiNotice(tr("Traduccion guardada."), UiTone.Success), emptyMap())
            }
            "import:text", "import:url" -> {
                val (source, name, table) = try {
                    when (params["op"]) {
                        "text" -> Triple("file", values["name"].orEmpty().trim().ifEmpty { tr("CSV pegado {0}", context.today) }, CrmImportParse.csv(values["csv"].orEmpty()))
                        "url" -> values["url"].orEmpty().trim().let { url -> Triple("file", url.substringAfterLast('/').take(80).ifEmpty { "Archivo" }, CrmImport.fromUrl(url)) }
                        else -> return show("import", UiNotice(tr("Operacion de importacion desconocida."), UiTone.Danger), emptyMap())
                    }
                } catch (failure: CrmImportException) {
                    return show("import", UiNotice(failure.message.orEmpty(), UiTone.Danger), emptyMap())
                }
                val job = CrmImport.create(tenant, source, name, table, actor.userId, actor.activity)
                show("importjob", UiNotice(tr("{0} filas leidas. Revisa el mapeo.", table.rows.size), UiTone.Success), mapOf("job" to job.toString()))
            }
            "importjob:map", "importjob:preset", "importjob:start", "importjob:cancel" -> {
                val job = uuid("job")?.let { CrmImport.job(tenant, it) } ?: return show("import", UiNotice(tr("Esa importacion ya no existe."), UiTone.Warning), emptyMap())
                val back = mapOf("job" to job.id.toString())
                when (params["op"]) {
                    "map", "preset" -> {
                        if (job.status != "mapping") return show("importjob", UiNotice(tr("Esa importacion ya empezo."), UiTone.Warning), back)
                        val mapping = if (params["op"] == "preset") {
                            CrmImport.presets(tenant)[values["preset"]] ?: return show("importjob", UiNotice(tr("Ese mapeo ya no existe."), UiTone.Warning), back)
                        } else CrmImportScreens.mapping(context, job, values)
                        // Columns marked "Crear campo..." become fields of the CRM or of the customer first.
                        val created = CrmImport.saveMappingCreatingFields(tenant, job, mapping, actor.activity)
                        val saved = CrmImport.job(tenant, job.id)!!
                        values["presetName"]?.trim()?.takeIf { it.isNotEmpty() }?.let { CrmImport.savePreset(tenant, it, saved.mapping, actor.activity) }
                        val preview = CrmImport.preview(tenant, saved, CrmImport.Context(context.stages, context.interests, context.users, context.today, saved.source))
                        val missing = if ("name" !in mapping.columns.values && "email" !in mapping.columns.values && "phone" !in mapping.columns.values) tr(" Ninguna columna es nombre, correo o telefono.") else ""
                        show(
                            "importjob",
                            UiNotice(
                                (if (created.isEmpty()) "" else tr("Campos creados: {0}. ", created.joinToString())) +
                                    tr("Vista previa: {0} nuevos, {1} actualizados, {2} por revisar, {3} omitidos.{4}", preview.created, preview.updated, preview.conflicts, preview.skipped, missing),
                                if (missing.isEmpty()) UiTone.Success else UiTone.Warning,
                            ),
                            back,
                        )
                    }
                    "start" -> {
                        if (job.status != "mapping") return show("importjob", UiNotice(tr("Esa importacion ya empezo."), UiTone.Warning), back)
                        if (job.mapping.columns.values.none { it in setOf("name", "email", "phone") }) return show("importjob", UiNotice(tr("Mapea al menos el nombre, el correo o el telefono."), UiTone.Danger), back)
                        CrmImport.setStatus(tenant, job, "running", actor.activity)
                        show("importjob", UiNotice(tr("Importacion en marcha: se aplican 300 filas por minuto."), UiTone.Success), back)
                    }
                    else -> {
                        CrmImport.setStatus(tenant, job, "canceled", actor.activity)
                        show("import", UiNotice(tr("Importacion {0} cancelada.", job.name), UiTone.Success), emptyMap())
                    }
                }
            }
            else -> null
        }
    }
}
