package io.github.axtraplugins.ryzumi.spotify.parser

import frb.axtra.network.NetLink
import frb.axtra.network.NetUris
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Parses Spotify URLs, `spotify:` URIs, and plugin `spotify:<trackId>` URIs into [NetLink].
 *
 * Supported formats:
 * - `spotify:<22-char-track-id>` (Axtra plugin URI)
 * - `spotify:track:<id>`, `spotify:album:<id>`, `spotify:artist:<id>`, `spotify:playlist:<id>`
 * - `https://open.spotify.com/track/<id>`, `/album/<id>`, `/artist/<id>`, `/playlist/<id>`
 * - `https://open.spotify.com/intl-id/track/<id>` (locale-prefixed URLs)
 * - `https://open.spotify.com/embed/track/<id>` (embed URLs)
 * - `https://play.spotify.com/...`, `https://open.spotify.com/user/<user>/playlist/<id>`
 */
object SpotifyLinkParser {
    const val SCHEME = "spotify"

    private val SPOTIFY_ID_REGEX = Regex("""^[A-Za-z0-9]{22}$""")
    private val SPOTIFY_URI_REGEX = Regex(
        """spotify:(track|album|artist|playlist):([A-Za-z0-9]{22})""",
        RegexOption.IGNORE_CASE,
    )
    private val URL_REGEX = Regex(
        """(?:https?://)?(?:open|play)\.spotify\.com/[^\s<>"]+""",
        RegexOption.IGNORE_CASE,
    )
    private val SHORT_URL_REGEX = Regex(
        """(?:https?://)?(?:spotify\.link|spoti\.fi|spotify\.app\.link)/[^\s<>"]+""",
        RegexOption.IGNORE_CASE,
    )
    private val SPOTIFY_HOSTS = setOf("open.spotify.com", "play.spotify.com")

    fun parse(text: String): NetLink? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null

        // 1. Standard Spotify URIs: spotify:track:<id>, spotify:album:<id>, ...
        SPOTIFY_URI_REGEX.find(trimmed)?.let { match ->
            val kind = match.groupValues[1].lowercase()
            val id = match.groupValues[2]
            return buildLink(kind, id)
        }

        // 2. Direct Axtra plugin URI: spotify:<22-char-track-id>
        if (NetUris.schemeOf(trimmed).equals(SCHEME, ignoreCase = true)) {
            val id = NetUris.idOf(trimmed)?.trim()
            if (id != null && SPOTIFY_ID_REGEX.matches(id)) {
                return NetLink.Song(NetUris.of(SCHEME, id), null)
            }
            return null
        }

        // 3. open.spotify.com / play.spotify.com URLs
        val rawMatch = URL_REGEX.find(trimmed)?.value ?: return null
        val withScheme = if (rawMatch.startsWith("http://", ignoreCase = true) ||
            rawMatch.startsWith("https://", ignoreCase = true)
        ) {
            rawMatch
        } else {
            "https://$rawMatch"
        }
        val url = withScheme.trimEnd('.', ',', ')', ']', '!', '?').toHttpUrlOrNull() ?: return null
        if (url.host.lowercase() !in SPOTIFY_HOSTS) return null

        val segments = url.pathSegments.filter { it.isNotBlank() }.toMutableList()
        if (segments.isEmpty()) return null

        // Strip locale prefix like /intl-id/ or /intl-en/
        if (segments.first().startsWith("intl-", ignoreCase = true)) {
            segments.removeAt(0)
        }
        // Strip /embed/ prefix
        if (segments.firstOrNull().equals("embed", ignoreCase = true)) {
            segments.removeAt(0)
        }
        // Handle legacy /user/<username>/playlist/<id>
        if (segments.size >= 4 &&
            segments[0].equals("user", ignoreCase = true) &&
            segments[2].equals("playlist", ignoreCase = true)
        ) {
            val id = segments[3]
            return if (SPOTIFY_ID_REGEX.matches(id)) NetLink.Playlist(id) else null
        }

        val kind = segments.getOrNull(0)?.lowercase() ?: return null
        val id = segments.getOrNull(1) ?: return null
        if (!SPOTIFY_ID_REGEX.matches(id)) return null

        return buildLink(kind, id)
    }

    fun extractShortUrl(text: String): String? {
        val raw = SHORT_URL_REGEX.find(text.trim())?.value ?: return null
        val cleaned = raw.trimEnd('.', ',', ')', ']', '!', '?')
        return if (cleaned.startsWith("http://", ignoreCase = true) ||
            cleaned.startsWith("https://", ignoreCase = true)
        ) {
            cleaned
        } else {
            "https://$cleaned"
        }
    }

    fun isValidSpotifyId(id: String): Boolean = SPOTIFY_ID_REGEX.matches(id.trim())

    private fun buildLink(kind: String, id: String): NetLink? = when (kind) {
        "track" -> NetLink.Song(NetUris.of(SCHEME, id), null)
        "album" -> NetLink.Album(id)
        "artist" -> NetLink.Artist(id)
        "playlist" -> NetLink.Playlist(id)
        else -> null
    }
}
