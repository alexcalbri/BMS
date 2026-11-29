package com.ideasdeveloper.bms.server.app

import com.ideasdeveloper.bms.server.activity.ActivityActorDeclarations
import com.ideasdeveloper.bms.server.activity.ActivityReservedNames
import com.ideasdeveloper.bms.server.extensions.ServerExtension
import com.ideasdeveloper.bms.server.modules.ServerModule
import java.sql.Connection
import javax.sql.DataSource

/**
 * Names of the log's actors that the loaded packages declare (BOUNDARY_CLEANUP.md 5.2 sources 1, 2 and 5), read before routes and
 * jobs open: the stored set, the manifests of every row of server_extensions (removed ones included), the module.json and
 * extension.json inside the loaded packages, and the one-time backfill from the companies' logs. If the control database does
 * not answer, the last set loaded stays in use, an error is logged and the load is retried in the background.
 */
internal fun reserveActivityActorNames(
    central: DataSource,
    modules: List<ServerModule>,
    extensions: List<ServerExtension>,
    companyDatabases: () -> List<String>,
    connect: (String) -> Connection?,
    afterMigrations: () -> Unit,
) {
    ActivityReservedNames.attach(central)
    val declared = modules.flatMap { module ->
        resourceText(module.javaClass.classLoader, "modules/${module.definition.id}/module.json")?.let(ActivityActorDeclarations::names).orEmpty()
    } + extensions.flatMap { extension ->
        resourceText(extension.javaClass.classLoader, "extensions/${extension.manifest.id}/extension.json")?.let(ActivityActorDeclarations::names).orEmpty()
    }
    val load = { ActivityReservedNames.load() and ActivityReservedNames.loadFromExtensions() and ActivityReservedNames.declare(declared) }
    if (!load()) ActivityReservedNames.retryInBackground("the load at startup", load)
    // The companies' logs are read once the tenant migrations ran; a failure leaves the marker unset and it is tried again next start.
    ActivityReservedNames.retryInBackground("the backfill") {
        afterMigrations()
        ActivityReservedNames.backfill(companyDatabases, connect)
    }
}

internal fun resourceText(loader: ClassLoader?, path: String): String? =
    runCatching { loader?.getResourceAsStream(path)?.use { it.readBytes().decodeToString() } }.getOrNull()
