package com.ideasdeveloper.bms.server.viewas

import java.util.UUID

/** A user of a company as the rules of "ver como" read them, live from its database. */
data class ViewAsPerson(
    val id: UUID,
    val active: Boolean,
    val businessOwner: Boolean,
    val name: String,
    val username: String,
    val granted: Set<String>,
)

/**
 * Who may see the app as whom (VER_COMO_DISENO.md §2.2), as pure rules. The service reads the facts and asks again on EVERY request
 * of the observation, so a change of permission, a deactivation or a new business owner ends it at once.
 */
object ViewAsRules {
    /** The one who asks: a user of the company, or a server person (who has no row among the company's users). */
    data class Viewer(val userId: UUID?, val businessOwner: Boolean, val granted: Set<String>, val serverPerson: Boolean) {
        /** A server person that observes from the server's own route (no company user behind it): the only one who may see the business owner. */
        val fromServerRoute: Boolean get() = serverPerson && userId == null

        /** Whether the viewer holds the company permission (a server person is authorised by its own server permission instead). */
        fun mayView(permission: String): Boolean = serverPerson || businessOwner || permission in granted
    }

    /**
     * Whether [target] may be observed by [viewer]: active, never the viewer themself, and (for a company user) holding no more than the
     * viewer holds (equal or fewer permissions). One exception: the business owner can be seen only from the server route, by the server
     * owner or an administrator with server.companies.view_as, so a company user never gets them, whatever they hold. A server person is
     * never a target (it has no row among the company's users).
     */
    fun mayObserve(viewer: Viewer, target: ViewAsPerson): Boolean {
        if (!target.active) return false
        if (viewer.userId != null && viewer.userId == target.id) return false
        if (target.businessOwner) return viewer.fromServerRoute
        if (viewer.serverPerson || viewer.businessOwner) return true
        return viewer.granted.containsAll(target.granted)
    }
}
