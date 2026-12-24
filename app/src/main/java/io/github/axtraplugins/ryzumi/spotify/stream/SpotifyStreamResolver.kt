package io.github.axtraplugins.ryzumi.spotify.stream

import frb.axtra.network.NetStream
import frb.axtra.network.NetTrack
import frb.axtra.network.NetUnavailable
import frb.axtra.network.NetVideo
import io.github.axtraplugins.ryzumi.spotify.config.AudioQuality
import io.github.axtraplugins.ryzumi.spotify.config.SpotifyConfig
import io.github.axtraplugins.ryzumi.spotify.config.StreamClientPreference
import io.github.axtraplugins.ryzumi.spotify.parser.SpotifyTrackMatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves playable, plain-HTTP range-readable audio streams (`NetStream`) and music videos
 * (`NetVideo`) for Spotify tracks by matching them to YouTube Music InnerTube and verifying
 * direct HTTP range access (mirroring `Axtra-YT_Music`'s multi-client fallback strategy).
 */
class SpotifyStreamResolver(
    private val innerTube: InnerTubeBridgeClient,
    private val config: SpotifyConfig,
    private val invidious: InvidiousFallbackClient = InvidiousFallbackClient(),
) {
    private data class CachedStream(
        val stream: NetStream,
        val expiresAtMs: Long,
    )

    internal data class AudioFormatCandidate(
        val itag: Int,
        val url: String,
        val mimeType: String,
        val bitrate: Int,
        val contentLength: Long,
        val approxDurationMs: Long?,
        val isDrc: Boolean = false,
    )

    internal data class VideoFormatCandidate(
        val itag: Int,
        val url: String,
        val mimeType: String,
        val fullMimeType: String,
        val height: Int,
        val bitrate: Int,
        val contentLength: Long,
    )

    private data class CachedVideo(
        val video: NetVideo,
        val expiresAtMs: Long,
    )

    private data class CachedOmv(
        val ref: InnerTubeBridgeClient.OfficialVideoRef?,
    )

    private val trackToVideoIdCache = ConcurrentHashMap<String, String>()
    private val omvCache = ConcurrentHashMap<String, CachedOmv>()
    private val streamCache = ConcurrentHashMap<String, CachedStream>()
    private val videoCache = ConcurrentHashMap<String, CachedVideo>()
    private val failedClientsUntil = ConcurrentHashMap<String, Long>()

    @Volatile
    private var lastSuccessfulClientKey: String? = null

    fun clearCache() {
        trackToVideoIdCache.clear()
        omvCache.clear()
        streamCache.clear()
        videoCache.clear()
        failedClientsUntil.clear()
        lastSuccessfulClientKey = null
        innerTube.clearSession()
        invidious.clearCache()
    }

    @Throws(IOException::class)
    fun resolveAudio(
        trackId: String,
        track: NetTrack,
        isrc: String? = null,
        previewUrl: String? = null,
    ): NetStream {
        val quality = config.audioQuality
        val cachePolicy = currentCachePolicy()
        val cacheKey = "$trackId:${quality.name}:${cachePolicy.name}"
        getCached(cacheKey)?.let { return it }

        var lastError: IOException? = null
        val cachedVideoId = trackToVideoIdCache[trackId]
        if (cachedVideoId != null) {
            try {
                val stream = resolveAudioForVideoId(cachedVideoId, quality, cachePolicy)
                putCached(cacheKey, stream, stream.expiresInSec)
                return stream
            } catch (e: IOException) {
                lastError = e
                trackToVideoIdCache.remove(trackId, cachedVideoId)
            }
        }

        val candidateVideoIds = findMatchingVideoIds(trackId, track, isrc)
            .filter { it != cachedVideoId }
        for (videoId in candidateVideoIds) {
            try {
                val stream = resolveAudioForVideoId(videoId, quality, cachePolicy)
                cacheMatchedVideoId(trackId, videoId)
                putCached(cacheKey, stream, stream.expiresInSec)
                return stream
            } catch (e: IOException) {
                lastError = e
            }
        }

        if (config.allowPreviewFallback && !previewUrl.isNullOrBlank()) {
            return buildPreviewStream(previewUrl, cachePolicy)
        }
        if (lastError != null) {
            throw lastError
        }
        throw NetUnavailable(
            NetUnavailable.Reason.OTHER,
            "No matching playable stream found for Spotify track '${track.title}' ($trackId)",
        )
    }

    fun resolveVideo(
        trackId: String,
        track: NetTrack,
        maxHeight: Int,
    ): NetVideo? {
        val cap = if (maxHeight > 0) maxHeight else 720
        val cacheKey = "$trackId:$cap:${currentCachePolicy().name}"
        getCachedVideo(cacheKey)?.let { return it }

        val omv = resolveOfficialVideoRef(trackId, track) ?: return null
        innerTube.ensureVisitorData()

        val startedAt = System.currentTimeMillis()
        val orderedClients = buildClientOrder(config.streamClient)

        for (profile in orderedClients) {
            if (System.currentTimeMillis() - startedAt > MAX_VIDEO_RESOLVE_BUDGET_MS) break
            val response = try {
                innerTube.player(videoId = omv.videoId, profile = profile)
            } catch (e: IOException) {
                if (e.message?.contains("HTTP 400") == true) {
                    innerTube.resetVisitorData()
                    innerTube.ensureVisitorData()
                }
                continue
            }

            val status = response.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
            if (status != "OK") continue

            val details = response.optJSONObject("videoDetails")
            val title = details?.optString("title")?.takeIf { it.isNotBlank() } ?: omv.title
            val durationMs = details?.optString("lengthSeconds")
                ?.toLongOrNull()
                ?.takeIf { it > 0 }
                ?.times(1000L)
                ?: omv.durationMs.takeIf { it > 0L }
                ?: track.durationMs

            val streamingData = response.optJSONObject("streamingData") ?: continue
            val apiExpireSec = streamingData.optString("expiresInSeconds").toLongOrNull()
                ?: streamingData.optLong("expiresInSeconds", -1L).takeIf { it > 0 }

            val candidates = extractVideoCandidates(streamingData, cap)
            for (candidate in candidates.take(MAX_FORMATS_TO_PROBE)) {
                if (System.currentTimeMillis() - startedAt > MAX_VIDEO_RESOLVE_BUDGET_MS) break
                val acceptedHeaders = probeHeaders(candidate.url, candidate.contentLength, profile) ?: continue
                val expiresInSec = resolveExpireSeconds(apiExpireSec, candidate.url)
                val stream = NetStream(
                    uri = candidate.url,
                    mimeType = candidate.mimeType,
                    bitrate = candidate.bitrate,
                    contentLength = candidate.contentLength,
                    expiresInSec = expiresInSec,
                    headers = acceptedHeaders,
                    format = NetStream.Format.FILE,
                    cache = currentCachePolicy(),
                )
                val netVideo = NetVideo(
                    stream = stream,
                    title = title,
                    durationMs = durationMs,
                    thumbnail = omv.thumbnail ?: track.thumbnail,
                    height = candidate.height,
                )
                lastSuccessfulClientKey = profile.key
                putCachedVideo(cacheKey, netVideo, expiresInSec)
                return netVideo
            }

            // Fallback to HLS manifest when direct adaptive video formats are rejected
            val hlsUrl = streamingData.optString("hlsManifestUrl").takeIf { it.startsWith("https://") }
            if (hlsUrl != null && System.currentTimeMillis() - startedAt <= MAX_VIDEO_RESOLVE_BUDGET_MS) {
                val hlsHeaders: Map<String, String>? = when {
                    innerTube.probeHlsManifest(hlsUrl) -> emptyMap()
                    else -> {
                        val uaHeaders = mapOf("User-Agent" to profile.userAgent)
                        if (innerTube.probeHlsManifest(hlsUrl, uaHeaders)) uaHeaders else null
                    }
                }
                if (hlsHeaders != null) {
                    val expiresInSec = resolveExpireSeconds(apiExpireSec, hlsUrl)
                    val stream = NetStream(
                        uri = hlsUrl,
                        mimeType = "application/vnd.apple.mpegurl",
                        bitrate = 0,
                        contentLength = -1L,
                        expiresInSec = expiresInSec,
                        headers = hlsHeaders,
                        format = NetStream.Format.HLS,
                        cache = currentCachePolicy(),
                    )
                    val netVideo = NetVideo(
                        stream = stream,
                        title = title,
                        durationMs = durationMs,
                        thumbnail = omv.thumbnail ?: track.thumbnail,
                        height = cap,
                    )
                    lastSuccessfulClientKey = profile.key
                    putCachedVideo(cacheKey, netVideo, expiresInSec)
                    return netVideo
                }
            }
        }
        return null
    }

    private fun findMatchingVideoId(trackId: String, track: NetTrack, isrc: String?): String? =
        trackToVideoIdCache[trackId] ?: findMatchingVideoIds(trackId, track, isrc).firstOrNull()

    private fun findMatchingVideoIds(trackId: String, track: NetTrack, isrc: String?): List<String> {
        val rawTitle = track.title.trim()
        val cleanedTitle = SpotifyTrackMatcher.normalizeTitle(rawTitle).ifBlank { rawTitle }
        val fullArtist = track.artist?.trim()?.takeIf { it.isNotBlank() }
        val primaryArtist = fullArtist
            ?.substringBefore(',')
            ?.substringBefore('&')
            ?.trim()
            ?.takeIf { it.isNotBlank() }

        val titleQueries = buildList {
            if (primaryArtist != null) add("$rawTitle $primaryArtist") else add(rawTitle)
            if (cleanedTitle.lowercase() != rawTitle.lowercase()) {
                if (primaryArtist != null) add("$cleanedTitle $primaryArtist") else add(cleanedTitle)
            }
            if (fullArtist != null && fullArtist != primaryArtist) {
                add("$rawTitle $fullArtist")
            }
        }.distinct()

        val scoredByVideoId = LinkedHashMap<String, SpotifyTrackMatcher.ScoredCandidate>()
        fun recordMatches(matches: List<SpotifyTrackMatcher.ScoredCandidate>) {
            for (m in matches) {
                val existing = scoredByVideoId[m.candidate.videoId]
                if (existing == null || m.score > existing.score) {
                    scoredByVideoId[m.candidate.videoId] = m
                }
            }
        }

        for (query in titleQueries) {
            val songCandidates = runCatching {
                innerTube.searchCandidates(query, videosOnly = false)
            }.getOrDefault(emptyList())
            val topMatches = SpotifyTrackMatcher.selectTopMatchesWithScore(
                targetTitle = track.title,
                targetArtist = track.artist,
                targetAlbum = track.album,
                targetDurationMs = track.durationMs,
                candidates = songCandidates,
                maxResults = MAX_CANDIDATE_VIDEO_IDS,
            )
            recordMatches(topMatches)
            val bestScore = scoredByVideoId.values.maxOfOrNull { it.score } ?: 0.0
            if (bestScore >= SpotifyTrackMatcher.HIGH_CONFIDENCE_SCORE) {
                break
            }
        }

        val currentBestScore = scoredByVideoId.values.maxOfOrNull { it.score } ?: 0.0
        if (currentBestScore < 60.0) {
            val fallbackQuery = listOfNotNull(cleanedTitle, primaryArtist).joinToString(" ").trim()
            val videoCandidates = runCatching {
                innerTube.searchCandidates(fallbackQuery, videosOnly = true)
            }.getOrDefault(emptyList())
            val topVideoMatches = SpotifyTrackMatcher.selectTopMatchesWithScore(
                targetTitle = track.title,
                targetArtist = track.artist,
                targetAlbum = track.album,
                targetDurationMs = track.durationMs,
                candidates = videoCandidates,
                maxResults = MAX_CANDIDATE_VIDEO_IDS,
            )
            recordMatches(topVideoMatches)
        }

        val orderedIds = scoredByVideoId.values
            .sortedByDescending { it.score }
            .map { it.candidate.videoId }
            .toMutableList()

        if (orderedIds.isEmpty() && !isrc.isNullOrBlank()) {
            val isrcCandidates = runCatching {
                innerTube.searchCandidates(isrc.trim(), videosOnly = false)
            }.getOrDefault(emptyList())
            val topIsrcMatches = SpotifyTrackMatcher.selectTopMatchesWithScore(
                targetTitle = track.title,
                targetArtist = track.artist,
                targetAlbum = track.album,
                targetDurationMs = track.durationMs,
                candidates = isrcCandidates,
                maxResults = MAX_CANDIDATE_VIDEO_IDS,
            )
            if (topIsrcMatches.isNotEmpty()) {
                topIsrcMatches.forEach { orderedIds += it.candidate.videoId }
            } else if (track.durationMs > 0L) {
                val durationMatch = isrcCandidates.firstOrNull { cand ->
                    cand.durationMs > 0L && kotlin.math.abs(cand.durationMs - track.durationMs) <= 15_000L
                }
                if (durationMatch != null) {
                    orderedIds += durationMatch.videoId
                }
            }
        }

        return orderedIds.distinct().take(MAX_CANDIDATE_VIDEO_IDS)
    }

    private fun cacheMatchedVideoId(trackId: String, videoId: String) {
        if (trackToVideoIdCache.size >= MAX_MATCH_CACHE_ENTRIES) trackToVideoIdCache.clear()
        trackToVideoIdCache[trackId] = videoId
    }

    private fun resolveOfficialVideoRef(
        trackId: String,
        track: NetTrack,
    ): InnerTubeBridgeClient.OfficialVideoRef? {
        omvCache[trackId]?.let { return it.ref }

        // 1. Best & most accurate: ask YT Music's `next` endpoint for the official OMV counterpart
        //    linked to the matched song videoId (exact same mechanism as Axtra-YT_Music).
        val matchedSongVideoId = findMatchingVideoId(trackId, track, isrc = null)
        var resolved: InnerTubeBridgeClient.OfficialVideoRef? = null
        if (matchedSongVideoId != null) {
            resolved = runCatching {
                val nextResp = innerTube.next(matchedSongVideoId)
                innerTube.parseOfficialMusicVideoFromNext(nextResp, matchedSongVideoId)
            }.getOrNull()
        }

        // 2. Strict fallback: search YT Music Videos requiring `MUSIC_VIDEO_TYPE_OMV` + exact title & artist
        if (resolved == null) {
            resolved = innerTube.searchOfficialMusicVideo(
                expectedTitle = track.title,
                expectedArtist = track.artist,
            )
        }

        if (omvCache.size >= MAX_MATCH_CACHE_ENTRIES) omvCache.clear()
        omvCache[trackId] = CachedOmv(resolved)
        return resolved
    }

    private fun getCachedVideo(key: String): NetVideo? {
        val entry = videoCache[key] ?: return null
        val remainingSec = (entry.expiresAtMs - System.currentTimeMillis()) / 1000L
        if (remainingSec <= EXPIRY_SAFETY_SEC) {
            videoCache.remove(key)
            return null
        }
        return entry.video.copy(stream = entry.video.stream.copy(expiresInSec = remainingSec))
    }

    private fun putCachedVideo(key: String, video: NetVideo, expiresInSec: Long) {
        if (videoCache.size >= MAX_CACHE_ENTRIES) {
            val now = System.currentTimeMillis()
            videoCache.entries.removeIf { it.value.expiresAtMs <= now + EXPIRY_SAFETY_SEC * 1000L }
            if (videoCache.size >= MAX_CACHE_ENTRIES) videoCache.clear()
        }
        videoCache[key] = CachedVideo(
            video = video,
            expiresAtMs = System.currentTimeMillis() + expiresInSec * 1000L,
        )
    }

    private data class ProbeResult(
        val headers: Map<String, String>?,
        val saw403: Boolean,
    )

    @Throws(IOException::class)
    private fun resolveAudioForVideoId(
        videoId: String,
        quality: AudioQuality,
        cachePolicy: NetStream.Cache,
    ): NetStream {
        val startedAt = System.currentTimeMillis()
        val innerTubeDeadlineMs = startedAt + (MAX_RESOLVE_BUDGET_MS - INVIDIOUS_RESERVE_MS)
        val errors = mutableListOf<String>()
        var inferredReason: NetUnavailable.Reason? = null

        val useVisionRotation = config.streamClient == StreamClientPreference.AUTO ||
            config.streamClient == StreamClientPreference.VISIONOS

        val visionKeys = setOf(
            InnerTubeBridgeClient.VISIONOS.key,
            InnerTubeBridgeClient.VISIONOS_1_02.key,
        )

        // Phase 1: Rustify VisionOS + Visitor ID rotation (for fexp=52227522 1MB CDN cuts & LOGIN_REQUIRED)
        if (useVisionRotation) {
            val baseVision = listOf(
                InnerTubeBridgeClient.VISIONOS,
                InnerTubeBridgeClient.VISIONOS_1_02,
            )
            val stickyVision = lastSuccessfulClientKey?.let { k -> baseVision.find { it.key == k } }
            val visionProfiles = buildList {
                stickyVision?.let(::add)
                addAll(baseVision)
            }.distinctBy { it.key }

            for (attempt in 1..MAX_VISITOR_ROTATIONS) {
                if (System.currentTimeMillis() > innerTubeDeadlineMs) {
                    if (inferredReason == null) inferredReason = NetUnavailable.Reason.BUSY
                    errors += "timeout budget reached during visionOS attempt $attempt"
                    break
                }

                innerTube.ensureVisitorData(visionProfiles.first(), forceRefresh = attempt > 1)
                var sawCdn403 = false
                var loginRequiredCount = 0

                for (profile in visionProfiles) {
                    if (System.currentTimeMillis() > innerTubeDeadlineMs) break

                    val response = try {
                        innerTube.player(videoId = videoId, profile = profile)
                    } catch (e: IOException) {
                        if (e.message?.contains("HTTP 400") == true) innerTube.resetVisitorData()
                        if (e.message?.contains("HTTP 429") == true || e.message?.contains("HTTP 503") == true) {
                            inferredReason = pickHigherPriorityReason(inferredReason, NetUnavailable.Reason.BUSY)
                        }
                        errors += "${profile.key}#${attempt}: ${e.message}"
                        continue
                    }

                    val playability = response.optJSONObject("playabilityStatus")
                    val status = playability?.optString("status").orEmpty()
                    if (status != "OK") {
                        if (status == "LOGIN_REQUIRED") loginRequiredCount++
                        val reason = playability?.optString("reason").orEmpty().ifBlank { status.ifBlank { "unplayable" } }
                        inferredReason = pickHigherPriorityReason(inferredReason, classifyPlayabilityFailure(status, reason))
                        errors += "${profile.key}#${attempt}: $reason"
                        continue
                    }

                    val expectedDurationMs = response.optJSONObject("videoDetails")
                        ?.optString("lengthSeconds")
                        ?.toLongOrNull()
                        ?.takeIf { it > 0 }
                        ?.times(1000L)

                    val streamingData = response.optJSONObject("streamingData")
                    if (streamingData == null) {
                        errors += "${profile.key}#${attempt}: missing streamingData"
                        continue
                    }

                    val apiExpireSec = streamingData.optString("expiresInSeconds").toLongOrNull()
                        ?: streamingData.optLong("expiresInSeconds", -1L).takeIf { it > 0 }
                    val loudnessLufs = extractLoudnessLufs(response)
                    val candidates = extractAudioCandidates(streamingData, expectedDurationMs, quality)

                    for (candidate in candidates.take(MAX_FORMATS_TO_PROBE)) {
                        if (System.currentTimeMillis() > innerTubeDeadlineMs) break
                        val probe = probeHeadersWithStatus(candidate.url, candidate.contentLength, profile)
                        if (probe.headers != null) {
                            val expiresInSec = resolveExpireSeconds(apiExpireSec, candidate.url)
                            lastSuccessfulClientKey = profile.key
                            return NetStream(
                                uri = candidate.url,
                                mimeType = candidate.mimeType,
                                bitrate = candidate.bitrate,
                                contentLength = candidate.contentLength,
                                expiresInSec = expiresInSec,
                                headers = probe.headers,
                                loudnessLufs = loudnessLufs,
                                format = NetStream.Format.FILE,
                                cache = cachePolicy,
                            )
                        }
                        if (probe.saw403) {
                            sawCdn403 = true
                        }
                    }

                    // HLS fallback
                    val hlsUrl = streamingData.optString("hlsManifestUrl").takeIf { it.startsWith("https://") }
                    if (hlsUrl != null && System.currentTimeMillis() <= innerTubeDeadlineMs) {
                        val hlsHeaders: Map<String, String>? = when {
                            innerTube.probeHlsManifest(hlsUrl) -> emptyMap()
                            else -> {
                                val uaHeaders = mapOf("User-Agent" to profile.userAgent)
                                if (innerTube.probeHlsManifest(hlsUrl, uaHeaders)) uaHeaders else null
                            }
                        }
                        if (hlsHeaders != null) {
                            val expiresInSec = resolveExpireSeconds(apiExpireSec, hlsUrl)
                            lastSuccessfulClientKey = profile.key
                            return NetStream(
                                uri = hlsUrl,
                                mimeType = "application/vnd.apple.mpegurl",
                                bitrate = 0,
                                contentLength = -1L,
                                expiresInSec = expiresInSec,
                                headers = hlsHeaders,
                                loudnessLufs = loudnessLufs,
                                format = NetStream.Format.HLS,
                                cache = cachePolicy,
                            )
                        }
                    }

                    val cutNote = if (sawCdn403) " (CDN 403)" else ""
                    errors += "${profile.key}#${attempt}: stream probe rejected$cutNote"
                }

                val allLoginRequired = loginRequiredCount == visionProfiles.size
                if ((sawCdn403 || allLoginRequired) && attempt < MAX_VISITOR_ROTATIONS) {
                    innerTube.resetVisitorData()
                } else {
                    break
                }
            }
        }

        // Phase 2: Secondary InnerTube clients
        val orderedClients = buildClientOrder(config.streamClient)
            .let { list -> if (useVisionRotation) list.filterNot { it.key in visionKeys } else list }
        val nonBlocked = orderedClients.filterNot { isTemporarilyBlocked(videoId, it.key) }
        val clientsToTry = nonBlocked.ifEmpty { orderedClients }

        if (clientsToTry.isNotEmpty() && System.currentTimeMillis() <= innerTubeDeadlineMs) {
            innerTube.ensureVisitorData(clientsToTry.first())
            var refreshedVisitorData = false

            for (profile in clientsToTry) {
                if (System.currentTimeMillis() > innerTubeDeadlineMs) {
                    if (inferredReason == null) inferredReason = NetUnavailable.Reason.BUSY
                    errors += "timeout budget reached before ${profile.key}"
                    break
                }

                var response = try {
                    innerTube.player(videoId = videoId, profile = profile)
                } catch (e: IOException) {
                    if (e.message?.contains("HTTP 400") == true) innerTube.resetVisitorData()
                    if (e.message?.contains("HTTP 429") == true || e.message?.contains("HTTP 503") == true) {
                        inferredReason = pickHigherPriorityReason(inferredReason, NetUnavailable.Reason.BUSY)
                    }
                    markClientFailed(videoId, profile.key)
                    errors += "${profile.key}: ${e.message}"
                    continue
                }

                var playability = response.optJSONObject("playabilityStatus")
                var status = playability?.optString("status").orEmpty()
                if (status == "LOGIN_REQUIRED" && !refreshedVisitorData) {
                    refreshedVisitorData = true
                    innerTube.resetVisitorData()
                    innerTube.ensureVisitorData(profile, forceRefresh = true)
                    val retried = runCatching { innerTube.player(videoId = videoId, profile = profile) }.getOrNull()
                    if (retried != null) {
                        response = retried
                        playability = response.optJSONObject("playabilityStatus")
                        status = playability?.optString("status").orEmpty()
                    }
                }
                if (status != "OK") {
                    val reason = playability?.optString("reason").orEmpty().ifBlank { status.ifBlank { "unplayable" } }
                    inferredReason = pickHigherPriorityReason(inferredReason, classifyPlayabilityFailure(status, reason))
                    markClientFailed(videoId, profile.key)
                    errors += "${profile.key}: $reason"
                    continue
                }

                val expectedDurationMs = response.optJSONObject("videoDetails")
                    ?.optString("lengthSeconds")
                    ?.toLongOrNull()
                    ?.takeIf { it > 0 }
                    ?.times(1000L)

                val streamingData = response.optJSONObject("streamingData")
                if (streamingData == null) {
                    markClientFailed(videoId, profile.key)
                    errors += "${profile.key}: missing streamingData"
                    continue
                }

                val apiExpireSec = streamingData.optString("expiresInSeconds").toLongOrNull()
                    ?: streamingData.optLong("expiresInSeconds", -1L).takeIf { it > 0 }
                val loudnessLufs = extractLoudnessLufs(response)
                val candidates = extractAudioCandidates(streamingData, expectedDurationMs, quality)

                for (candidate in candidates.take(MAX_FORMATS_TO_PROBE)) {
                    if (System.currentTimeMillis() > innerTubeDeadlineMs) break
                    val acceptedHeaders = probeHeaders(candidate.url, candidate.contentLength, profile) ?: continue
                    val expiresInSec = resolveExpireSeconds(apiExpireSec, candidate.url)
                    lastSuccessfulClientKey = profile.key
                    return NetStream(
                        uri = candidate.url,
                        mimeType = candidate.mimeType,
                        bitrate = candidate.bitrate,
                        contentLength = candidate.contentLength,
                        expiresInSec = expiresInSec,
                        headers = acceptedHeaders,
                        loudnessLufs = loudnessLufs,
                        format = NetStream.Format.FILE,
                        cache = cachePolicy,
                    )
                }

                // HLS fallback
                val hlsUrl = streamingData.optString("hlsManifestUrl").takeIf { it.startsWith("https://") }
                if (hlsUrl != null && System.currentTimeMillis() <= innerTubeDeadlineMs) {
                    val hlsHeaders: Map<String, String>? = when {
                        innerTube.probeHlsManifest(hlsUrl) -> emptyMap()
                        else -> {
                            val uaHeaders = mapOf("User-Agent" to profile.userAgent)
                            if (innerTube.probeHlsManifest(hlsUrl, uaHeaders)) uaHeaders else null
                        }
                    }
                    if (hlsHeaders != null) {
                        val expiresInSec = resolveExpireSeconds(apiExpireSec, hlsUrl)
                        lastSuccessfulClientKey = profile.key
                        return NetStream(
                            uri = hlsUrl,
                            mimeType = "application/vnd.apple.mpegurl",
                            bitrate = 0,
                            contentLength = -1L,
                            expiresInSec = expiresInSec,
                            headers = hlsHeaders,
                            loudnessLufs = loudnessLufs,
                            format = NetStream.Format.HLS,
                            cache = cachePolicy,
                        )
                    }
                }

                markClientFailed(videoId, profile.key)
                errors += "${profile.key}: stream probe rejected"
            }
        }

        // Phase 3: Invidious + Invidious Companion fallback
        val remainingBudget = (MAX_RESOLVE_BUDGET_MS - (System.currentTimeMillis() - startedAt)).coerceAtLeast(4_000L)
        val invidiousResolved = invidious.resolveAudio(
            videoId = videoId,
            preferOpus = quality != AudioQuality.LOW,
            budgetMs = remainingBudget,
        )
        if (invidiousResolved != null) {
            val headers = if (innerTube.probePlainRange(invidiousResolved.url, invidiousResolved.contentLength) in 200..299) {
                emptyMap()
            } else {
                mapOf("User-Agent" to InvidiousFallbackClient.USER_AGENT)
            }
            return NetStream(
                uri = invidiousResolved.url,
                mimeType = invidiousResolved.mimeType,
                bitrate = invidiousResolved.bitrate,
                contentLength = invidiousResolved.contentLength,
                expiresInSec = resolveExpireSeconds(null, invidiousResolved.url),
                headers = headers,
                loudnessLufs = null,
                format = NetStream.Format.FILE,
                cache = cachePolicy,
            )
        }
        errors += "invidious: no playable stream"

        throw NetUnavailable(
            inferredReason ?: NetUnavailable.Reason.OTHER,
            "Unable to resolve playable audio stream for $videoId (${errors.joinToString("; ")})",
        )
    }

    private fun probeHeadersWithStatus(
        url: String,
        contentLength: Long,
        profile: InnerTubeBridgeClient.ClientProfile,
    ): ProbeResult {
        val plainCode = innerTube.probePlainRange(url, contentLength)
        if (plainCode in 200..299) {
            return ProbeResult(emptyMap(), saw403 = false)
        }
        val uaHeaders = mapOf("User-Agent" to profile.userAgent)
        val uaCode = innerTube.probeRange(url, contentLength, uaHeaders)
        if (uaCode in 200..299) {
            return ProbeResult(uaHeaders, saw403 = false)
        }
        return ProbeResult(null, saw403 = plainCode == 403 || uaCode == 403)
    }

    private fun probeHeaders(
        url: String,
        contentLength: Long,
        profile: InnerTubeBridgeClient.ClientProfile,
    ): Map<String, String>? {
        if (innerTube.probePlainRange(url, contentLength) in 200..299) {
            return emptyMap()
        }
        val uaHeaders = mapOf("User-Agent" to profile.userAgent)
        if (innerTube.probeRange(url, contentLength, uaHeaders) in 200..299) {
            return uaHeaders
        }
        return null
    }

    private fun buildPreviewStream(previewUrl: String, cachePolicy: NetStream.Cache): NetStream =
        NetStream(
            uri = previewUrl,
            mimeType = "audio/mpeg",
            bitrate = 128_000,
            contentLength = -1L,
            expiresInSec = 600L,
            headers = emptyMap(),
            format = NetStream.Format.FILE,
            cache = cachePolicy,
            preview = true,
        )

    private fun buildClientOrder(preference: StreamClientPreference): List<InnerTubeBridgeClient.ClientProfile> {
        val preferred = when (preference) {
            StreamClientPreference.AUTO -> null
            StreamClientPreference.VISIONOS -> InnerTubeBridgeClient.VISIONOS
            StreamClientPreference.ANDROID_VR -> InnerTubeBridgeClient.ANDROID_VR_1_61_48
            StreamClientPreference.IOS -> InnerTubeBridgeClient.IOS
        }
        val sticky = lastSuccessfulClientKey?.let { key ->
            InnerTubeBridgeClient.DEFAULT_STREAM_CLIENTS.find { it.key == key }
        }
        return buildList {
            preferred?.let(::add)
            sticky?.takeIf { it != preferred }?.let(::add)
            addAll(InnerTubeBridgeClient.DEFAULT_STREAM_CLIENTS)
        }.distinctBy { it.key }
    }

    private fun extractAudioCandidates(
        streamingData: JSONObject,
        expectedDurationMs: Long?,
        quality: AudioQuality,
    ): List<AudioFormatCandidate> {
        val adaptive = streamingData.optJSONArray("adaptiveFormats") ?: return emptyList()
        val formats = mutableListOf<AudioFormatCandidate>()

        for (i in 0 until adaptive.length()) {
            val obj = adaptive.optJSONObject(i) ?: continue
            val rawUrl = obj.optString("url").takeIf { it.startsWith("https://") } ?: continue
            val fullMime = obj.optString("mimeType")
            if (!fullMime.startsWith("audio/", ignoreCase = true)) continue

            val audioTrack = obj.optJSONObject("audioTrack")
            if (audioTrack != null && audioTrack.has("audioIsDefault") && !audioTrack.optBoolean("audioIsDefault", true)) {
                continue
            }

            val approxDurationMs = obj.optString("approxDurationMs").toLongOrNull()
                ?: obj.optLong("approxDurationMs", -1L).takeIf { it > 0 }
            if (isLikelyPreview(approxDurationMs, expectedDurationMs)) continue

            val baseMime = fullMime.substringBefore(';').trim().lowercase()
            val bitrate = obj.optInt("averageBitrate").takeIf { it > 0 } ?: obj.optInt("bitrate", 0)
            val contentLength = obj.optString("contentLength").toLongOrNull()
                ?: obj.optLong("contentLength", -1L)
            val itag = obj.optInt("itag", 0)
            val isDrc = obj.optBoolean("isDrc", false)

            formats += AudioFormatCandidate(
                itag = itag,
                url = rawUrl,
                mimeType = baseMime,
                bitrate = bitrate,
                contentLength = contentLength,
                approxDurationMs = approxDurationMs,
                isDrc = isDrc,
            )
        }

        val pool = if (formats.any { !it.isDrc }) formats.filterNot { it.isDrc } else formats

        return when (quality) {
            AudioQuality.LOW -> pool.sortedWith(
                compareBy<AudioFormatCandidate> { it.bitrate <= 0 }
                    .thenBy { it.bitrate }
                    .thenByDescending { it.mimeType == "audio/mp4" },
            )
            AudioQuality.AUTO, AudioQuality.HIGH -> pool.sortedWith(
                compareByDescending<AudioFormatCandidate> { it.bitrate }
                    .thenByDescending { it.mimeType == "audio/webm" || it.itag == 251 }
                    .thenByDescending { it.mimeType == "audio/mp4" || it.itag == 140 },
            )
        }
    }

    private fun extractVideoCandidates(
        streamingData: JSONObject,
        maxHeight: Int,
    ): List<VideoFormatCandidate> {
        val adaptive = streamingData.optJSONArray("adaptiveFormats") ?: return emptyList()
        val formats = mutableListOf<VideoFormatCandidate>()
        for (i in 0 until adaptive.length()) {
            val obj = adaptive.optJSONObject(i) ?: continue
            val rawUrl = obj.optString("url").takeIf { it.startsWith("https://") } ?: continue
            val fullMime = obj.optString("mimeType")
            if (!fullMime.startsWith("video/", ignoreCase = true)) continue
            val height = obj.optInt("height", 0)
            if (height <= 0) continue

            val baseMime = fullMime.substringBefore(';').trim().lowercase()
            val bitrate = obj.optInt("averageBitrate").takeIf { it > 0 } ?: obj.optInt("bitrate", 0)
            val contentLength = obj.optString("contentLength").toLongOrNull()
                ?: obj.optLong("contentLength", -1L)
            val itag = obj.optInt("itag", 0)

            formats += VideoFormatCandidate(
                itag = itag,
                url = rawUrl,
                mimeType = baseMime,
                fullMimeType = fullMime,
                height = height,
                bitrate = bitrate,
                contentLength = contentLength,
            )
        }
        if (formats.isEmpty()) return emptyList()

        val cap = if (maxHeight > 0) maxHeight else 720
        val withinCap = formats.filter { it.height <= cap }
        val pool = withinCap.ifEmpty { formats }
        return pool.sortedWith(
            compareByDescending<VideoFormatCandidate> { it.height <= cap }
                .thenByDescending { if (withinCap.isNotEmpty()) it.height else -it.height }
                .thenByDescending { it.mimeType == "video/mp4" && it.fullMimeType.contains("avc1", ignoreCase = true) }
                .thenByDescending { it.mimeType == "video/mp4" }
                .thenByDescending { it.bitrate },
        )
    }

    private fun currentCachePolicy(): NetStream.Cache =
        if (config.allowOfflineCache) NetStream.Cache.KEEP else NetStream.Cache.NONE

    private fun isLikelyPreview(formatDurationMs: Long?, expectedDurationMs: Long?): Boolean {
        if (formatDurationMs == null || expectedDurationMs == null) return false
        if (expectedDurationMs < 45_000L) return false
        return formatDurationMs < (expectedDurationMs * 0.5).toLong()
    }

    private fun getCached(key: String): NetStream? {
        val entry = streamCache[key] ?: return null
        val remainingSec = (entry.expiresAtMs - System.currentTimeMillis()) / 1000L
        if (remainingSec <= EXPIRY_SAFETY_SEC) {
            streamCache.remove(key)
            return null
        }
        return entry.stream.copy(expiresInSec = remainingSec)
    }

    private fun putCached(key: String, stream: NetStream, expiresInSec: Long) {
        if (streamCache.size >= MAX_CACHE_ENTRIES) {
            val now = System.currentTimeMillis()
            streamCache.entries.removeIf { it.value.expiresAtMs <= now + EXPIRY_SAFETY_SEC * 1000L }
            if (streamCache.size >= MAX_CACHE_ENTRIES) streamCache.clear()
        }
        streamCache[key] = CachedStream(
            stream = stream,
            expiresAtMs = System.currentTimeMillis() + expiresInSec * 1000L,
        )
    }

    private fun markClientFailed(videoId: String, clientKey: String) {
        failedClientsUntil["$videoId:$clientKey"] = System.currentTimeMillis() + FAILED_CLIENT_BACKOFF_MS
    }

    private fun isTemporarilyBlocked(videoId: String, clientKey: String): Boolean {
        val key = "$videoId:$clientKey"
        val until = failedClientsUntil[key] ?: return false
        if (until <= System.currentTimeMillis()) {
            failedClientsUntil.remove(key)
            return false
        }
        return true
    }

    companion object {
        private const val MAX_RESOLVE_BUDGET_MS = 16_000L
        private const val INVIDIOUS_RESERVE_MS = 5_500L
        private const val MAX_VISITOR_ROTATIONS = 3
        private const val MAX_VIDEO_RESOLVE_BUDGET_MS = 22_000L
        private const val MAX_FORMATS_TO_PROBE = 3
        private const val MAX_CANDIDATE_VIDEO_IDS = 3
        private const val MAX_CACHE_ENTRIES = 128
        private const val MAX_MATCH_CACHE_ENTRIES = 512
        private const val EXPIRY_SAFETY_SEC = 60L
        private const val DEFAULT_EXPIRE_SEC = 300L
        private const val FAILED_CLIENT_BACKOFF_MS = 10 * 60 * 1000L

        internal fun classifyPlayabilityFailure(status: String, reason: String): NetUnavailable.Reason {
            val s = status.uppercase()
            val r = reason.lowercase()
            return when {
                r.contains("country") || r.contains("region") || r.contains("not available in your") ->
                    NetUnavailable.Reason.REGION
                r.contains("removed") || r.contains("deleted") || r.contains("private") ||
                    r.contains("no longer available") || r.contains("unavailable") && s == "ERROR" ->
                    NetUnavailable.Reason.REMOVED
                s == "LOGIN_REQUIRED" || s == "AGE_CHECK_REQUIRED" || s == "CONTENT_CHECK_REQUIRED" ||
                    r.contains("sign in") || r.contains("age") ->
                    NetUnavailable.Reason.SIGN_IN
                r.contains("premium") || r.contains("member") || r.contains("subscription") ->
                    NetUnavailable.Reason.PLAN
                r.contains("too many") || r.contains("try again") || r.contains("temporarily") ->
                    NetUnavailable.Reason.BUSY
                else -> NetUnavailable.Reason.OTHER
            }
        }

        private fun pickHigherPriorityReason(
            current: NetUnavailable.Reason?,
            candidate: NetUnavailable.Reason,
        ): NetUnavailable.Reason {
            if (current == null || current == NetUnavailable.Reason.OTHER) return candidate
            if (candidate == NetUnavailable.Reason.OTHER) return current
            return current
        }

        private fun extractLoudnessLufs(playerResponse: JSONObject): Float? {
            val audioConfig = playerResponse.optJSONObject("playerConfig")
                ?.optJSONObject("audioConfig") ?: return null
            if (!audioConfig.has("loudnessDb")) return null
            val loudnessDb = audioConfig.optDouble("loudnessDb", Double.NaN)
            if (loudnessDb.isNaN()) return null
            val lufs = (-14.0 + loudnessDb).toFloat()
            return lufs.takeIf { it in -70f..0f }
        }

        private fun resolveExpireSeconds(apiExpireSec: Long?, url: String): Long {
            if (apiExpireSec != null && apiExpireSec > 0) return apiExpireSec
            val expireEpoch = url.toHttpUrlOrNull()?.queryParameter("expire")?.toLongOrNull()
            if (expireEpoch != null) {
                val remaining = expireEpoch - (System.currentTimeMillis() / 1000L)
                if (remaining > 0) return remaining
            }
            return DEFAULT_EXPIRE_SEC
        }
    }
}
