package io.github.axtraplugins.ryzumi.spotify.parser

import kotlin.math.abs

/**
 * Scores YouTube Music search candidates against a Spotify track to find the most accurate
 * full-length audio match (similar to Spotube / spotDL matching logic).
 */
object SpotifyTrackMatcher {
    data class Candidate(
        val videoId: String,
        val title: String,
        val artist: String?,
        val album: String?,
        val durationMs: Long,
        val isOfficialSong: Boolean = true,
    )

    fun selectBestMatch(
        targetTitle: String,
        targetArtist: String?,
        targetAlbum: String?,
        targetDurationMs: Long,
        candidates: List<Candidate>,
    ): Candidate? {
        if (candidates.isEmpty()) return null
        return candidates
            .map { it to score(targetTitle, targetArtist, targetAlbum, targetDurationMs, it) }
            .filter { it.second > MIN_ACCEPTABLE_SCORE }
            .maxByOrNull { it.second }
            ?.first
            ?: candidates.firstOrNull()
    }

    internal fun score(
        targetTitle: String,
        targetArtist: String?,
        targetAlbum: String?,
        targetDurationMs: Long,
        candidate: Candidate,
    ): Double {
        var score = 0.0

        val normTargetTitle = normalize(targetTitle)
        val normCandTitle = normalize(candidate.title)
        val titleSim = tokenOverlap(normTargetTitle, normCandTitle)
        score += titleSim * 45.0
        if (normTargetTitle == normCandTitle) score += 10.0

        // Artist similarity
        val normTargetArtists = splitArtists(targetArtist)
        val normCandArtist = normalize(candidate.artist.orEmpty())
        val normCandCombined = "$normCandArtist $normCandTitle"
        if (normTargetArtists.isNotEmpty()) {
            val matchedArtists = normTargetArtists.count { a ->
                a.isNotBlank() && (normCandArtist.contains(a) || normCandCombined.contains(a))
            }
            score += (matchedArtists.toDouble() / normTargetArtists.size) * 30.0
        }

        // Duration proximity (very strong signal to avoid previews, live versions, sped-up edits)
        if (targetDurationMs > 0L && candidate.durationMs > 0L) {
            val diffSec = abs(targetDurationMs - candidate.durationMs) / 1000.0
            score += when {
                diffSec <= 2.0 -> 25.0
                diffSec <= 5.0 -> 20.0
                diffSec <= 10.0 -> 12.0
                diffSec <= 20.0 -> 4.0
                diffSec <= 45.0 -> -10.0
                else -> -30.0
            }
        }

        // Album bonus
        if (!targetAlbum.isNullOrBlank() && !candidate.album.isNullOrBlank()) {
            val albumSim = tokenOverlap(normalize(targetAlbum), normalize(candidate.album))
            score += albumSim * 8.0
        }

        // Prefer YT Music official songs over generic videos
        if (candidate.isOfficialSong) {
            score += 6.0
        }

        // Penalize unwanted variants (remix, cover, karaoke, slowed, sped up, live, instrumental)
        // unless the Spotify target title itself requests that variant!
        for (tag in VARIANT_TAGS) {
            val candHas = normCandTitle.contains(tag)
            val targetHas = normTargetTitle.contains(tag)
            if (candHas && !targetHas) {
                score -= 22.0
            }
        }

        return score
    }

    internal fun normalize(text: String): String = text
        .lowercase()
        .replace(BRACKET_NOISE_REGEX, " ")
        .replace(FEAT_REGEX, " ")
        .replace(NON_ALNUM_REGEX, " ")
        .replace(MULTI_SPACE_REGEX, " ")
        .trim()

    private fun splitArtists(artist: String?): List<String> {
        if (artist.isNullOrBlank()) return emptyList()
        return artist.split(",", "&", "feat.", "ft.", "x")
            .map { normalize(it) }
            .filter { it.length >= 2 }
    }

    private fun tokenOverlap(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val setA = a.split(' ').filter { it.isNotBlank() }.toSet()
        val setB = b.split(' ').filter { it.isNotBlank() }.toSet()
        if (setA.isEmpty() || setB.isEmpty()) return 0.0
        val intersection = setA.intersect(setB).size.toDouble()
        val union = setA.union(setB).size.toDouble()
        return intersection / union
    }

    private const val MIN_ACCEPTABLE_SCORE = 5.0

    private val BRACKET_NOISE_REGEX = Regex(
        """[\(\[]\s*(?:official\s*(?:audio|video|music\s*video|lyric\s*video)|lyrics?|hd|4k|remastered(?:\s*\d{4})?|audio|explicit)\s*[\)\]]""",
        RegexOption.IGNORE_CASE,
    )
    private val FEAT_REGEX = Regex("""\b(?:feat\.?|ft\.?|featuring)\b""", RegexOption.IGNORE_CASE)
    private val NON_ALNUM_REGEX = Regex("""[^\p{L}\p{N}\s]""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    private val VARIANT_TAGS = listOf(
        "remix",
        "cover",
        "karaoke",
        "instrumental",
        "slowed",
        "sped up",
        "nightcore",
        "8d audio",
        "bass boosted",
        "live",
        "acoustic",
    )
}
