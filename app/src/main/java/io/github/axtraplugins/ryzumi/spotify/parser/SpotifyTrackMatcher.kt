package io.github.axtraplugins.ryzumi.spotify.parser

import java.text.Normalizer
import kotlin.math.abs

/**
 * Scores YouTube Music search candidates against a Spotify track to find the most accurate
 * full-length audio match while strictly rejecting different songs.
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

    data class ScoredCandidate(
        val candidate: Candidate,
        val score: Double,
    )

    fun selectBestMatch(
        targetTitle: String,
        targetArtist: String?,
        targetAlbum: String?,
        targetDurationMs: Long,
        candidates: List<Candidate>,
    ): Candidate? = selectBestMatchWithScore(
        targetTitle = targetTitle,
        targetArtist = targetArtist,
        targetAlbum = targetAlbum,
        targetDurationMs = targetDurationMs,
        candidates = candidates,
    )?.candidate

    fun selectBestMatchWithScore(
        targetTitle: String,
        targetArtist: String?,
        targetAlbum: String?,
        targetDurationMs: Long,
        candidates: List<Candidate>,
    ): ScoredCandidate? = selectTopMatchesWithScore(
        targetTitle = targetTitle,
        targetArtist = targetArtist,
        targetAlbum = targetAlbum,
        targetDurationMs = targetDurationMs,
        candidates = candidates,
        maxResults = 1,
    ).firstOrNull()

    fun selectTopMatchesWithScore(
        targetTitle: String,
        targetArtist: String?,
        targetAlbum: String?,
        targetDurationMs: Long,
        candidates: List<Candidate>,
        maxResults: Int = 3,
    ): List<ScoredCandidate> {
        if (candidates.isEmpty() || maxResults <= 0) return emptyList()
        return candidates
            .mapIndexedNotNull { index, candidate ->
                val s = scoreIfAcceptable(
                    targetTitle = targetTitle,
                    targetArtist = targetArtist,
                    targetAlbum = targetAlbum,
                    targetDurationMs = targetDurationMs,
                    candidate = candidate,
                    rankIndex = index,
                )
                if (s != null && s >= MIN_ACCEPTABLE_SCORE) ScoredCandidate(candidate, s) else null
            }
            .sortedByDescending { it.score }
            .distinctBy { it.candidate.videoId }
            .take(maxResults)
    }

    internal fun score(
        targetTitle: String,
        targetArtist: String?,
        targetAlbum: String?,
        targetDurationMs: Long,
        candidate: Candidate,
    ): Double = scoreIfAcceptable(
        targetTitle = targetTitle,
        targetArtist = targetArtist,
        targetAlbum = targetAlbum,
        targetDurationMs = targetDurationMs,
        candidate = candidate,
        rankIndex = 0,
    ) ?: Double.NEGATIVE_INFINITY

    private fun scoreIfAcceptable(
        targetTitle: String,
        targetArtist: String?,
        targetAlbum: String?,
        targetDurationMs: Long,
        candidate: Candidate,
        rankIndex: Int,
    ): Double? {
        val normTargetTitle = normalizeTitle(targetTitle)
        if (normTargetTitle.isEmpty()) return null

        val normTargetArtists = splitArtists(targetArtist)
        val rawNormCandTitle = normalizeTitle(candidate.title)
        if (rawNormCandTitle.isEmpty()) return null

        val candidateTitleVariants = buildCandidateTitleVariants(
            rawTitle = candidate.title,
            normCandTitle = rawNormCandTitle,
            normTargetArtists = normTargetArtists,
        )
        var bestVariant = rawNormCandTitle
        var titleSim = computeTitleSimilarity(normTargetTitle, rawNormCandTitle)
        for (variant in candidateTitleVariants) {
            if (variant == rawNormCandTitle || variant.isEmpty()) continue
            val sim = computeTitleSimilarity(normTargetTitle, variant)
            if (sim.combined > titleSim.combined) {
                titleSim = sim
                bestVariant = variant
            }
        }
        val effectiveCandTitle = bestVariant

        // Hard title gate: reject candidates whose title does not genuinely match the target.
        if (!passesTitleGate(normTargetTitle, effectiveCandTitle, titleSim)) {
            return null
        }

        var score = 0.0
        score += titleSim.combined * 45.0
        if (normTargetTitle == effectiveCandTitle) score += 12.0

        // Small tiebreaker honoring YT Music's own search relevance ranking (important when
        // Spotify & YT Music use different artist aliases like "7!!" vs "seven oops").
        score += (4.0 - rankIndex * 0.6).coerceAtLeast(0.0)

        // Artist similarity
        val normCandArtist = normalizeArtist(candidate.artist.orEmpty())
        val normCandFullTitle = normalize(candidate.title)
        val normCandCombined = "$normCandArtist $normCandFullTitle".trim()
        var artistMatchRatio = 0.0
        if (normTargetArtists.isNotEmpty()) {
            val matchedArtists = normTargetArtists.count { a ->
                a.isNotBlank() && (
                    artistMatches(normCandArtist, a) ||
                        artistMatches(normCandCombined, a)
                    )
            }
            artistMatchRatio = matchedArtists.toDouble() / normTargetArtists.size
            if (matchedArtists > 0) {
                score += artistMatchRatio * 30.0
            } else if (normCandArtist.isNotEmpty()) {
                // Candidate explicitly has a different artist -> strong penalty
                score -= 32.0
            }
        }

        // Duration proximity (very strong signal to avoid previews, live versions, sped-up edits)
        var durationDiffSec: Double? = null
        if (targetDurationMs > 0L && candidate.durationMs > 0L) {
            val diffSec = abs(targetDurationMs - candidate.durationMs) / 1000.0
            durationDiffSec = diffSec
            score += when {
                targetDurationMs >= 60_000L && candidate.durationMs < 35_000L -> -40.0
                diffSec <= 2.0 -> 26.0 - diffSec
                diffSec <= 5.0 -> 22.0 - (diffSec - 2.0) * 0.8
                diffSec <= 10.0 -> 12.0
                diffSec <= 20.0 -> 4.0
                diffSec <= 45.0 -> -12.0
                diffSec <= 90.0 -> -25.0
                else -> -38.0
            }
        }

        // If target artist was specified, candidate has a different artist, AND title isn't an
        // exact match with very close duration, reject to prevent playing a same-titled song by
        // another artist.
        if (normTargetArtists.isNotEmpty() && normCandArtist.isNotEmpty() && artistMatchRatio == 0.0) {
            val exactAndCloseDuration = normTargetTitle == effectiveCandTitle &&
                durationDiffSec != null && durationDiffSec <= 5.0
            if (!exactAndCloseDuration) {
                return null
            }
        }

        // Album bonus
        if (!targetAlbum.isNullOrBlank() && !candidate.album.isNullOrBlank()) {
            val albumSim = tokenOverlap(normalize(targetAlbum), normalize(candidate.album))
            score += albumSim * 8.0
        }

        // Prefer YT Music official songs (ATV) over generic videos
        if (candidate.isOfficialSong) {
            score += 6.0
        }

        // Penalize unwanted variants (remix, cover, karaoke, slowed, sped up, live, instrumental)
        // unless the Spotify target title itself requests that variant!
        val rawTargetLower = normalize(targetTitle)
        val rawCandLower = normalize(candidate.title)
        for (tag in VARIANT_TAGS) {
            val candHas = containsVariantTag(rawCandLower, tag)
            val targetHas = containsVariantTag(rawTargetLower, tag)
            if (candHas && !targetHas) {
                score -= 25.0
            } else if (targetHas && !candHas) {
                score -= 12.0
            }
        }

        return score
    }

    private data class TitleSimilarity(
        val jaccard: Double,
        val recall: Double,
        val precision: Double,
        val combined: Double,
        val cjkMatch: Boolean = false,
    )

    private fun computeTitleSimilarity(normTarget: String, normCand: String): TitleSimilarity {
        if (normTarget == normCand) {
            return TitleSimilarity(1.0, 1.0, 1.0, 1.0)
        }
        val setA = normTarget.split(' ').filter { it.isNotBlank() }.toSet()
        val setB = normCand.split(' ').filter { it.isNotBlank() }.toSet()
        if (setA.isEmpty() || setB.isEmpty()) {
            return TitleSimilarity(0.0, 0.0, 0.0, 0.0)
        }

        val intersection = setA.intersect(setB).size.toDouble()
        val union = setA.union(setB).size.toDouble()
        val jaccard = intersection / union
        val recall = intersection / setA.size.toDouble()
        val precision = intersection / setB.size.toDouble()
        val f1 = if (recall + precision > 0.0) 2.0 * recall * precision / (recall + precision) else 0.0

        // Handle CJK / non-space-delimited scripts (e.g. Japanese/Chinese titles)
        if (containsCjk(normTarget) && setA.size <= 2) {
            val compactA = normTarget.replace(" ", "")
            val compactB = normCand.replace(" ", "")
            val dice = bigramDice(compactA, compactB)
            val contained = compactA.length >= 2 && compactB.contains(compactA) &&
                compactB.length <= compactA.length * 2
            if (contained || dice >= 0.72) {
                val sim = maxOf(jaccard, dice, if (contained) 0.85 else 0.0)
                return TitleSimilarity(
                    jaccard = maxOf(jaccard, dice),
                    recall = if (contained) 1.0 else maxOf(recall, dice),
                    precision = maxOf(precision, dice),
                    combined = sim,
                    cjkMatch = true,
                )
            }
        }

        val combined = (jaccard * 0.65) + (f1 * 0.35)
        return TitleSimilarity(jaccard, recall, precision, combined)
    }

    private fun passesTitleGate(
        normTarget: String,
        normCand: String,
        sim: TitleSimilarity,
    ): Boolean {
        if (normTarget == normCand || sim.cjkMatch) return true
        val targetTokens = normTarget.split(' ').filter { it.isNotBlank() }
        val candTokens = normCand.split(' ').filter { it.isNotBlank() }
        if (targetTokens.isEmpty() || candTokens.isEmpty()) return false

        // Single-word titles (e.g. "Hello", "One", "Stay") are very prone to false matches like
        // "Hello World" or "Stay With Me" -> require exact normalized title match.
        if (targetTokens.size == 1) {
            return normTarget == normCand
        }
        // Two-word titles (e.g. "Bad Guy", "Cruel Summer") -> require all target tokens to be
        // present and minimal extra noise tokens.
        if (targetTokens.size == 2) {
            return sim.recall >= 1.0 && sim.jaccard >= 0.65
        }
        // 3+ word titles -> require strong overlap on both recall and Jaccard.
        return sim.recall >= 0.65 && sim.jaccard >= 0.50
    }

    private fun buildCandidateTitleVariants(
        rawTitle: String,
        normCandTitle: String,
        normTargetArtists: List<String>,
    ): List<String> = buildList {
        add(normCandTitle)
        val stripped = stripArtistsFromTitle(normCandTitle, normTargetArtists)
        if (stripped.isNotEmpty() && stripped != normCandTitle) add(stripped)

        // YouTube Music frequently formats non-Latin songs as "<Original> - <English/Romaji>"
        // (e.g. "オレンジ - Orange", "愛の言葉 - Ai no kotoba"), and YouTube web results format
        // songs as "<Artist> - <Title>" or "<Title> - <Artist> LYRIC OFFICIAL".
        val dashParts = DUAL_SCRIPT_SPLIT_REGEX.split(rawTitle).map { it.trim() }.filter { it.isNotEmpty() }
        if (dashParts.size == 2) {
            val left = normalizeTitle(dashParts[0])
            val right = normalizeTitle(dashParts[1])
            val leftNonLatin = containsNonLatin(left)
            val rightNonLatin = containsNonLatin(right)
            if (leftNonLatin != rightNonLatin) {
                if (left.isNotEmpty()) add(left)
                if (right.isNotEmpty()) add(right)
            }
            if (normTargetArtists.isNotEmpty()) {
                val leftArtist = normalizeArtist(left)
                val rightArtist = normalizeArtist(right)
                val leftMatchesArtist = normTargetArtists.any { a -> a.isNotBlank() && artistMatches(leftArtist, a) }
                val rightMatchesArtist = normTargetArtists.any { a -> a.isNotBlank() && artistMatches(rightArtist, a) }
                if (leftMatchesArtist && right.isNotEmpty()) add(right)
                if (rightMatchesArtist && left.isNotEmpty()) add(left)
            }
        }
    }.distinct()

    private fun stripArtistsFromTitle(normCandTitle: String, normTargetArtists: List<String>): String {
        var result = normCandTitle
        for (artist in normTargetArtists) {
            if (artist.length < 2) continue
            if (result.startsWith("$artist ")) {
                result = result.removePrefix("$artist ").trim()
            } else if (result.endsWith(" $artist")) {
                result = result.removeSuffix(" $artist").trim()
            }
        }
        return result
    }

    internal fun normalizeTitle(text: String): String = text
        .let(::stripDiacritics)
        .lowercase()
        .replace(BRACKET_FEAT_REGEX, " ")
        .replace(BRACKET_NOISE_REGEX, " ")
        .replace(DASH_NOISE_SUFFIX_REGEX, " ")
        .replace(TRAILING_FEAT_REGEX, " ")
        .replace(TRAILING_UNBRACKETED_NOISE_REGEX, " ")
        .replace(APOSTROPHE_REGEX, "")
        .replace(NON_ALNUM_REGEX, " ")
        .replace(MULTI_SPACE_REGEX, " ")
        .trim()

    internal fun normalize(text: String): String = text
        .let(::stripDiacritics)
        .lowercase()
        .replace(BRACKET_NOISE_REGEX, " ")
        .replace(FEAT_REGEX, " ")
        .replace(APOSTROPHE_REGEX, "")
        .replace(NON_ALNUM_REGEX, " ")
        .replace(MULTI_SPACE_REGEX, " ")
        .trim()

    private fun normalizeArtist(text: String): String = text
        .let(::stripDiacritics)
        .lowercase()
        .replace(TOPIC_SUFFIX_REGEX, " ")
        .replace(VEVO_SUFFIX_REGEX, "")
        .replace(APOSTROPHE_REGEX, "")
        .replace(NON_ALNUM_REGEX, " ")
        .replace(MULTI_SPACE_REGEX, " ")
        .trim()

    internal fun splitArtists(artist: String?): List<String> {
        if (artist.isNullOrBlank()) return emptyList()
        val parts = ARTIST_SPLIT_REGEX.split(artist)
            .map { normalizeArtist(it) }
            .filter { it.isNotEmpty() }
            .distinct()
        val multiChar = parts.filter { it.length >= 2 }
        return if (multiChar.isNotEmpty()) multiChar else parts
    }

    private fun artistMatches(haystack: String, targetArtist: String): Boolean {
        if (haystack.isEmpty() || targetArtist.isEmpty()) return false
        if (haystack == targetArtist) return true
        if (containsWholePhrase(haystack, targetArtist)) return true
        // Handle concatenated channel names like "adelevevo" -> "adele" or "brunomars"
        val compactHaystack = haystack.replace(" ", "")
        val compactTarget = targetArtist.replace(" ", "")
        if (compactTarget.length >= 4 && compactHaystack == compactTarget) return true
        return false
    }

    private fun containsWholePhrase(text: String, phrase: String): Boolean {
        if (text.isEmpty() || phrase.isEmpty()) return false
        if (text == phrase) return true
        val paddedText = " $text "
        val paddedPhrase = " $phrase "
        return paddedText.contains(paddedPhrase)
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

    private fun stripDiacritics(text: String): String {
        val decomposed = Normalizer.normalize(text, Normalizer.Form.NFD)
        return DIACRITICS_REGEX.replace(decomposed, "")
    }

    private fun containsVariantTag(text: String, tag: String): Boolean {
        if (text.isEmpty() || tag.isEmpty()) return false
        return if (containsNonLatin(tag)) {
            text.contains(tag)
        } else {
            containsWholePhrase(text, tag)
        }
    }

    private fun containsNonLatin(text: String): Boolean = text.any { ch ->
        Character.isLetter(ch) && Character.UnicodeBlock.of(ch) !in LATIN_BLOCKS
    }

    private fun containsCjk(text: String): Boolean = text.any { ch ->
        val block = Character.UnicodeBlock.of(ch)
        block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            block == Character.UnicodeBlock.HIRAGANA ||
            block == Character.UnicodeBlock.KATAKANA ||
            block == Character.UnicodeBlock.HANGUL_SYLLABLES
    }

    private fun bigramDice(a: String, b: String): Double {
        if (a.length < 2 || b.length < 2) return if (a == b) 1.0 else 0.0
        val bigramsA = (0 until a.length - 1).map { a.substring(it, it + 2) }.toSet()
        val bigramsB = (0 until b.length - 1).map { b.substring(it, it + 2) }.toSet()
        val intersection = bigramsA.intersect(bigramsB).size
        return (2.0 * intersection) / (bigramsA.size + bigramsB.size)
    }

    const val HIGH_CONFIDENCE_SCORE = 78.0
    private const val MIN_ACCEPTABLE_SCORE = 35.0

    private val DIACRITICS_REGEX = Regex("""\p{Mn}+""")
    private val APOSTROPHE_REGEX = Regex("""['’`´]""")
    private val ARTIST_SPLIT_REGEX = Regex(
        """\s*(?:,|&|;|\bfeat\.?\b|\bft\.?\b|\bfeaturing\b|\bwith\b|\bx\b|×)\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val BRACKET_FEAT_REGEX = Regex(
        """[\(\[]\s*(?:feat\.?|ft\.?|featuring|with)\b[^\)\]]*[\)\]]""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_FEAT_REGEX = Regex(
        """\s+(?:feat\.?|ft\.?|featuring)\b.*$""",
        RegexOption.IGNORE_CASE,
    )
    private val BRACKET_NOISE_REGEX = Regex(
        """[\(\[]\s*(?:official\s*(?:audio|video|music\s*video|lyric\s*video|lyrics?|visualizer)?|lyric\s*video|lyrics?|hd|4k|(?:\d{4}\s*)?remaster(?:ed)?(?:\s*\d{4})?|audio|video|mv|m/v|official|explicit|clean|radio\s*edit|single\s*version|album\s*version|bonus\s*track|mono|stereo|visualizer|from\s+["“].*?["”]|from\s+[^\)\]]+|ost\b[^\)\]]*|original\s+(?:motion\s+picture\s+)?soundtrack[^\)\]]*)\s*[\)\]]""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_UNBRACKETED_NOISE_REGEX = Regex(
        """(?:\s+|[-–—|]\s*)(?:official\s*(?:music\s*video|lyric\s*video|lyrics?|audio|video)|lyric\s*official|lyrics?\s*video|lyric\s*video|lyrics|m/v|mv)\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val DASH_NOISE_SUFFIX_REGEX = Regex(
        """\s+[-–—]\s+(?:(?:\d{4}\s*)?remaster(?:ed)?(?:\s*\d{4})?|radio\s*edit|single\s*version|album\s*version|bonus\s*track|explicit|clean|mono|stereo|official\s*(?:audio|video|music\s*video|lyric\s*video)|from\s+["“].*$|original\s+motion\s+picture\s+soundtrack.*)$""",
        RegexOption.IGNORE_CASE,
    )
    private val TOPIC_SUFFIX_REGEX = Regex("""\s*[-–—]\s*topic\b""", RegexOption.IGNORE_CASE)
    private val VEVO_SUFFIX_REGEX = Regex("""vevo\b""", RegexOption.IGNORE_CASE)
    private val FEAT_REGEX = Regex("""\b(?:feat\.?|ft\.?|featuring)\b""", RegexOption.IGNORE_CASE)
    private val NON_ALNUM_REGEX = Regex("""[^\p{L}\p{N}\s]""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")
    private val DUAL_SCRIPT_SPLIT_REGEX = Regex("""\s+[-–—/|]\s+""")
    private val LATIN_BLOCKS = setOf(
        Character.UnicodeBlock.BASIC_LATIN,
        Character.UnicodeBlock.LATIN_1_SUPPLEMENT,
        Character.UnicodeBlock.LATIN_EXTENDED_A,
        Character.UnicodeBlock.LATIN_EXTENDED_B,
        Character.UnicodeBlock.LATIN_EXTENDED_ADDITIONAL,
    )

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
        "orchestra",
        "piano",
        "オーケストラ",
        "ピアノ",
        "オルゴール",
        "歌ってみた",
        "カラオケ",
    )
}
