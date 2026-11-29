package com.ideasdeveloper.bms.server.company.api

import com.ideasdeveloper.bms.server.platform.health.PackageHealth

/** The health of the package [kind] ("module" or "extension") [id] as the panel shows it. */
fun PackageHealth.responseOf(kind: String, id: String): PackageHealthDto {
    val problems = problemsOf(kind, id)
    return PackageHealthDto(
        status = if (problems.isEmpty()) "ok" else "incompatible",
        parts = problems.map { it.part },
        error = problems.firstOrNull()?.error,
        builtWithCore = builtWithCore(kind, id),
    )
}
