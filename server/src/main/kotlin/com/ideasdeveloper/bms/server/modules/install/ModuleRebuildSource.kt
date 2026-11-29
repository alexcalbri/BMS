package com.ideasdeveloper.bms.server.modules.install

import com.ideasdeveloper.bms.server.modules.GitHubLocation

/** Where the code of an installed module package comes from, for rebuilding it (C0.7). */
internal object ModuleRebuildSource {
    private val Pinned = Regex("https://codeload\\.github\\.com/([A-Za-z0-9][A-Za-z0-9._-]{0,99})/([A-Za-z0-9][A-Za-z0-9._-]{0,99})/zip/([0-9a-f]{40})")

    /**
     * The location pinned by a server_modules.package_url (https://codeload.github.com/<owner>/<repo>/zip/<40 hex>) in the
     * catalog folder [catalogPath]; null when the URL is not pinned to a commit or the catalog is not a GitHub folder.
     */
    fun pinned(packageUrl: String, catalogPath: String?): GitHubLocation? {
        val match = Pinned.matchEntire(packageUrl.trim()) ?: return null
        val path = catalogPath?.trim()?.trim('/')?.takeIf { it.isNotEmpty() } ?: return null
        return GitHubLocation(match.groupValues[1], match.groupValues[2], match.groupValues[3], path)
    }
}
