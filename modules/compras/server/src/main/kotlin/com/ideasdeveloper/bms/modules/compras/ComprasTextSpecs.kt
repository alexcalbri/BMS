package com.ideasdeveloper.bms.modules.compras

import com.ideasdeveloper.bms.modules.compras.api.ComprasModule
import com.ideasdeveloper.bms.server.texts.RecordTextSpec
import com.ideasdeveloper.bms.server.texts.RecordValues

/**
 * The free text of Compras in the common mechanism of the Core (TRADUCCION_FASES_FINALES.md F-E): the description and the reason of the decision of a request, and
 * the notes of a quote. The titles, suppliers, names, departments and the history are never translated. The job `text-intake` runs [all]. What is hidden from the
 * translator before a text goes out are the names of the people involved, the title of the request, the supplier and the department (one query for the whole batch).
 */
object ComprasTextSpecs {
    val Request: RecordTextSpec = RecordTextSpec(
        moduleId = ComprasModule.id, entity = "request", table = "compras_requests", columns = listOf("description", "decision_reason"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT r.id, r.requester_name, r.decided_by_name, ARRAY(SELECT q.quoted_by_name FROM compras_quotes q WHERE q.request_id = r.id LIMIT ${RecordValues.Cut}), r.title, d.name, " +
                    "ARRAY(SELECT q.supplier FROM compras_quotes q WHERE q.request_id = r.id LIMIT ${RecordValues.Cut}) FROM compras_requests r LEFT JOIN compras_departments d ON d.id = r.department_id WHERE r.id = ANY(?)",
                ids, nameColumns = 3,
            )
        },
    )

    val Quote: RecordTextSpec = RecordTextSpec(
        moduleId = ComprasModule.id, entity = "quote", table = "compras_quotes", columns = listOf("notes"),
        values = { tenant, ids ->
            RecordValues.read(
                tenant,
                "SELECT q.id, q.quoted_by_name, r.requester_name, r.decided_by_name, q.supplier, r.title FROM compras_quotes q JOIN compras_requests r ON r.id = q.request_id WHERE q.id = ANY(?)",
                ids, nameColumns = 3,
            )
        },
    )

    /** What the job `text-intake` of Compras evaluates. */
    val all: List<RecordTextSpec> = listOf(Request, Quote)
}
