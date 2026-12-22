package io.github.axtraplugins.ryzumi.spotify.spotify

import io.github.axtraplugins.ryzumi.spotify.config.SpotifyConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Spotify Web Player internal GraphQL client (`https://api-partner.spotify.com/pathfinder/v2/query`).
 *
 * Unlike `api.spotify.com/v1` (which immediately returns HTTP 429 for Web Player tokens),
 * Pathfinder v2 is the actual endpoint used by `open.spotify.com` and works cleanly with both
 * anonymous and `sp_dc` cookie-authenticated Web Player tokens.
 *
 * Persisted query `sha256Hash` values are seeded with verified live hashes and automatically
 * refreshed from `open.spotify.com`'s JS bundles if Spotify ever returns `PersistedQueryNotFound`.
 */
class SpotifyPathfinderClient(
    private val config: SpotifyConfig,
    private val http: OkHttpClient,
    private val auth: SpotifyAuthManager,
) {
    private val hashCache = ConcurrentHashMap<String, String>(DEFAULT_HASHES)

    @Volatile
    private var lastHashRefreshMs: Long = 0L

    fun clearSession() {
        lastHashRefreshMs = 0L
    }

    @Throws(IOException::class)
    fun search(operationName: String, query: String, limit: Int = 25, offset: Int = 0): JSONObject {
        val vars = JSONObject().apply {
            put("searchTerm", query)
            put("offset", offset.coerceAtLeast(0))
            put("limit", limit.coerceIn(1, 50))
            put("numberOfTopResults", 5)
            put("includeAudiobooks", false)
            put("includeArtistHasConcertsField", false)
            put("includePreReleases", false)
        }
        return query(operationName, vars)
    }

    @Throws(IOException::class)
    fun getTrack(trackId: String): JSONObject {
        val vars = JSONObject().apply {
            put("uri", "spotify:track:$trackId")
        }
        return query(OP_GET_TRACK, vars)
    }

    @Throws(IOException::class)
    fun getAlbum(albumId: String, offset: Int = 0, limit: Int = 50): JSONObject {
        val vars = JSONObject().apply {
            put("uri", "spotify:album:$albumId")
            put("locale", config.languageCode)
            put("offset", offset.coerceAtLeast(0))
            put("limit", limit.coerceIn(1, 100))
        }
        return query(OP_GET_ALBUM, vars)
    }

    @Throws(IOException::class)
    fun fetchPlaylist(playlistId: String, offset: Int = 0, limit: Int = 100): JSONObject {
        val vars = JSONObject().apply {
            put("uri", "spotify:playlist:$playlistId")
            put("offset", offset.coerceAtLeast(0))
            put("limit", limit.coerceIn(1, 100))
            put("enableWatchFeedEntrypoint", false)
        }
        return query(OP_FETCH_PLAYLIST, vars)
    }

    @Throws(IOException::class)
    fun queryArtistOverview(artistId: String): JSONObject {
        val vars = JSONObject().apply {
            put("uri", "spotify:artist:$artistId")
            put("locale", config.languageCode)
        }
        return query(OP_ARTIST_OVERVIEW, vars)
    }

    @Throws(IOException::class)
    fun fetchLibraryTracks(offset: Int = 0, limit: Int = 50): JSONObject {
        val vars = JSONObject().apply {
            put("offset", offset.coerceAtLeast(0))
            put("limit", limit.coerceIn(1, 100))
        }
        return query(OP_FETCH_LIBRARY_TRACKS, vars)
    }

    @Throws(IOException::class)
    fun fetchProfileAttributes(): JSONObject = query(OP_PROFILE_ATTRIBUTES, JSONObject())

    @Throws(IOException::class)
    fun fetchLibraryV3(limit: Int = 50, offset: Int = 0): JSONObject {
        val vars = JSONObject().apply {
            put("filters", org.json.JSONArray())
            put("order", JSONObject.NULL)
            put("textFilter", "")
            put("features", org.json.JSONArray().put("LIKED_SONGS").put("YOUR_EPISODES"))
            put("limit", limit.coerceIn(1, 50))
            put("offset", offset.coerceAtLeast(0))
            put("flatten", false)
            put("expandedFolders", org.json.JSONArray())
            put("folderUri", JSONObject.NULL)
            put("includeFoldersWhenFlattening", true)
        }
        return query(OP_LIBRARY_V3, vars)
    }

    @Throws(IOException::class)
    fun query(
        operationName: String,
        variables: JSONObject,
        allowRetryOn401: Boolean = true,
        allowHashRefresh: Boolean = true,
    ): JSONObject {
        val hash = hashCache[operationName]
            ?: run {
                refreshHashesFromWebPlayer()
                hashCache[operationName]
            }
            ?: throw IOException("No Pathfinder persisted query hash for $operationName")

        val accessToken = auth.getAccessToken()
        val clientToken = auth.getClientToken(accessToken.clientId)

        val body = JSONObject().apply {
            put("operationName", operationName)
            put("variables", variables)
            put(
                "extensions",
                JSONObject().apply {
                    put(
                        "persistedQuery",
                        JSONObject().apply {
                            put("version", 1)
                            put("sha256Hash", hash)
                        },
                    )
                },
            )
        }

        val reqBuilder = Request.Builder()
            .url(PATHFINDER_URL)
            .header("Authorization", "Bearer ${accessToken.token}")
            .header("Accept", "application/json")
            .header("Accept-Language", "${config.languageCode},en;q=0.9")
            .header("App-Platform", "WebPlayer")
            .header("Spotify-App-Version", SpotifyAuthManager.WEB_PLAYER_VERSION)
            .header("User-Agent", SpotifyAuthManager.WEB_USER_AGENT)
            .header("Origin", "https://open.spotify.com")
            .header("Referer", "https://open.spotify.com/")
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))

        if (!clientToken.isNullOrBlank()) {
            reqBuilder.header("Client-Token", clientToken)
        }

        http.newCall(reqBuilder.build()).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (response.code == 401 && allowRetryOn401) {
                auth.getAccessToken(forceRefresh = true)
                return query(operationName, variables, allowRetryOn401 = false, allowHashRefresh = allowHashRefresh)
            }
            if (!response.isSuccessful) {
                throw IOException("Spotify Pathfinder HTTP ${response.code} on $operationName: ${raw.take(200)}")
            }
            val json = try {
                JSONObject(raw)
            } catch (e: Exception) {
                throw IOException("Invalid JSON from Spotify Pathfinder on $operationName", e)
            }

            // Detect stale persistedQuery hash and auto-refresh from open.spotify.com JS bundles
            val errors = json.optJSONArray("errors")
            if (errors != null && errors.length() > 0 && allowHashRefresh) {
                val msg = errors.optJSONObject(0)?.optString("message").orEmpty()
                if (msg.contains("PersistedQueryNotFound", ignoreCase = true)) {
                    if (refreshHashesFromWebPlayer()) {
                        return query(operationName, variables, allowRetryOn401 = allowRetryOn401, allowHashRefresh = false)
                    }
                }
            }
            return json
        }
    }

    /**
     * Fetches `open.spotify.com` HTML, locates the current `web-player.<hash>.js` and
     * `xpui-routes-search.<hash>.js` chunks, and extracts all `"<op>","query","<sha256>"` pairs.
     */
    @Synchronized
    private fun refreshHashesFromWebPlayer(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastHashRefreshMs < HASH_REFRESH_COOLDOWN_MS) return false
        lastHashRefreshMs = now

        return runCatching {
            val html = fetchText("https://open.spotify.com/") ?: return@runCatching false
            val mainJsUrl = MAIN_BUNDLE_REGEX.find(html)?.value ?: return@runCatching false
            val mainJs = fetchText(mainJsUrl) ?: return@runCatching false
            var found = extractHashesIntoCache(mainJs)

            // Also locate and scan xpui-routes-search.<hash>.js for search* hashes
            val chunkId = SEARCH_CHUNK_ID_REGEX.find(mainJs)?.groupValues?.getOrNull(1)
            if (chunkId != null) {
                val chunkHash = Regex("""\b$chunkId:"([0-9a-f]{8})"""").find(mainJs)?.groupValues?.getOrNull(1)
                if (chunkHash != null) {
                    val searchJsUrl = "https://open.spotifycdn.com/cdn/build/web-player/xpui-routes-search.$chunkHash.js"
                    fetchText(searchJsUrl)?.let { searchJs ->
                        found += extractHashesIntoCache(searchJs)
                    }
                }
            }
            found > 0
        }.getOrDefault(false)
    }

    private fun extractHashesIntoCache(js: String): Int {
        var count = 0
        for (match in HASH_ENTRY_REGEX.findAll(js)) {
            val op = match.groupValues[1]
            val hash = match.groupValues[2]
            if (op.isNotBlank() && hash.length == 64) {
                hashCache[op] = hash
                count++
            }
        }
        return count
    }

    private fun fetchText(url: String): String? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", SpotifyAuthManager.WEB_USER_AGENT)
            .get()
            .build()
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) null else resp.body?.string()
        }
    }

    companion object {
        private const val PATHFINDER_URL = "https://api-partner.spotify.com/pathfinder/v2/query"
        private const val HASH_REFRESH_COOLDOWN_MS = 5 * 60 * 1000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        const val OP_SEARCH_TRACKS = "searchTracks"
        const val OP_SEARCH_ARTISTS = "searchArtists"
        const val OP_SEARCH_ALBUMS = "searchAlbums"
        const val OP_SEARCH_PLAYLISTS = "searchPlaylists"
        const val OP_GET_TRACK = "getTrack"
        const val OP_GET_ALBUM = "getAlbum"
        const val OP_FETCH_PLAYLIST = "fetchPlaylist"
        const val OP_ARTIST_OVERVIEW = "queryArtistOverview"
        const val OP_FETCH_LIBRARY_TRACKS = "fetchLibraryTracks"
        const val OP_PROFILE_ATTRIBUTES = "profileAttributes"
        const val OP_LIBRARY_V3 = "libraryV3"

        private val MAIN_BUNDLE_REGEX = Regex(
            """https://open\.spotifycdn\.com/cdn/build/web-player/web-player\.[0-9a-f]+\.js""",
        )
        private val SEARCH_CHUNK_ID_REGEX = Regex("""(\d+):"xpui-routes-search"""")
        private val HASH_ENTRY_REGEX = Regex(""""([A-Za-z0-9_]+)","query","([0-9a-f]{64})"""")

        private val DEFAULT_HASHES: Map<String, String> = mapOf(
            OP_SEARCH_TRACKS to "b02683192a98dde7966b5e6655a79eeb62713eab703eda9902c932818dd52751",
            OP_SEARCH_ARTISTS to "7bf95d754fdbe32c8b161fbbe54d1ae50974900df4dce4c8f1afcbcad153224d",
            OP_SEARCH_ALBUMS to "202cb3305e31e5a0767ba7925f28bd728cf8f8b0217e6da43909056071cd70e9",
            OP_SEARCH_PLAYLISTS to "d520014e748f9ea44f7707d8df1819867ac1205e8b7f3e28f22fe5fc858921b1",
            OP_GET_TRACK to "e7b1bf4e95cb3d733d48b442f93006e9712fd504e8b88d7a82e6e3bac9306a6b",
            OP_GET_ALBUM to "0b6ce3511e1b02e4a40fa95440f992acbe85080eb308af9194322d708fc1914f",
            OP_FETCH_PLAYLIST to "9d10e82a075b6d371a5a8161fc8b1b802ca55971d52bb79d127a0251a432c57e",
            OP_ARTIST_OVERVIEW to "eafb1620d783ece118e72fbfede2b0064483e029d3c1aafafa1c2de0e25a89e7",
            OP_FETCH_LIBRARY_TRACKS to "087278b20b743578a6262c2b0b4bcd20d879c503cc359a2285baf083ef944240",
        )
    }
}
