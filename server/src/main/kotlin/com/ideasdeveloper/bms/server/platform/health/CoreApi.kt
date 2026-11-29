package com.ideasdeveloper.bms.server.platform.health

/**
 * First Core version whose binary API a package must have been compiled against to load (CRM_EXTENSION_API.md C0.6).
 * Null: every package loads (a plain val: Kotlin does not allow a nullable const). A release that breaks the binary API sets it to its own version, so an older jar is not
 * loaded and the panel says why instead of failing inside a request. 0.17.0 moved the SDK types of storage, mail, notifications and the workspace
 * (CRM_EXTENSION_API.md R1-R5) and took monday's outbound client out of the Core (BOUNDARY_CLEANUP.md L6): jars compiled before it do not link.
 */
val CoreApiSince: String? = "0.17.0"
