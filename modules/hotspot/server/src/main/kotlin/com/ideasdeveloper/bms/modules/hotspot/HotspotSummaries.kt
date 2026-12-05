package com.ideasdeveloper.bms.modules.hotspot

import com.ideasdeveloper.bms.server.i18n.tr
import com.ideasdeveloper.bms.server.modules.ModuleSummaries
import com.ideasdeveloper.bms.server.modules.ModuleSummaryDefinition
import com.ideasdeveloper.bms.server.modules.ModuleSummaryValue
import com.ideasdeveloper.bms.server.modules.UserModuleAccess
import com.ideasdeveloper.bms.ui.UiLabelColor
import com.ideasdeveloper.bms.ui.UiNavigate
import java.sql.Connection
import java.sql.Date
import java.time.LocalDate

/**
 * The hotspot in the summaries of the main view of the app: "Personas que usaron el formulario gratuito" (distinct emails that registered with the
 * portal form, the free WiFi, in the last [WindowDays] days). It needs hotspot.reports.view, like the visitor list it leads to, which opens with the
 * same window and access mode (`days`, `access`).
 */
object HotspotSummaries : ModuleSummaries {
    const val FreeForm = "free_form"
    const val WindowDays = 30

    override fun definitions(access: UserModuleAccess): List<ModuleSummaryDefinition> {
        if (access.permissions(HotspotModule.id)?.has(HotspotScreens.ReportsView) != true) return emptyList()
        return listOf(ModuleSummaryDefinition(FreeForm, tr("Personas que usaron el formulario gratuito (30 dias)"), color = UiLabelColor.Teal))
    }

    override fun values(tenant: Connection, access: UserModuleAccess, ids: Set<String>): List<ModuleSummaryValue> {
        if (FreeForm !in ids || access.permissions(HotspotModule.id)?.has(HotspotScreens.ReportsView) != true) return emptyList()
        val since = LocalDate.now().minusDays(WindowDays.toLong())
        val people = tenant.prepareStatement(
            "SELECT count(DISTINCT lower(email)) FROM hotspot_registrations WHERE access_mode = ? AND created_at::date >= ?"
        ).use { query ->
            query.setString(1, HotspotReports.FormAccessMode)
            query.setDate(2, Date.valueOf(since))
            query.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else 0L }
        }
        return listOf(ModuleSummaryValue(FreeForm, people, UiNavigate("visitors", mapOf("days" to WindowDays.toString(), "access" to HotspotReports.FormAccessMode))))
    }
}
