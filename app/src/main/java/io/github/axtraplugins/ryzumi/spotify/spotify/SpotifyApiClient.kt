package io.github.axtraplugins.ryzumi.spotify.spotify

import io.github.axtraplugins.ryzumi.spotify.config.SpotifyConfig
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Lightweight Spotify HTTP client built on OkHttp + org.json.
 *
 * Uses Spotify Web API (`api.spotify.com/v1`) backed by Web Player Bearer tokens (anonymous or
 * `sp_dc` cookie-authenticated) or optional Client Credentials, plus:
 * - `open.spotify.com/embed/{type}/{id}` (`__NEXT_DATA__`) fallback for public items
 * - `spclient.wg.spotify.com/color-lyrics/v2/track/{id}` for Spotify native synced lyrics
 * - `lrclib.net/api/get` fallback for synced LRC lyrics without login
 */
class SpotifyApiClient(
    private val config: SpotifyConfig,
    private val http: OkHttpClient = defaultHttpClient(),
    val auth: SpotifyAuthManager = SpotifyAuthManager(config, http),
    val pathfinder: SpotifyPathfinderClient = SpotifyPathfinderClient(config, http, auth),
) {
    fun clearSession() {
        auth.clearSession()
        pathfinder.clearSession()
    }

    /**
     * Returns true when requests should go through Spotify's internal Pathfinder v2 GraphQL API
     * (`api-partner.spotify.com/pathfinder/v2/query`) instead of `api.spotify.com/v1`, which
     * returns HTTP 429 for Web Player tokens.
     */
    fun shouldUsePathfinder(): Boolean {
        val token = runCatching { auth.getAccessToken() }.getOrNull() ?: return true
        return token.mode != SpotifyAuthManager.AuthMode.CLIENT_CREDENTIALS
    }

    @Throws(IOException::class)
    fun search(
        query: String,
        type: String,
        limit: Int = 20,
        offset: Int = 0,
    ): JSONObject {
        val url = "$API_BASE/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("type", type)
            .addQueryParameter("limit", limit.coerceIn(1, 50).toString())
            .addQueryParameter("offset", offset.coerceAtLeast(0).toString())
            .addQueryParameter("market", marketCode())
            .build()
            .toString()
        return getApiJson(url)
    }

    @Throws(IOException::class)
    fun getTrack(trackId: String): JSONObject {
        val url = "$API_BASE/tracks/$trackId".toHttpUrl().newBuilder()
            .addQueryParameter("market", marketCode())
            .build()
            .toString()
        return getApiJson(url)
    }

    @Throws(IOException::class)
    fun getAlbum(albumId: String): JSONObject {
        val url = "$API_BASE/albums/$albumId".toHttpUrl().newBuilder()
            .addQueryParameter("market", marketCode())
            .build()
            .toString()
        return getApiJson(url)
    }

    @Throws(IOException::class)
    fun getAlbumTracks(albumId: String, offset: Int = 0, limit: Int = 50): JSONObject {
        val url = "$API_BASE/albums/$albumId/tracks".toHttpUrl().newBuilder()
            .addQueryParameter("market", marketCode())
            .addQueryParameter("limit", limit.coerceIn(1, 50).toString())
            .addQueryParameter("offset", offset.coerceAtLeast(0).toString())
            .build()
            .toString()
        return getApiJson(url)
    }

    @Throws(IOException::class)
    fun getArtist(artistId: String): JSONObject =
        getApiJson("$API_BASE/artists/$artistId")

    @Throws(IOException::class)
    fun getArtistTopTracks(artistId: String): JSONObject {
        val url = "$API_BASE/artists/$artistId/top-tracks".toHttpUrl().newBuilder()
            .addQueryParameter("market", marketCode())
            .build()
            .toString()
        return getApiJson(url)
    }

    @Throws(IOException::class)
    fun getArtistAlbums(artistId: String, limit: Int = 30): JSONObject {
        val url = "$API_BASE/artists/$artistId/albums".toHttpUrl().newBuilder()
            .addQueryParameter("include_groups", "album,single")
            .addQueryParameter("market", marketCode())
            .addQueryParameter("limit", limit.coerceIn(1, 50).toString())
            .build()
            .toString()
        return getApiJson(url)
    }

    @Throws(IOException::class)
    fun getArtistRelatedArtists(artistId: String): JSONObject =
        getApiJson("$API_BASE/artists/$artistId/related-artists")

    @Throws(IOException::class)
    fun getPlaylist(playlistId: String): JSONObject {
        val url = "$API_BASE/playlists/$playlistId".toHttpUrl().newBuilder()
            .addQueryParameter("market", marketCode())
            .addQueryParameter("additional_types", "track")
            .build()
            .toString()
        return getApiJson(url)
    }

    @Throws(IOException::class)
    fun getPlaylistTracks(playlistId: String, offset: Int = 0, limit: Int = 100): JSONObject {
        val url = "$API_BASE/playlists/$playlistId/tracks".toHttpUrl().newBuilder()
            .addQueryParameter("market", marketCode())
            .addQueryParameter("additional_types", "track")
            .addQueryParameter("limit", limit.coerceIn(1, 100).toString())
            .addQueryParameter("offset", offset.coerceAtLeast(0).toString())
            .build()
            .toString()
        return getApiJson(url)
    }

    @Throws(IOException::class)
    fun getRecommendations(seedTrackId: String, limit: Int = 25): JSONObject {
        val url = "$API_BASE/recommendations".toHttpUrl().newBuilder()
            .addQueryParameter("seed_tracks", seedTrackId)
            .addQueryParameter("limit", limit.coerceIn(1, 100).toString())
            .addQueryParameter("market", marketCode())
            .build()
            .toString()
        return getApiJson(url)
    }

    /**
     * Resolves Spotify's native Song Radio playlist ID for a seed track via
     * `spclient.wg.spotify.com/inspiredby-mix/v2/seed_to_playlist`.
     */
    fun getTrackRadioPlaylistId(trackId: String): String? {
        val token = runCatching { auth.getAccessToken() }.getOrNull() ?: return null
        if (token.mode == io.github.axtraplugins.ryzumi.spotify.spotify.SpotifyAuthManager.AuthMode.CLIENT_CREDENTIALS) {
            return null
        }

        val url = "$SPCLIENT_BASE/inspiredby-mix/v2/seed_to_playlist/spotify:track:$trackId"
            .toHttpUrl()
            .newBuilder()
            .addQueryParameter("response-format", "json")
            .build()

        val reqBuilder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${token.token}")
            .header("App-Platform", "WebPlayer")
            .header("Spotify-App-Version", SpotifyAuthManager.WEB_PLAYER_VERSION)
            .header("User-Agent", SpotifyAuthManager.WEB_USER_AGENT)
            .header("Accept", "application/json")
            .header("Origin", "https://open.spotify.com")
            .header("Referer", "https://open.spotify.com/")
            .get()

        auth.getClientToken(token.clientId)?.let { ct ->
            reqBuilder.header("Client-Token", ct)
        }

        return runCatching {
            http.newCall(reqBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val raw = response.body?.string().orEmpty()
                if (raw.isBlank()) return@use null
                io.github.axtraplugins.ryzumi.spotify.parser.SpotifyParsers.parseSeedToPlaylistId(JSONObject(raw))
            }
        }.getOrNull()
    }

    @Throws(IOException::class)
    fun getLikedSongs(offset: Int = 0, limit: Int = 50): JSONObject {
        val url = "$API_BASE/me/tracks".toHttpUrl().newBuilder()
            .addQueryParameter("market", marketCode())
            .addQueryParameter("limit", limit.coerceIn(1, 50).toString())
            .addQueryParameter("offset", offset.coerceAtLeast(0).toString())
            .build()
            .toString()
        return getApiJson(url)
    }

    @Throws(IOException::class)
    fun getRecentlyPlayed(limit: Int = 50): JSONObject {
        val url = "$API_BASE/me/player/recently-played".toHttpUrl().newBuilder()
            .addQueryParameter("limit", limit.coerceIn(1, 50).toString())
            .build()
            .toString()
        return getApiJson(url)
    }

    @Throws(IOException::class)
    fun getTopTracks(limit: Int = 50, timeRange: String = "short_term"): JSONObject {
        val url = "$API_BASE/me/top/tracks".toHttpUrl().newBuilder()
            .addQueryParameter("limit", limit.coerceIn(1, 50).toString())
            .addQueryParameter("time_range", timeRange)
            .build()
            .toString()
        return getApiJson(url)
    }

    @Throws(IOException::class)
    fun getCurrentUserProfile(): JSONObject = getApiJson("$API_BASE/me")

    @Throws(IOException::class)
    fun getSavedAlbums(limit: Int = 50, offset: Int = 0): JSONObject {
        val url = "$API_BASE/me/albums".toHttpUrl().newBuilder()
            .addQueryParameter("market", marketCode())
            .addQueryParameter("limit", limit.coerceIn(1, 50).toString())
            .addQueryParameter("offset", offset.coerceAtLeast(0).toString())
            .build()
            .toString()
        return getApiJson(url)
    }

    @Throws(IOException::class)
    fun getUserPlaylists(limit: Int = 50, offset: Int = 0): JSONObject {
        val url = "$API_BASE/me/playlists".toHttpUrl().newBuilder()
            .addQueryParameter("limit", limit.coerceIn(1, 50).toString())
            .addQueryParameter("offset", offset.coerceAtLeast(0).toString())
            .build()
            .toString()
        return getApiJson(url)
    }

    @Throws(IOException::class)
    fun getNewReleases(limit: Int = 20): JSONObject {
        val url = "$API_BASE/browse/new-releases".toHttpUrl().newBuilder()
            .addQueryParameter("limit", limit.coerceIn(1, 50).toString())
            .build()
            .toString()
        return getApiJson(url)
    }

    /**
     * Fetches Spotify's native synced lyrics via `spclient.wg.spotify.com/color-lyrics/v2`.
     * Requires a user-authenticated (`sp_dc` cookie) Web Player token.
     */
    fun getColorLyrics(trackId: String): JSONObject? {
        val token = runCatching { auth.getAccessToken() }.getOrNull() ?: return null
        if (token.isAnonymous) return null

        val url = "$SPCLIENT_BASE/color-lyrics/v2/track/$trackId".toHttpUrl().newBuilder()
            .addQueryParameter("format", "json")
            .addQueryParameter("vocalRemoval", "false")
            .addQueryParameter("market", "from_token")
            .build()

        val reqBuilder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${token.token}")
            .header("App-Platform", "WebPlayer")
            .header("Spotify-App-Version", SpotifyAuthManager.WEB_PLAYER_VERSION)
            .header("User-Agent", SpotifyAuthManager.WEB_USER_AGENT)
            .header("Accept", "application/json")
            .header("Origin", "https://open.spotify.com")
            .header("Referer", "https://open.spotify.com/")
            .get()

        auth.getClientToken(token.clientId)?.let { ct ->
            reqBuilder.header("Client-Token", ct)
        }

        return runCatching {
            http.newCall(reqBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val raw = response.body?.string().orEmpty()
                if (raw.isBlank()) null else JSONObject(raw)
            }
        }.getOrNull()
    }

    /**
     * Fetches synced or plain lyrics from LRCLIB (`lrclib.net`) as a zero-auth fallback.
     */
    fun getLrcLibLyrics(
        trackName: String,
        artistName: String,
        albumName: String? = null,
        durationSec: Int? = null,
    ): JSONObject? {
        val urlBuilder = "https://lrclib.net/api/get".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", trackName)
            .addQueryParameter("artist_name", artistName)
        if (!albumName.isNullOrBlank()) {
            urlBuilder.addQueryParameter("album_name", albumName)
        }
        if (durationSec != null && durationSec > 0) {
            urlBuilder.addQueryParameter("duration", durationSec.toString())
        }
        val req = Request.Builder()
            .url(urlBuilder.build())
            .header("User-Agent", "AxtraSpotifyPlugin/1.0 (https://github.com/fahrez182/axtra-network)")
            .header("Accept", "application/json")
            .get()
            .build()

        return runCatching {
            http.newCall(req).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val raw = response.body?.string().orEmpty()
                if (raw.isBlank()) null else JSONObject(raw)
            }
        }.getOrNull()
    }

    /**
     * Fetches the public Spotify Embed page (`open.spotify.com/embed/{type}/{id}`) and extracts
     * its `__NEXT_DATA__` entity JSON. Works without any API token for public tracks, albums,
     * playlists, and artists.
     */
    fun getEmbedEntity(type: String, id: String): JSONObject? {
        val req = Request.Builder()
            .url("https://open.spotify.com/embed/$type/$id")
            .header("User-Agent", SpotifyAuthManager.WEB_USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml")
            .header("Accept-Language", "${config.languageCode},en;q=0.9")
            .get()
            .build()

        return runCatching {
            http.newCall(req).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val html = response.body?.string().orEmpty()
                val nextData = SpotifyAuthManager.extractNextDataJson(html) ?: return@use null
                nextData.optJSONObject("props")
                    ?.optJSONObject("pageProps")
                    ?.optJSONObject("state")
                    ?.optJSONObject("data")
                    ?.optJSONObject("entity")
            }
        }.getOrNull()
    }

    /**
     * Resolves a `spotify.link` or `spoti.fi` short redirect URL to its final `open.spotify.com` URL.
     */
    fun resolveRedirectUrl(shortUrl: String): String? {
        val req = Request.Builder()
            .url(shortUrl)
            .header("User-Agent", SpotifyAuthManager.WEB_USER_AGENT)
            .get()
            .build()
        return runCatching {
            http.newCall(req).execute().use { response ->
                response.request.url.toString()
            }
        }.getOrNull()
    }

    @Throws(IOException::class)
    private fun getApiJson(url: String, allowRetryOn401: Boolean = true): JSONObject {
        val accessToken = auth.getAccessToken()
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${accessToken.token}")
            .header("Accept", "application/json")
            .header("Accept-Language", "${config.languageCode},en;q=0.9")
            .header("User-Agent", SpotifyAuthManager.WEB_USER_AGENT)
            .get()

        if (accessToken.mode != SpotifyAuthManager.AuthMode.CLIENT_CREDENTIALS) {
            reqBuilder.header("App-Platform", "WebPlayer")
            reqBuilder.header("Spotify-App-Version", SpotifyAuthManager.WEB_PLAYER_VERSION)
            auth.getClientToken(accessToken.clientId)?.let { ct ->
                reqBuilder.header("Client-Token", ct)
            }
        }

        http.newCall(reqBuilder.build()).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (response.code == 401 && allowRetryOn401) {
                auth.getAccessToken(forceRefresh = true)
                return getApiJson(url, allowRetryOn401 = false)
            }
            if (!response.isSuccessful) {
                throw IOException("Spotify API HTTP ${response.code}: ${raw.take(200)}")
            }
            return try {
                JSONObject(raw)
            } catch (e: Exception) {
                throw IOException("Invalid JSON from Spotify API", e)
            }
        }
    }

    private fun marketCode(): String =
        config.countryCode.uppercase().takeIf { it.length == 2 } ?: "US"

    companion object {
        private const val API_BASE = "https://api.spotify.com/v1"
        private const val SPCLIENT_BASE = "https://spclient.wg.spotify.com"

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .build()
    }
}
