package io.github.axtraplugins.ryzumi.spotify.stream

import io.github.axtraplugins.ryzumi.spotify.config.SpotifyConfig
import io.github.axtraplugins.ryzumi.spotify.parser.SpotifyTrackMatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Lightweight YouTube Music InnerTube bridge client used exclusively to match Spotify tracks
 * to full-length, DRM-free, plain-HTTP range-readable audio/video streams for Axtra MP.
 */
class InnerTubeBridgeClient(
    private val config: SpotifyConfig,
    private val http: OkHttpClient = defaultApiClient(),
    private val plainProbeHttp: OkHttpClient = defaultProbeClient(),
) {
    data class ClientProfile(
        val key: String,
        val clientName: String,
        val clientVersion: String,
        val clientId: String,
        val userAgent: String,
        val apiBaseUrl: String,
        val origin: String? = null,
        val referer: String? = null,
        val osName: String? = null,
        val osVersion: String? = null,
        val deviceMake: String? = null,
        val deviceModel: String? = null,
        val androidSdkVersion: Int? = null,
    ) {
        fun buildContextJson(hl: String, gl: String, visitorData: String?): JSONObject {
            val clientObj = JSONObject().apply {
                put("clientName", clientName)
                put("clientVersion", clientVersion)
                put("hl", hl)
                put("gl", gl)
                osName?.let { put("osName", it) }
                osVersion?.let { put("osVersion", it) }
                deviceMake?.let { put("deviceMake", it) }
                deviceModel?.let { put("deviceModel", it) }
                androidSdkVersion?.let { put("androidSdkVersion", it) }
                if (!visitorData.isNullOrBlank()) put("visitorData", visitorData)
            }
            return JSONObject().apply { put("client", clientObj) }
        }
    }

    @Volatile
    private var cachedCatalogVisitorData: String? = null

    @Volatile
    private var cachedAnonymousVisitorData: String? = null

    @Volatile
    private var visitorDataFetchedAtMs: Long = 0L

    @Volatile
    private var webRemixBlockedUntilMs: Long = 0L

    fun clearSession() {
        cachedCatalogVisitorData = null
        cachedAnonymousVisitorData = null
        visitorDataFetchedAtMs = 0L
        webRemixBlockedUntilMs = 0L
    }

    fun resetVisitorData() {
        cachedAnonymousVisitorData = null
        visitorDataFetchedAtMs = 0L
    }

    fun ensureVisitorData(
        profile: ClientProfile = VISIONOS,
        forceRefresh: Boolean = false,
    ): String? {
        val existing = cachedAnonymousVisitorData
        if (!forceRefresh &&
            !existing.isNullOrBlank() &&
            System.currentTimeMillis() - visitorDataFetchedAtMs < VISITOR_DATA_TTL_MS
        ) {
            return existing
        }
        return fetchStreamVisitorData(profile)
            ?: fetchVisitorDataFromUrl("https://music.youtube.com/sw.js_data")
            ?: fetchVisitorDataFromUrl("https://www.youtube.com/sw.js_data")
    }

    internal fun fetchStreamVisitorData(profile: ClientProfile = VISIONOS): String? {
        val body = JSONObject().apply {
            put("context", profile.buildContextJson(hl = "en", gl = "US", visitorData = null))
        }
        val req = Request.Builder()
            .url("${profile.apiBaseUrl}visitor_id?prettyPrint=false")
            .header("User-Agent", profile.userAgent)
            .header("X-YouTube-Client-Name", profile.clientId)
            .header("X-YouTube-Client-Version", profile.clientVersion)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return runCatching {
            http.newCall(req).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val raw = response.body?.string().orEmpty()
                val vd = JSONObject(raw).optJSONObject("responseContext")
                    ?.optString("visitorData")
                    ?.takeIf { it.isNotBlank() }
                if (vd != null) {
                    cachedAnonymousVisitorData = vd
                    visitorDataFetchedAtMs = System.currentTimeMillis()
                }
                vd
            }
        }.getOrNull()
    }

    private fun fetchVisitorDataFromUrl(url: String): String? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_REMIX.userAgent)
            .header("Accept-Language", "${config.languageCode},en;q=0.9")
            .get()
            .build()
        return runCatching {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val raw = response.body?.string()?.removePrefix(")]}'") ?: return@use null
                val root = JSONArray(raw)
                val rawVd = root.optJSONArray(0)
                    ?.optJSONArray(2)
                    ?.optJSONArray(0)
                    ?.optJSONArray(0)
                    ?.optString(13)
                    ?.takeIf { it.isNotBlank() }
                val vd = rawVd?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
                if (vd != null) {
                    cachedAnonymousVisitorData = vd
                    visitorDataFetchedAtMs = System.currentTimeMillis()
                }
                vd
            }
        }.getOrNull()
    }

    @Throws(IOException::class)
    fun searchCandidates(query: String, videosOnly: Boolean = false): List<SpotifyTrackMatcher.Candidate> {
        val now = System.currentTimeMillis()
        if (now >= webRemixBlockedUntilMs) {
            if (cachedCatalogVisitorData.isNullOrBlank()) ensureVisitorData()
            val body = JSONObject().apply {
                put("query", query)
                put("params", if (videosOnly) PARAMS_VIDEOS else PARAMS_SONGS)
            }
            val innerTubeCandidates = try {
                val response = post("search", WEB_REMIX, body)
                parseSearchCandidates(response, isOfficialSong = !videosOnly)
            } catch (e: IOException) {
                val msg = e.message.orEmpty()
                if (msg.contains("HTTP 403") || msg.contains("HTTP 429")) {
                    webRemixBlockedUntilMs = System.currentTimeMillis() + WEB_REMIX_BACKOFF_MS
                }
                emptyList()
            }
            if (innerTubeCandidates.isNotEmpty()) {
                return innerTubeCandidates
            }
        }
        return searchWebHtml(query, preferAudio = !videosOnly)
    }

    internal fun searchWebHtml(query: String, preferAudio: Boolean): List<SpotifyTrackMatcher.Candidate> {
        val encoded = runCatching { URLEncoder.encode(query, "UTF-8") }.getOrNull() ?: return emptyList()
        val req = Request.Builder()
            .url("https://www.youtube.com/results?search_query=$encoded")
            .header("User-Agent", WEB_CHROME_USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "${config.languageCode},en;q=0.9")
            .header("Cookie", "CONSENT=YES+cb")
            .get()
            .build()
        val html = runCatching {
            http.newCall(req).execute().use { response ->
                if (!response.isSuccessful) null else response.body?.string()
            }
        }.getOrNull() ?: return emptyList()
        val initialData = extractYtInitialDataJson(html) ?: return emptyList()
        val candidates = parseWebHtmlSearchCandidates(initialData)
        return if (preferAudio) {
            candidates.sortedByDescending { it.isOfficialSong }
        } else {
            candidates
        }
    }

    internal fun extractYtInitialDataJson(html: String): JSONObject? {
        for (marker in YT_INITIAL_DATA_MARKERS) {
            val idx = html.indexOf(marker)
            if (idx < 0) continue
            val jsonStart = html.indexOf('{', idx + marker.length - 1)
            if (jsonStart < 0) continue
            val scriptEnd = html.indexOf("</script>", jsonStart)
            val endSearchLimit = if (scriptEnd > jsonStart) scriptEnd else html.length
            val rawSlice = html.substring(jsonStart, endSearchLimit).trimEnd()
            val cleanSlice = rawSlice.removeSuffix(";").trimEnd()
            runCatching { return JSONObject(cleanSlice) }

            // Fallback: balanced-brace scan in case trailing JS statements exist before </script>
            var depth = 0
            var inString = false
            var escaped = false
            for (i in jsonStart until endSearchLimit) {
                val ch = html[i]
                if (escaped) {
                    escaped = false
                    continue
                }
                if (inString) {
                    if (ch == '\\') escaped = true else if (ch == '"') inString = false
                    continue
                }
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            val candidate = html.substring(jsonStart, i + 1)
                            return runCatching { JSONObject(candidate) }.getOrNull()
                        }
                    }
                }
            }
        }
        return null
    }

    internal fun parseWebHtmlSearchCandidates(root: JSONObject): List<SpotifyTrackMatcher.Candidate> {
        val out = mutableListOf<SpotifyTrackMatcher.Candidate>()
        val sections = root.optJSONObject("contents")
            ?.optJSONObject("twoColumnSearchResultsRenderer")
            ?.optJSONObject("primaryContents")
            ?.optJSONObject("sectionListRenderer")
            ?.optJSONArray("contents") ?: return out

        for (s in 0 until sections.length()) {
            val items = sections.optJSONObject(s)
                ?.optJSONObject("itemSectionRenderer")
                ?.optJSONArray("contents") ?: continue
            for (i in 0 until items.length()) {
                val vr = items.optJSONObject(i)?.optJSONObject("videoRenderer") ?: continue
                val videoId = vr.optString("videoId").takeIf { it.isNotBlank() } ?: continue
                val title = extractRunsOrSimpleText(vr.optJSONObject("title")) ?: continue

                val lengthObj = vr.optJSONObject("lengthText")
                val durationText = extractRunsOrSimpleText(lengthObj).orEmpty()
                val durationMs = parseDurationMs(durationText)
                if (lengthObj == null && isLiveStreamVideoRenderer(vr)) continue

                val artist = extractRunsOrSimpleText(vr.optJSONObject("ownerText"))
                    ?: extractRunsOrSimpleText(vr.optJSONObject("longBylineText"))
                val isTopicChannel = artist?.trim()?.endsWith("- Topic", ignoreCase = true) == true
                val isOfficialAudio = title.contains("Official Audio", ignoreCase = true)

                out += SpotifyTrackMatcher.Candidate(
                    videoId = videoId,
                    title = title,
                    artist = artist,
                    album = null,
                    durationMs = durationMs,
                    isOfficialSong = isTopicChannel || isOfficialAudio,
                )
            }
        }
        return out
    }

    private fun extractRunsOrSimpleText(obj: JSONObject?): String? {
        if (obj == null) return null
        obj.optString("simpleText").takeIf { it.isNotBlank() }?.let { return it.trim() }
        val runs = obj.optJSONArray("runs") ?: return null
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        }
        return sb.toString().trim().takeIf { it.isNotEmpty() }
    }

    private fun isLiveStreamVideoRenderer(vr: JSONObject): Boolean {
        val badges = vr.optJSONArray("badges") ?: return false
        for (i in 0 until badges.length()) {
            val label = badges.optJSONObject(i)
                ?.optJSONObject("metadataBadgeRenderer")
                ?.optString("label")
                .orEmpty()
            if (label.equals("LIVE", ignoreCase = true)) return true
        }
        return false
    }

    @Throws(IOException::class)
    fun player(videoId: String, profile: ClientProfile): JSONObject {
        val body = JSONObject().apply {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }
        return post("player", profile, body)
    }

    @Throws(IOException::class)
    fun next(videoId: String): JSONObject {
        if (cachedCatalogVisitorData.isNullOrBlank()) ensureVisitorData()
        val body = JSONObject().apply {
            put("videoId", videoId)
            put("isAudioOnly", true)
            put("enablePersistentPlaylistPanel", true)
        }
        return post("next", WEB_REMIX, body)
    }

    data class OfficialVideoRef(
        val videoId: String,
        val title: String,
        val durationMs: Long,
        val thumbnail: String?,
    )

    /**
     * Extracts YouTube Music's officially linked `MUSIC_VIDEO_TYPE_OMV` counterpart for
     * [seedVideoId] from a `next` response (`playlistPanelVideoWrapperRenderer`).
     */
    fun parseOfficialMusicVideoFromNext(root: JSONObject, seedVideoId: String): OfficialVideoRef? {
        val tabs = root.optJSONObject("contents")
            ?.optJSONObject("singleColumnMusicWatchNextResultsRenderer")
            ?.optJSONObject("tabbedRenderer")
            ?.optJSONObject("watchNextTabbedResultsRenderer")
            ?.optJSONArray("tabs") ?: return null
        val contents = tabs.optJSONObject(0)
            ?.optJSONObject("tabRenderer")
            ?.optJSONObject("content")
            ?.optJSONObject("musicQueueRenderer")
            ?.optJSONObject("content")
            ?.optJSONObject("playlistPanelRenderer")
            ?.optJSONArray("contents") ?: return null

        for (i in 0 until contents.length()) {
            val item = contents.optJSONObject(i) ?: continue
            val direct = item.optJSONObject("playlistPanelVideoRenderer")
            if (direct != null) {
                val vid = direct.optString("videoId")
                if (vid == seedVideoId && extractPanelVideoType(direct) == MUSIC_VIDEO_TYPE_OMV) {
                    return toOfficialVideoRef(direct, vid)
                }
                continue
            }
            val wrapper = item.optJSONObject("playlistPanelVideoWrapperRenderer") ?: continue
            val primary = wrapper.optJSONObject("primaryRenderer")
                ?.optJSONObject("playlistPanelVideoRenderer")
            val counterparts = buildList {
                val arr = wrapper.optJSONArray("counterpart") ?: return@buildList
                for (j in 0 until arr.length()) {
                    arr.optJSONObject(j)
                        ?.optJSONObject("counterpartRenderer")
                        ?.optJSONObject("playlistPanelVideoRenderer")
                        ?.let(::add)
                }
            }
            val all = listOfNotNull(primary) + counterparts
            if (all.none { it.optString("videoId") == seedVideoId }) continue
            val omv = all.firstOrNull { extractPanelVideoType(it) == MUSIC_VIDEO_TYPE_OMV } ?: return null
            val omvId = omv.optString("videoId").takeIf { it.isNotBlank() } ?: return null
            return toOfficialVideoRef(omv, omvId)
        }
        return null
    }

    /**
     * Searches YouTube Music Videos and strictly returns ONLY an official `MUSIC_VIDEO_TYPE_OMV`
     * whose title and artist match the Spotify track (ignoring fan uploads, lyric videos, covers).
     */
    fun searchOfficialMusicVideo(
        expectedTitle: String,
        expectedArtist: String?,
    ): OfficialVideoRef? {
        val query = listOfNotNull(expectedTitle, expectedArtist).joinToString(" ").trim()
        if (query.isEmpty()) return null
        if (cachedCatalogVisitorData.isNullOrBlank()) ensureVisitorData()
        val body = JSONObject().apply {
            put("query", query)
            put("params", PARAMS_VIDEOS)
        }
        val root = runCatching { post("search", WEB_REMIX, body) }.getOrNull() ?: return null
        val expectedTokens = SpotifyTrackMatcher.normalizeTitle(expectedTitle)
            .split(' ').filter { it.isNotBlank() }.toSet()
        if (expectedTokens.isEmpty()) return null
        val expectedArtists = SpotifyTrackMatcher.splitArtists(expectedArtist)
        if (expectedArtists.isEmpty()) return null

        val tabs = root.optJSONObject("contents")
            ?.optJSONObject("tabbedSearchResultsRenderer")
            ?.optJSONArray("tabs") ?: return null
        for (t in 0 until tabs.length()) {
            val sections = tabs.optJSONObject(t)
                ?.optJSONObject("tabRenderer")
                ?.optJSONObject("content")
                ?.optJSONObject("sectionListRenderer")
                ?.optJSONArray("contents") ?: continue
            for (s in 0 until sections.length()) {
                val items = sections.optJSONObject(s)
                    ?.optJSONObject("musicShelfRenderer")
                    ?.optJSONArray("contents") ?: continue
                for (i in 0 until items.length()) {
                    val renderer = items.optJSONObject(i)
                        ?.optJSONObject("musicResponsiveListItemRenderer") ?: continue
                    if (extractResponsiveVideoType(renderer) != MUSIC_VIDEO_TYPE_OMV) continue
                    val videoId = extractVideoId(renderer) ?: continue
                    val title = extractFlexColumnText(renderer, 0) ?: continue

                    val candTokens = SpotifyTrackMatcher.normalize(title)
                        .split(' ').filter { it.isNotBlank() }.toSet()
                    val matchedTokens = expectedTokens.count { it in candTokens }
                    val titleOk = if (expectedTokens.size <= 2) {
                        matchedTokens == expectedTokens.size
                    } else {
                        matchedTokens * 100 / expectedTokens.size >= 70
                    }
                    if (!titleOk) continue

                    val subtitle = extractFlexColumnText(renderer, 1).orEmpty()
                    val normSub = SpotifyTrackMatcher.normalize(subtitle)
                    val normTitle = SpotifyTrackMatcher.normalize(title)
                    val artistOk = expectedArtists.any { a -> normSub.contains(a) || normTitle.contains(a) }
                    if (!artistOk) continue

                    val parts = subtitle.split("•").map { it.trim() }
                    val durationMs = parts.lastOrNull()?.let(::parseDurationMs) ?: 0L
                    return OfficialVideoRef(
                        videoId = videoId,
                        title = title,
                        durationMs = durationMs,
                        thumbnail = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
                    )
                }
            }
        }
        return null
    }

    private fun toOfficialVideoRef(renderer: JSONObject, videoId: String): OfficialVideoRef {
        val runs = renderer.optJSONObject("title")?.optJSONArray("runs")
        val title = buildString {
            if (runs != null) {
                for (i in 0 until runs.length()) append(runs.optJSONObject(i)?.optString("text").orEmpty())
            }
        }.trim().ifBlank { videoId }
        val lenRuns = renderer.optJSONObject("lengthText")?.optJSONArray("runs")
        val lenText = buildString {
            if (lenRuns != null) {
                for (i in 0 until lenRuns.length()) append(lenRuns.optJSONObject(i)?.optString("text").orEmpty())
            }
        }.trim()
        val durationMs = parseDurationMs(lenText)
        return OfficialVideoRef(
            videoId = videoId,
            title = title,
            durationMs = durationMs,
            thumbnail = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
        )
    }

    private fun extractPanelVideoType(renderer: JSONObject): String? =
        renderer.optJSONObject("navigationEndpoint")
            ?.optJSONObject("watchEndpoint")
            ?.optJSONObject("watchEndpointMusicSupportedConfigs")
            ?.optJSONObject("watchEndpointMusicConfig")
            ?.optString("musicVideoType")
            ?.takeIf { it.isNotBlank() }

    private fun extractResponsiveVideoType(renderer: JSONObject): String? {
        renderer.optJSONObject("overlay")
            ?.optJSONObject("musicItemThumbnailOverlayRenderer")
            ?.optJSONObject("content")
            ?.optJSONObject("musicPlayButtonRenderer")
            ?.optJSONObject("playNavigationEndpoint")
            ?.optJSONObject("watchEndpoint")
            ?.optJSONObject("watchEndpointMusicSupportedConfigs")
            ?.optJSONObject("watchEndpointMusicConfig")
            ?.optString("musicVideoType")
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        val runs = renderer.optJSONArray("flexColumns")
            ?.optJSONObject(0)
            ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
            ?.optJSONObject("text")
            ?.optJSONArray("runs") ?: return null
        for (i in 0 until runs.length()) {
            val type = runs.optJSONObject(i)
                ?.optJSONObject("navigationEndpoint")
                ?.optJSONObject("watchEndpoint")
                ?.optJSONObject("watchEndpointMusicSupportedConfigs")
                ?.optJSONObject("watchEndpointMusicConfig")
                ?.optString("musicVideoType")
                ?.takeIf { it.isNotBlank() }
            if (type != null) return type
        }
        return null
    }

    fun probePlainRange(url: String, contentLength: Long = -1L): Int =
        probeRange(url, contentLength, emptyMap())

    fun probeRange(
        url: String,
        contentLength: Long = -1L,
        headers: Map<String, String> = emptyMap(),
    ): Int {
        val probeOffset = when {
            contentLength > PROBE_AT_BYTES -> PROBE_AT_BYTES
            contentLength > 0L -> contentLength - 1L
            else -> PROBE_AT_BYTES
        }
        val code = executeRangeProbe(url, "bytes=$probeOffset-$probeOffset", headers)
        if (code == 416 && probeOffset > 0L) {
            return executeRangeProbe(url, "bytes=0-1023", headers)
        }
        return code
    }

    private fun executeRangeProbe(
        url: String,
        rangeHeader: String,
        headers: Map<String, String>,
    ): Int {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Range", rangeHeader)
            .get()
        for ((k, v) in headers) reqBuilder.header(k, v)
        return try {
            plainProbeHttp.newCall(reqBuilder.build()).execute().use { response ->
                if (response.code in 200..299) {
                    val contentType = response.header("Content-Type").orEmpty()
                    if (contentType.startsWith("text/html", ignoreCase = true)) {
                        return@use -1
                    }
                }
                response.code
            }
        } catch (_: IOException) {
            -1
        }
    }

    fun probeHlsManifest(url: String, headers: Map<String, String> = emptyMap()): Boolean {
        val reqBuilder = Request.Builder().url(url).get()
        for ((k, v) in headers) reqBuilder.header(k, v)
        return try {
            plainProbeHttp.newCall(reqBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) return@use false
                val body = response.body?.string().orEmpty()
                body.contains("#EXTM3U") && !body.contains("#EXT-X-KEY", ignoreCase = true)
            }
        } catch (_: IOException) {
            false
        }
    }

    @Throws(IOException::class)
    private fun post(endpoint: String, profile: ClientProfile, body: JSONObject): JSONObject {
        val isCatalogClient = profile == WEB_REMIX
        val visitorData = if (isCatalogClient) {
            cachedCatalogVisitorData ?: cachedAnonymousVisitorData
        } else {
            cachedAnonymousVisitorData
        }
        val hl = if (isCatalogClient) config.languageCode else "en"
        val gl = if (isCatalogClient) config.countryCode else "US"
        body.put(
            "context",
            profile.buildContextJson(
                hl = hl,
                gl = gl,
                visitorData = visitorData,
            ),
        )
        val primaryUrl = "${profile.apiBaseUrl}$endpoint?prettyPrint=false"
        return try {
            executePost(primaryUrl, endpoint, profile, body, visitorData, isCatalogClient)
        } catch (e: IOException) {
            if (isCatalogClient && profile.apiBaseUrl != API_YOUTUBEI) {
                val fallbackUrl = "${API_YOUTUBEI}$endpoint?prettyPrint=false"
                executePost(fallbackUrl, endpoint, profile, body, visitorData, isCatalogClient)
            } else {
                throw e
            }
        }
    }

    @Throws(IOException::class)
    private fun executePost(
        url: String,
        endpoint: String,
        profile: ClientProfile,
        body: JSONObject,
        visitorData: String?,
        isCatalogClient: Boolean,
    ): JSONObject {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", profile.userAgent)
            .header("X-YouTube-Client-Name", profile.clientId)
            .header("X-YouTube-Client-Version", profile.clientVersion)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))

        if (isCatalogClient) {
            reqBuilder.header("X-Goog-Api-Format-Version", "1")
            reqBuilder.header("Accept-Language", "${config.languageCode},en;q=0.9")
        }

        profile.origin?.let {
            reqBuilder.header("Origin", it)
            reqBuilder.header("X-Origin", it)
        }
        profile.referer?.let { reqBuilder.header("Referer", it) }
        if (!visitorData.isNullOrBlank()) {
            reqBuilder.header("X-Goog-Visitor-Id", visitorData)
        }

        http.newCall(reqBuilder.build()).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("InnerTube HTTP ${response.code} on $endpoint")
            }
            val json = try {
                JSONObject(raw)
            } catch (e: Exception) {
                throw IOException("Invalid JSON from InnerTube on $endpoint", e)
            }
            json.optJSONObject("responseContext")
                ?.optString("visitorData")
                ?.takeIf { it.isNotBlank() }
                ?.let { vd ->
                    if (isCatalogClient) cachedCatalogVisitorData = vd
                }
            return json
        }
    }

    internal fun parseSearchCandidates(
        root: JSONObject,
        isOfficialSong: Boolean,
    ): List<SpotifyTrackMatcher.Candidate> {
        val out = mutableListOf<SpotifyTrackMatcher.Candidate>()
        val tabs = root.optJSONObject("contents")
            ?.optJSONObject("tabbedSearchResultsRenderer")
            ?.optJSONArray("tabs") ?: return out

        for (t in 0 until tabs.length()) {
            val sections = tabs.optJSONObject(t)
                ?.optJSONObject("tabRenderer")
                ?.optJSONObject("content")
                ?.optJSONObject("sectionListRenderer")
                ?.optJSONArray("contents") ?: continue

            for (s in 0 until sections.length()) {
                val items = sections.optJSONObject(s)
                    ?.optJSONObject("musicShelfRenderer")
                    ?.optJSONArray("contents") ?: continue

                for (i in 0 until items.length()) {
                    val renderer = items.optJSONObject(i)
                        ?.optJSONObject("musicResponsiveListItemRenderer") ?: continue
                    val videoId = extractVideoId(renderer) ?: continue
                    val title = extractFlexColumnText(renderer, 0) ?: continue
                    val subtitleMeta = extractSubtitleMetadata(renderer)
                    val videoType = extractResponsiveVideoType(renderer)
                    val candidateIsOfficialSong = when (videoType) {
                        MUSIC_VIDEO_TYPE_ATV -> true
                        MUSIC_VIDEO_TYPE_UGC -> false
                        else -> isOfficialSong
                    }

                    out += SpotifyTrackMatcher.Candidate(
                        videoId = videoId,
                        title = title,
                        artist = subtitleMeta.artist,
                        album = subtitleMeta.album,
                        durationMs = subtitleMeta.durationMs,
                        isOfficialSong = candidateIsOfficialSong,
                    )
                }
            }
        }
        return out
    }

    private data class SubtitleMetadata(
        val artist: String?,
        val album: String?,
        val durationMs: Long,
    )

    private fun extractSubtitleMetadata(renderer: JSONObject): SubtitleMetadata {
        val runs = renderer.optJSONArray("flexColumns")
            ?.optJSONObject(1)
            ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
            ?.optJSONObject("text")
            ?.optJSONArray("runs")

        val taggedArtists = mutableListOf<String>()
        var taggedAlbum: String? = null
        var durationMs = 0L

        if (runs != null) {
            for (i in 0 until runs.length()) {
                val run = runs.optJSONObject(i) ?: continue
                val text = run.optString("text").trim()
                if (text.isEmpty() || text == "•" || text == "&" || text == ",") continue

                val pageType = run.optJSONObject("navigationEndpoint")
                    ?.optJSONObject("browseEndpoint")
                    ?.optJSONObject("browseEndpointContextSupportedConfigs")
                    ?.optJSONObject("browseEndpointContextMusicConfig")
                    ?.optString("pageType")
                    ?.takeIf { it.isNotBlank() }

                when (pageType) {
                    MUSIC_PAGE_TYPE_ARTIST -> taggedArtists += text
                    MUSIC_PAGE_TYPE_ALBUM -> if (taggedAlbum == null) taggedAlbum = text
                    else -> {
                        val parsedDur = parseDurationMs(text)
                        if (parsedDur > 0L) durationMs = parsedDur
                    }
                }
            }
        }

        val subtitleText = extractFlexColumnText(renderer, 1).orEmpty()
        val parts = subtitleText.split("•").map { it.trim() }.filter { it.isNotEmpty() }
        if (durationMs == 0L) {
            durationMs = parts.lastOrNull()?.let(::parseDurationMs) ?: 0L
        }

        val nonDurationParts = parts.filterNot { parseDurationMs(it) > 0L }
        val filteredParts = nonDurationParts.filterNot(::isNonMetadataSubtitlePart)

        val artist = taggedArtists.takeIf { it.isNotEmpty() }?.joinToString(", ")
            ?: filteredParts.firstOrNull()
        val album = taggedAlbum
            ?: filteredParts.getOrNull(if (taggedArtists.isEmpty()) 1 else 0)
                ?.takeUnless { it.equals(artist, ignoreCase = true) }

        return SubtitleMetadata(
            artist = artist,
            album = album,
            durationMs = durationMs,
        )
    }

    private fun isNonMetadataSubtitlePart(part: String): Boolean {
        val lower = part.trim().lowercase()
        if (lower in SUBTITLE_MEDIA_LABELS) return true
        return SUBTITLE_COUNT_REGEX.containsMatchIn(lower)
    }

    private fun extractVideoId(renderer: JSONObject): String? {
        renderer.optJSONObject("playlistItemData")
            ?.optString("videoId")
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        val overlayVideoId = renderer.optJSONObject("overlay")
            ?.optJSONObject("musicItemThumbnailOverlayRenderer")
            ?.optJSONObject("content")
            ?.optJSONObject("musicPlayButtonRenderer")
            ?.optJSONObject("playNavigationEndpoint")
            ?.optJSONObject("watchEndpoint")
            ?.optString("videoId")
            ?.takeIf { it.isNotBlank() }
        if (overlayVideoId != null) return overlayVideoId

        val flexCols = renderer.optJSONArray("flexColumns") ?: return null
        val runs = flexCols.optJSONObject(0)
            ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
            ?.optJSONObject("text")
            ?.optJSONArray("runs") ?: return null
        for (i in 0 until runs.length()) {
            val vid = runs.optJSONObject(i)
                ?.optJSONObject("navigationEndpoint")
                ?.optJSONObject("watchEndpoint")
                ?.optString("videoId")
                ?.takeIf { it.isNotBlank() }
            if (vid != null) return vid
        }
        return null
    }

    private fun extractFlexColumnText(renderer: JSONObject, index: Int): String? {
        val runs = renderer.optJSONArray("flexColumns")
            ?.optJSONObject(index)
            ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
            ?.optJSONObject("text")
            ?.optJSONArray("runs") ?: return null
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        }
        return sb.toString().trim().takeIf { it.isNotEmpty() }
    }

    internal fun parseDurationMs(raw: String): Long {
        val trimmed = raw.trim()
        if (!DURATION_REGEX.matches(trimmed)) return 0L
        val parts = trimmed.split(':', '.').mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            2 -> {
                val min = parts[0]
                val sec = parts[1]
                if (sec >= 60L) return 0L
                (min * 60L + sec) * 1000L
            }
            3 -> {
                val hr = parts[0]
                val min = parts[1]
                val sec = parts[2]
                if (min >= 60L || sec >= 60L) return 0L
                (hr * 3600L + min * 60L + sec) * 1000L
            }
            else -> 0L
        }
    }

    companion object {
        private const val API_MUSIC = "https://music.youtube.com/youtubei/v1/"
        private const val API_YOUTUBEI = "https://youtubei.googleapis.com/youtubei/v1/"
        private const val API_WWW = "https://www.youtube.com/youtubei/v1/"
        private const val PROBE_AT_BYTES = 1_200_000L
        private const val VISITOR_DATA_TTL_MS = 24 * 3_600_000L
        private const val WEB_REMIX_BACKOFF_MS = 5 * 60 * 1000L

        internal fun isCutExperimentUrl(url: String): Boolean {
            val query = url.substringAfter('?', "")
            if (query.isEmpty()) return false
            return query.split('&')
                .mapNotNull { kv -> kv.split('=', limit = 2).takeIf { it.size == 2 && it[0] == "fexp" }?.get(1) }
                .any { v ->
                    v.replace("%2C", ",", ignoreCase = true)
                        .split(',')
                        .any { it == "52227522" }
                }
        }
        private const val WEB_CHROME_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"
        private val YT_INITIAL_DATA_MARKERS = listOf(
            "var ytInitialData = {",
            "window[\"ytInitialData\"] = {",
        )
        private const val PARAMS_SONGS = "EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D"
        private const val PARAMS_VIDEOS = "EgWKAQIQAWoKEAkQChAFEAMQBA%3D%3D"
        private const val MUSIC_VIDEO_TYPE_ATV = "MUSIC_VIDEO_TYPE_ATV"
        private const val MUSIC_VIDEO_TYPE_OMV = "MUSIC_VIDEO_TYPE_OMV"
        private const val MUSIC_VIDEO_TYPE_UGC = "MUSIC_VIDEO_TYPE_UGC"
        private const val MUSIC_PAGE_TYPE_ARTIST = "MUSIC_PAGE_TYPE_ARTIST"
        private const val MUSIC_PAGE_TYPE_ALBUM = "MUSIC_PAGE_TYPE_ALBUM"
        private val SUBTITLE_MEDIA_LABELS = setOf(
            "song",
            "video",
            "lagu",
            "musik",
            "episode",
            "podcast",
            "canción",
            "cancion",
            "titel",
            "chanson",
            "brano",
            "música",
            "musica",
            "曲",
            "動画",
            "노래",
            "동영상",
        )
        private val SUBTITLE_COUNT_REGEX = Regex(
            """\b(?:views?|plays?|ditonton|diputar|reproducciones|vues|aufrufe|visualizações|visualizacoes)\b""",
            RegexOption.IGNORE_CASE,
        )
        private val DURATION_REGEX = Regex("""^\d{1,2}[:.]\d{2}(?:[:.]\d{2})?$""")
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        val WEB_REMIX = ClientProfile(
            key = "WEB_REMIX",
            clientName = "WEB_REMIX",
            clientVersion = "1.20260707.12.00",
            clientId = "67",
            userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0",
            apiBaseUrl = API_MUSIC,
            origin = "https://music.youtube.com",
            referer = "https://music.youtube.com/",
        )

        val VISIONOS = ClientProfile(
            key = "VISIONOS@1.03",
            clientName = "VISIONOS",
            clientVersion = "1.03",
            clientId = "101",
            userAgent = "com.google.visionosyoutube/1.03 (RealityDevice17,1; U; CPU visionOS 26_6_1 like Mac OS X; en_US) gzip",
            apiBaseUrl = API_YOUTUBEI,
            osName = "visionOS",
            osVersion = "26.6.1",
            deviceMake = "Apple",
            deviceModel = "RealityDevice17,1",
        )

        val VISIONOS_1_02 = ClientProfile(
            key = "VISIONOS@1.02",
            clientName = "VISIONOS",
            clientVersion = "1.02",
            clientId = "101",
            userAgent = "com.google.visionosyoutube/1.02 (RealityDevice14,1; U; CPU visionOS 26_6_1 like Mac OS X; en_US) gzip",
            apiBaseUrl = API_YOUTUBEI,
            osName = "visionOS",
            osVersion = "26.6.1",
            deviceMake = "Apple",
            deviceModel = "RealityDevice14,1",
        )

        val ANDROID_VR_1_65_10 = ClientProfile(
            key = "ANDROID_VR@1.65.10",
            clientName = "ANDROID_VR",
            clientVersion = "1.65.10",
            clientId = "28",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            apiBaseUrl = API_YOUTUBEI,
            osName = "Android",
            osVersion = "12L",
            deviceMake = "Oculus",
            deviceModel = "Quest 3",
            androidSdkVersion = 32,
        )

        val ANDROID_VR_1_61_48 = ClientProfile(
            key = "ANDROID_VR@1.61.48",
            clientName = "ANDROID_VR",
            clientVersion = "1.61.48",
            clientId = "28",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.61.48 (Linux; U; Android 12; en_US; Quest 3; Build/SQ3A.220605.009.A1; Cronet/132.0.6808.3)",
            apiBaseUrl = API_YOUTUBEI,
            osName = "Android",
            osVersion = "12",
            deviceMake = "Oculus",
            deviceModel = "Quest 3",
            androidSdkVersion = 32,
        )

        val IOS = ClientProfile(
            key = "IOS@21.26.4",
            clientName = "IOS",
            clientVersion = "21.26.4",
            clientId = "5",
            userAgent = "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2;)",
            apiBaseUrl = API_YOUTUBEI,
            osName = "iPhone",
            osVersion = "18.3.2.22D82",
            deviceMake = "Apple",
            deviceModel = "iPhone16,2",
        )

        val TVHTML5_SIMPLY = ClientProfile(
            key = "TVHTML5_SIMPLY@1.0",
            clientName = "TVHTML5_SIMPLY",
            clientVersion = "1.0",
            clientId = "75",
            userAgent = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version",
            apiBaseUrl = API_WWW,
            origin = "https://www.youtube.com",
            referer = "https://www.youtube.com/tv",
        )

        val ANDROID_VR_NO_AUTH = ClientProfile(
            key = "ANDROID_VR@1.37",
            clientName = "ANDROID_VR",
            clientVersion = "1.37",
            clientId = "28",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.37 (Linux; U; Android 12; en_US; Quest 3; Build/SQ3A.220605.009.A1; Cronet/107.0.5284.2)",
            apiBaseUrl = API_YOUTUBEI,
            osName = "Android",
            osVersion = "12",
            deviceMake = "Oculus",
            deviceModel = "Quest 3",
            androidSdkVersion = 32,
        )

        val DEFAULT_STREAM_CLIENTS: List<ClientProfile> = listOf(
            VISIONOS,
            VISIONOS_1_02,
            ANDROID_VR_1_61_48,
            ANDROID_VR_NO_AUTH,
            IOS,
            ANDROID_VR_1_65_10,
        )

        fun defaultApiClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        fun defaultProbeClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }
}
