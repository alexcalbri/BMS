package com.ideasdeveloper.bms.server.viewas

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import java.net.URLDecoder

/**
 * What a read-only observation may do, as one table (VER_COMO_DISENO.md §3.2 and §3.4). Closed by default: any request that is not a
 * read is refused unless it is one of the three below, and the reads that are refused are listed here, so a new route can never be
 * open to an observation by forgetting about it (the route matrix test classifies every route of the tree against this table).
 */
object ViewAsPolicy {
    const val ExitPath = "/companies/me/view-as/exit"
    const val StatusPath = "/companies/me/view-as"
    const val AssistantStatusPath = "/companies/me/assistant/status"

    sealed interface Rule {
        /** The request goes on, read-only. */
        data object Read : Rule

        /** The observation ends and the answer is the route's own (204). */
        data object Exit : Rule

        /** A request that is not a read: refused with 403 VIEW_AS_READ_ONLY. */
        data object RefuseWrite : Rule

        /** A read that is not offered while observing: refused with 403 VIEW_AS_UNAVAILABLE. */
        data object RefuseRead : Rule

        /** The assistant's status, answered by the guard itself (not available). */
        data object AssistantStatus : Rule
    }

    private val webSession = Regex("/modules/[a-z][a-z0-9_]{0,62}/web-session")

    // Reads that are never offered while observing, whatever they answer. Lowercase, normalized paths.
    private val unavailable: List<Regex> = listOf(
        // The assistant's conversations are private to whoever holds the session (owner_key = self) and a turn sends the data to a provider.
        Regex("/companies/me/assistant(/.*)?"),
        // Personal connections of the observed user: tokens, OAuth grants, the MCP endpoint itself and the agent screens.
        Regex("/modules/agentes(/.*)?"),
        // State of the account's second step and every other action on it.
        Regex("/auth/two-factor(/.*)?"),
        Regex("/auth/password(/.*)?"),
        // Exports and copies of the company, and the observation's own list of targets (no nesting).
        Regex("/companies/me/activity/export"),
        Regex("/companies/me/backups(/.*)?"),
        Regex("/companies/[^/]+/view-as/targets"),
        // Anything a server session is for.
        Regex("/server(/.*)?"),
        // Attachments, downloads and exports under any name: no files and no exports while observing.
        Regex("(.*/)?(files?|downloads?|exports?|attachments?|backups?|uploads?)(/.*)?"),
    )

    /** The path as the routing will read it, or null when it cannot be read safely (dot segments, encoded separators, backslashes). */
    fun normalize(rawPath: String): String? {
        val path = rawPath.substringBefore('?').substringBefore('#')
        val decoded = try {
            URLDecoder.decode(path.replace("+", "%2B"), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            return null
        }
        // Decoding twice must not change it further ("%252e"): a path that needs it is not one of ours.
        val again = try {
            URLDecoder.decode(decoded.replace("+", "%2B"), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (again != decoded || decoded.contains('\\') || decoded.any { it.isISOControl() }) return null
        val segments = decoded.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "." || it == ".." }) return null
        return "/" + segments.joinToString("/").lowercase()
    }

    /** What to do with a request of an observation. A path that cannot be read safely is refused. */
    fun rule(method: String, rawPath: String): Rule {
        val verb = method.uppercase()
        val read = verb == "GET" || verb == "HEAD"
        val path = normalize(rawPath) ?: return if (read) Rule.RefuseRead else Rule.RefuseWrite
        if (verb == "POST" && (path == ExitPath || path == "/auth/logout")) return Rule.Exit
        if (verb == "GET" && path == AssistantStatusPath) return Rule.AssistantStatus
        if (!read) {
            // The web session of a module is the one write that goes on, except one the table keeps unavailable (the agents' one): it hands the page the observed user's own token.
            return if (verb == "POST" && webSession.matches(path) && unavailable.none { it.matches(path) }) Rule.Read else Rule.RefuseWrite
        }
        return if (unavailable.any { it.matches(path) }) Rule.RefuseRead else Rule.Read
    }

    /** Whether [path] belongs to the static pages of a web module (their HTML, styles, scripts, images and fonts may leave the server). */
    fun isWebModulePage(rawPath: String): Boolean = normalize(rawPath)?.let { Regex("/modules/[a-z][a-z0-9_]{0,62}/web(/.*)?").matches(it) } == true

    /**
     * Whether a response may leave the server to an observation: JSON; the pages, styles, scripts, images and fonts of web modules; and the text of an
     * error. Anything else (CSV, PDF, images, archives, event streams, whatever an attachment is) is replaced by 403 VIEW_AS_UNAVAILABLE,
     * as is any response that asks to be saved as a file.
     */
    fun responseAllowed(contentType: ContentType?, status: HttpStatusCode, rawPath: String, contentDisposition: String?): Boolean {
        if (contentDisposition?.contains("attachment", ignoreCase = true) == true) return false
        if (contentType == null) return true
        val type = contentType.withoutParameters()
        if (type.match(ContentType.Application.Json) || (type.contentType == "application" && type.contentSubtype.endsWith("+json"))) return true
        val web = isWebModulePage(rawPath)
        // The module's own code and look (never data): its page, styles, scripts, images and fonts.
        if (web && (type.match(ContentType.Text.Html) || type.match(ContentType.Text.CSS) || type.match(ContentType.Text.JavaScript) ||
                type.match(ContentType.Application.JavaScript) || type.contentType == "image" || type.contentType == "font" ||
                type.contentSubtype.startsWith("font-"))
        ) return true
        // The plain text of an error ("Not Found") is no file.
        if (status.value >= 400 && (type.match(ContentType.Text.Any))) return true
        return false
    }

    /** A route-shaped key of a refused write, with ids collapsed, so the log gets one row per kind of attempt. */
    fun attemptKey(method: String, rawPath: String): String {
        val path = normalize(rawPath) ?: "/?"
        val shape = path.split('/').filter { it.isNotEmpty() }.joinToString("/") { part ->
            if (part.all { it.isDigit() } || Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}").matches(part)) "*" else part
        }
        return method.uppercase() + " /" + shape
    }
}
