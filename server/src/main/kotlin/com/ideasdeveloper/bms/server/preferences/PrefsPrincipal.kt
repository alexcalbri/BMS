package com.ideasdeveloper.bms.server.preferences

import java.util.UUID

/**
 * Whose preferences these are, in the database of one company: a user of the company ([User], their application_users id there) or a
 * server person who works in it without being one of its users ([Server]: the server owner or a central administrator, their id in the
 * control database). Two principals with the same id and different kind are different people; the kind is part of every key.
 */
data class PrefsPrincipal(val kind: Kind, val id: UUID) {
    enum class Kind(val id: String) { User("user"), Server("server") }

    companion object {
        fun user(id: UUID) = PrefsPrincipal(Kind.User, id)
        fun server(id: UUID) = PrefsPrincipal(Kind.Server, id)
    }
}
