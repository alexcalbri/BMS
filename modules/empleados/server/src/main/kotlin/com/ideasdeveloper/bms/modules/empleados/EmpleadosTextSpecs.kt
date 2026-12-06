package com.ideasdeveloper.bms.modules.empleados

import com.ideasdeveloper.bms.modules.empleados.api.EmpleadosModule
import com.ideasdeveloper.bms.server.texts.RecordTextSpec
import com.ideasdeveloper.bms.server.texts.RecordValues

/**
 * The free text of Empleados in the common mechanism of the Core (TRADUCCION_FASES_FINALES.md F-E): the notes and the availability of an employee, the note of a shift
 * and the reason and the answer of an absence. The names, job titles, sites, departments and the activity are never translated. The job `text-intake` runs [all]. What is
 * hidden from the translator before a text goes out are the name, the job title, the phone and the email of the employee and the names of the people involved (one
 * query for the whole batch).
 */
object EmpleadosTextSpecs {
    val Employee: RecordTextSpec = RecordTextSpec(
        moduleId = EmpleadosModule.id, entity = "employee", table = "empleados_employees", columns = listOf("notes", "availability"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT e.id, e.full_name, u.display_name, e.job_title, e.phone, e.email, s.name, d.name FROM empleados_employees e LEFT JOIN application_users u ON u.id = e.user_id " +
                    "LEFT JOIN empleados_sites s ON s.id = e.site_id LEFT JOIN empleados_departments d ON d.id = e.department_id WHERE e.id = ANY(?)",
                ids, nameColumns = 2,
            )
        },
    )

    val Shift: RecordTextSpec = RecordTextSpec(
        moduleId = EmpleadosModule.id, entity = "shift", table = "empleados_shifts", columns = listOf("note"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT t.id, e.full_name, u.display_name, creator.display_name, e.job_title, e.phone, e.email, s.name FROM empleados_shifts t " +
                    "JOIN empleados_employees e ON e.id = t.employee_id LEFT JOIN empleados_sites s ON s.id = t.site_id LEFT JOIN application_users u ON u.id = e.user_id " +
                    "LEFT JOIN application_users creator ON creator.id = t.created_by WHERE t.id = ANY(?)",
                ids, nameColumns = 3,
            )
        },
    )

    val Absence: RecordTextSpec = RecordTextSpec(
        moduleId = EmpleadosModule.id, entity = "absence", table = "empleados_absences", columns = listOf("reason", "decision_note"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT a.id, e.full_name, u.display_name, decider.display_name, requester.display_name, e.job_title, e.phone, e.email FROM empleados_absences a " +
                    "JOIN empleados_employees e ON e.id = a.employee_id LEFT JOIN application_users u ON u.id = e.user_id " +
                    "LEFT JOIN application_users decider ON decider.id = a.decided_by LEFT JOIN application_users requester ON requester.id = a.requested_by WHERE a.id = ANY(?)",
                ids, nameColumns = 4,
            )
        },
    )

    /** What the job `text-intake` of Empleados evaluates. */
    val all: List<RecordTextSpec> = listOf(Employee, Shift, Absence)
}
