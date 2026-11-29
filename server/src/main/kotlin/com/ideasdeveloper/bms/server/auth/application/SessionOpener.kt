package com.ideasdeveloper.bms.server.auth.application

/** Who really opened a session: [Server] (central user [userId]) or [Company] (owner [userId] of [companyCode]). */
data class SessionOpener(val kind: String, val userId: java.util.UUID, val companyCode: String?) {
    companion object {
        const val Server = "server"
        const val Company = "company"
    }
}
