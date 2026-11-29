package com.ideasdeveloper.bms.modules.crm.api

import java.time.Instant
import java.time.LocalDate
import java.util.UUID

// Rows read from a source: the column names in order and each row as column -> value.
// [types]: type of each column as the source reports it, when it does.
data class CrmTable(val columns: List<String>, val rows: List<Map<String, String>>, val types: Map<String, String> = emptyMap())

class CrmImportException(message: String) : Exception(message)

data class CrmImportJob(
    val id: UUID,
    val source: String,
    val name: String,
    val status: String,
    val mapping: CrmImportMapping,
    val columns: List<String>,
    val total: Int,
    val processed: Int,
    val created: Int,
    val updated: Int,
    val skipped: Int,
    val conflicts: Int,
    val errors: Int,
    val createdAt: Instant,
    // Ids de origen que una fuente externa aun debe leer (estado reading) y por que fallo un job.
    val boards: List<String> = emptyList(),
    val error: String = "",
    // Tipo de cada columna como lo informo la fuente, para tipar los campos que crea la importacion.
    val columnTypes: Map<String, String> = emptyMap(),
)

data class CrmImportNote(val date: LocalDate?, val author: String, val text: String)

// How a job turns columns into CRM fields and source values into stages, users and interests.
data class CrmImportMapping(
    val columns: Map<String, String> = emptyMap(),
    val stages: Map<String, String> = emptyMap(),
    val owners: Map<String, String> = emptyMap(),
    val interests: Map<String, String> = emptyMap(),
)
