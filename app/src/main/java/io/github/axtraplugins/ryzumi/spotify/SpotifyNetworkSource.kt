package io.github.axtraplugins.ryzumi.spotify

import android.content.Context
import frb.axtra.network.NetArtist
import frb.axtra.network.NetKind
import frb.axtra.network.NetLink
import frb.axtra.network.NetList
import frb.axtra.network.NetLyrics
import frb.axtra.network.NetResult
import frb.axtra.network.NetStream
import frb.axtra.network.NetTrack
import frb.axtra.network.NetUris
import frb.axtra.network.NetVideo
import frb.axtra.network.NetworkSource
import io.github.axtraplugins.ryzumi.spotify.config.SpotifyConfig
import io.github.axtraplugins.ryzumi.spotify.parser.SpotifyLinkParser
import io.github.axtraplugins.ryzumi.spotify.parser.SpotifyParsers
import io.github.axtraplugins.ryzumi.spotify.spotify.SpotifyApiClient
import io.github.axtraplugins.ryzumi.spotify.spotify.SpotifyPathfinderClient
import io.github.axtraplugins.ryzumi.spotify.stream.InnerTubeBridgeClient
import io.github.axtraplugins.ryzumi.spotify.stream.SpotifyStreamResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

class SpotifyNetworkSource(
    private val config: SpotifyConfig,
    val api: SpotifyApiClient = SpotifyApiClient(config),
    private val streamResolver: SpotifyStreamResolver = SpotifyStreamResolver(
        InnerTubeBridgeClient(config),
        config,
    ),
    private val appContext: Context? = null,
) : NetworkSource {

    private val trackCache = ConcurrentHashMap<String, SpotifyParsers.TrackExtras>()

    override suspend fun search(query: String, kind: NetKind): List<NetResult> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()

        // If the user pasted a Spotify URL/URI directly into the search bar, resolve it immediately.
        parseLinkWithRedirects(trimmed)?.let { parsedLink ->
            resolveLinkAsSearchResults(parsedLink, kind)?.let { return@withContext it }
        }

        if (api.shouldUsePathfinder()) {
            val op = when (kind) {
                NetKind.SONGS -> SpotifyPathfinderClient.OP_SEARCH_TRACKS
                NetKind.ARTISTS -> SpotifyPathfinderClient.OP_SEARCH_ARTISTS
                NetKind.ALBUMS -> SpotifyPathfinderClient.OP_SEARCH_ALBUMS
                NetKind.PLAYLISTS -> SpotifyPathfinderClient.OP_SEARCH_PLAYLISTS
            }
            val response = api.pathfinder.search(operationName = op, query = trimmed, limit = 25)
            val results = SpotifyParsers.parsePathfinderSearch(response, kind)
            if (kind == NetKind.SONGS) {
                results.filterIsInstance<NetResult.Song>().forEach { cacheTrack(it.track) }
            }
            return@withContext results
        }

        val type = when (kind) {
            NetKind.SONGS -> "track"
            NetKind.ARTISTS -> "artist"
            NetKind.ALBUMS -> "album"
            NetKind.PLAYLISTS -> "playlist"
        }
        val response = api.search(query = trimmed, type = type, limit = 25)
        val results = SpotifyParsers.parseSearch(response, kind)
        if (kind == NetKind.SONGS) {
            val items = response.optJSONObject("tracks")?.optJSONArray("items")
            if (items != null) {
                for (i in 0 until items.length()) {
                    val obj = items.optJSONObject(i) ?: continue
                    SpotifyParsers.parseTrackWithExtras(obj)?.let(::cacheTrackExtras)
                }
            }
        }
        results
    }

    override suspend fun playlist(id: String): NetList = withContext(Dispatchers.IO) {
        val cleanId = id.trim()
        if (cleanId.isEmpty()) throw IOException("Empty playlist id")

        // Special virtual playlist ID for the user's Liked Songs (requires sp_dc cookie)
        if (cleanId.equals(LIKED_PLAYLIST_ID, ignoreCase = true)) {
            return@withContext loadLikedSongsPlaylist()
        }

        val startedAt = System.currentTimeMillis()
        if (api.shouldUsePathfinder()) {
            val firstResponse = try {
                api.pathfinder.fetchPlaylist(cleanId, offset = 0, limit = 100)
            } catch (e: IOException) {
                val embed = api.getEmbedEntity("playlist", cleanId)
                if (embed != null) {
                    val list = SpotifyParsers.parseEmbedList(embed, cleanId, NetList.Kind.PLAYLIST)
                    list.tracks.forEach(::cacheTrack)
                    return@withContext list
                }
                throw e
            }

            val content = firstResponse.optJSONObject("data")
                ?.optJSONObject("playlistV2")
                ?.optJSONObject("content")
            val total = content?.optInt("totalCount", 0) ?: 0
            val firstCount = content?.optJSONArray("items")?.length() ?: 0
            val extraItems = mutableListOf<JSONObject>()

            var offset = firstCount
            while (
                offset < total &&
                offset < MAX_PLAYLIST_TRACKS &&
                System.currentTimeMillis() - startedAt < PLAYLIST_BUDGET_MS
            ) {
                val page = runCatching {
                    api.pathfinder.fetchPlaylist(cleanId, offset = offset, limit = 100)
                }.getOrNull() ?: break
                val items = page.optJSONObject("data")
                    ?.optJSONObject("playlistV2")
                    ?.optJSONObject("content")
                    ?.optJSONArray("items") ?: break
                if (items.length() == 0) break
                for (i in 0 until items.length()) {
                    items.optJSONObject(i)?.let(extraItems::add)
                }
                offset += items.length()
            }

            val list = SpotifyParsers.parsePathfinderPlaylist(firstResponse, extraItems)
            list.tracks.forEach(::cacheTrack)
            return@withContext list
        }

        // Official Web API (Client Credentials) path
        val firstResponse = try {
            api.getPlaylist(cleanId)
        } catch (e: IOException) {
            val embed = api.getEmbedEntity("playlist", cleanId)
            if (embed != null) {
                val list = SpotifyParsers.parseEmbedList(embed, cleanId, NetList.Kind.PLAYLIST)
                list.tracks.forEach(::cacheTrack)
                return@withContext list
            }
            throw e
        }

        val tracksObj = firstResponse.optJSONObject("tracks")
        val total = tracksObj?.optInt("total", 0) ?: 0
        val firstCount = tracksObj?.optJSONArray("items")?.length() ?: 0
        val extraItems = mutableListOf<JSONObject>()

        var offset = firstCount
        while (
            offset < total &&
            offset < MAX_PLAYLIST_TRACKS &&
            System.currentTimeMillis() - startedAt < PLAYLIST_BUDGET_MS
        ) {
            val page = runCatching { api.getPlaylistTracks(cleanId, offset = offset, limit = 100) }.getOrNull() ?: break
            val items = page.optJSONArray("items") ?: break
            if (items.length() == 0) break
            for (i in 0 until items.length()) {
                items.optJSONObject(i)?.let(extraItems::add)
            }
            offset += items.length()
        }

        val list = SpotifyParsers.parsePlaylist(firstResponse, extraItems)
        list.tracks.forEach(::cacheTrack)
        list
    }

    override suspend fun album(id: String): NetList = withContext(Dispatchers.IO) {
        val cleanId = id.trim()
        if (cleanId.isEmpty()) throw IOException("Empty album id")

        if (api.shouldUsePathfinder()) {
            val firstResponse = try {
                api.pathfinder.getAlbum(cleanId, offset = 0, limit = 50)
            } catch (e: IOException) {
                val embed = api.getEmbedEntity("album", cleanId)
                if (embed != null) {
                    val list = SpotifyParsers.parseEmbedList(embed, cleanId, NetList.Kind.ALBUM)
                    list.tracks.forEach(::cacheTrack)
                    return@withContext list
                }
                throw e
            }

            val tracksV2 = firstResponse.optJSONObject("data")
                ?.optJSONObject("albumUnion")
                ?.optJSONObject("tracksV2")
            val total = tracksV2?.optInt("totalCount", 0) ?: 0
            val firstCount = tracksV2?.optJSONArray("items")?.length() ?: 0
            val extraItems = mutableListOf<JSONObject>()

            var offset = firstCount
            while (offset < total && offset < MAX_ALBUM_TRACKS) {
                val page = runCatching {
                    api.pathfinder.getAlbum(cleanId, offset = offset, limit = 50)
                }.getOrNull() ?: break
                val items = page.optJSONObject("data")
                    ?.optJSONObject("albumUnion")
                    ?.optJSONObject("tracksV2")
                    ?.optJSONArray("items") ?: break
                if (items.length() == 0) break
                for (i in 0 until items.length()) {
                    items.optJSONObject(i)?.let(extraItems::add)
                }
                offset += items.length()
            }

            val list = SpotifyParsers.parsePathfinderAlbum(firstResponse, extraItems)
            list.tracks.forEach(::cacheTrack)
            return@withContext list
        }

        val firstResponse = try {
            api.getAlbum(cleanId)
        } catch (e: IOException) {
            val embed = api.getEmbedEntity("album", cleanId)
            if (embed != null) {
                val list = SpotifyParsers.parseEmbedList(embed, cleanId, NetList.Kind.ALBUM)
                list.tracks.forEach(::cacheTrack)
                return@withContext list
            }
            throw e
        }

        val tracksObj = firstResponse.optJSONObject("tracks")
        val total = tracksObj?.optInt("total", 0) ?: 0
        val firstCount = tracksObj?.optJSONArray("items")?.length() ?: 0
        val extraItems = mutableListOf<JSONObject>()

        var offset = firstCount
        while (offset < total && offset < MAX_ALBUM_TRACKS) {
            val page = runCatching { api.getAlbumTracks(cleanId, offset = offset, limit = 50) }.getOrNull() ?: break
            val items = page.optJSONArray("items") ?: break
            if (items.length() == 0) break
            for (i in 0 until items.length()) {
                items.optJSONObject(i)?.let(extraItems::add)
            }
            offset += items.length()
        }

        val list = SpotifyParsers.parseAlbum(firstResponse, extraItems)
        list.tracks.forEach(::cacheTrack)
        list
    }

    override suspend fun artist(id: String): NetArtist = withContext(Dispatchers.IO) {
        val cleanId = id.trim()
        if (cleanId.isEmpty()) throw IOException("Empty artist id")

        if (api.shouldUsePathfinder()) {
            val overview = api.pathfinder.queryArtistOverview(cleanId)
            val artist = SpotifyParsers.parsePathfinderArtist(overview, cleanId)
            artist.songs.forEach(::cacheTrack)
            return@withContext artist
        }

        val artistJson = api.getArtist(cleanId)
        val topTracksJson = runCatching { api.getArtistTopTracks(cleanId) }.getOrNull()
        val albumsJson = runCatching { api.getArtistAlbums(cleanId) }.getOrNull()
        val relatedJson = runCatching { api.getArtistRelatedArtists(cleanId) }.getOrNull()
        val artist = SpotifyParsers.parseArtist(artistJson, topTracksJson, albumsJson, relatedJson)
        artist.songs.forEach(::cacheTrack)
        artist
    }

    override suspend fun song(uri: String): NetTrack = withContext(Dispatchers.IO) {
        val trackId = requireTrackId(uri)
        loadTrackExtras(trackId).track
    }

    override suspend fun similar(uri: String): List<NetTrack> = withContext(Dispatchers.IO) {
        val trackId = requireTrackId(uri)
        val seedTrack = runCatching { loadTrackExtras(trackId).track }.getOrNull() ?: return@withContext emptyList()
        val out = mutableListOf<NetTrack>()
        val seen = hashSetOf(seedTrack.uri)

        if (!api.shouldUsePathfinder()) {
            val recTracks = runCatching {
                val resp = api.getRecommendations(seedTrackId = trackId, limit = 25)
                SpotifyParsers.parseTrackList(resp, "tracks")
            }.getOrDefault(emptyList())
            if (recTracks.isNotEmpty()) {
                recTracks.forEach(::cacheTrack)
                return@withContext recTracks.filterNot { it.uri == uri }
            }
        }

        // Artist top tracks via Pathfinder or REST
        seedTrack.artistId?.let { artId ->
            runCatching { artist(artId).songs }.getOrDefault(emptyList()).forEach { t ->
                if (seen.add(t.uri)) {
                    cacheTrack(t)
                    out += t
                }
            }
        }

        // Supplement with search for the artist/track
        val query = seedTrack.artist?.takeIf { it.isNotBlank() } ?: seedTrack.title
        runCatching {
            search(query, NetKind.SONGS).filterIsInstance<NetResult.Song>().map { it.track }
        }.getOrDefault(emptyList()).forEach { t ->
            if (seen.add(t.uri)) {
                cacheTrack(t)
                out += t
            }
        }
        out
    }

    override suspend fun stream(uri: String): NetStream = withContext(Dispatchers.IO) {
        val trackId = requireTrackId(uri)
        val extras = loadTrackExtras(trackId)
        streamResolver.resolveAudio(
            trackId = trackId,
            track = extras.track,
            isrc = extras.isrc,
            previewUrl = extras.previewUrl,
        )
    }

    override suspend fun link(text: String): NetLink? = withContext(Dispatchers.IO) {
        parseLinkWithRedirects(text)
    }

    override suspend fun lyrics(uri: String): NetLyrics? = withContext(Dispatchers.IO) {
        val trackId = requireTrackId(uri)

        // 1. Try Spotify native synced color-lyrics when authenticated with sp_dc cookie
        if (config.preferSpotifyLyrics && api.auth.hasSpDcCookie()) {
            val nativeLyrics = runCatching {
                api.getColorLyrics(trackId)?.let(SpotifyParsers::parseColorLyrics)
            }.getOrNull()
            if (nativeLyrics != null) return@withContext nativeLyrics
        }

        // 2. Fallback to LRCLIB (works without login and provides synced LRC)
        val track = runCatching { loadTrackExtras(trackId).track }.getOrNull() ?: return@withContext null
        val artist = track.artist?.substringBefore(',')?.trim().orEmpty()
        if (artist.isBlank()) return@withContext null
        val durationSec = (track.durationMs / 1000L).toInt().takeIf { it > 0 }

        runCatching {
            api.getLrcLibLyrics(
                trackName = track.title,
                artistName = artist,
                albumName = track.album,
                durationSec = durationSec,
            )?.let(SpotifyParsers::parseLrcLibLyrics)
        }.getOrNull()
    }

    override suspend fun video(uri: String, maxHeight: Int): NetVideo? = withContext(Dispatchers.IO) {
        val trackId = requireTrackId(uri)
        val extras = runCatching { loadTrackExtras(trackId) }.getOrNull() ?: return@withContext null
        streamResolver.resolveVideo(trackId = trackId, track = extras.track, maxHeight = maxHeight)
    }

    override suspend fun find(song: NetTrack): List<NetTrack>? = withContext(Dispatchers.IO) {
        val isrc = SpotifyParsers.normalizeIsrc(song.isrc) ?: return@withContext null
        val hits = runCatching {
            search("isrc:$isrc", NetKind.SONGS)
                .filterIsInstance<NetResult.Song>()
                .map { it.track }
        }.getOrDefault(emptyList())
        if (hits.isEmpty()) return@withContext null

        val ordered = hits.sortedWith(
            compareByDescending<NetTrack> { it.isrc.equals(isrc, ignoreCase = true) }
                .thenBy {
                    if (song.durationMs > 0L && it.durationMs > 0L) {
                        kotlin.math.abs(it.durationMs - song.durationMs)
                    } else {
                        Long.MAX_VALUE
                    }
                },
        )
        ordered.forEach(::cacheTrack)
        ordered
    }

    override suspend fun feed(): List<NetTrack> = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        val seen = HashSet<String>()
        val out = mutableListOf<NetTrack>()

        fun addUnique(tracks: List<NetTrack>) {
            for (t in tracks) {
                if (out.size >= MAX_FEED_TRACKS) break
                if (seen.add(t.uri)) {
                    cacheTrack(t)
                    out += t
                }
            }
        }

        // 1. Authenticated user's Liked Songs via Pathfinder fetchLibraryTracks (zero 429)
        if (api.auth.hasSpDcCookie() && api.shouldUsePathfinder()) {
            runCatching {
                val page = api.pathfinder.fetchLibraryTracks(offset = 0, limit = 50)
                SpotifyParsers.parsePathfinderLibraryTracksPage(page).first
            }.getOrNull()?.let(::addUnique)
        }

        // 2. Popular / Global Hits playlist via Pathfinder (works both logged-in and anonymous)
        if (out.size < 30 && System.currentTimeMillis() - startedAt < FEED_BUDGET_MS) {
            runCatching {
                playlist(GLOBAL_TOP_HITS_PLAYLIST_ID).tracks
            }.getOrNull()?.let(::addUnique)
        }

        // 3. Fallback search if still empty
        if (out.isEmpty()) {
            runCatching {
                search("Top Hits", NetKind.SONGS)
                    .filterIsInstance<NetResult.Song>()
                    .map { it.track }
            }.getOrNull()?.let(::addUnique)
        }

        out
    }

    override suspend fun exportSettings(): String? = config.exportNonAuthSettingsJson()

    override suspend fun importSettings(settings: String) {
        config.importNonAuthSettingsJson(settings)
        clearCaches()
    }

    fun clearCaches() {
        trackCache.clear()
        streamResolver.clearCache()
        api.clearSession()
    }

    private fun loadLikedSongsPlaylist(): NetList {
        if (!api.auth.hasSpDcCookie()) {
            throw IOException("Save a Spotify sp_dc cookie in Settings to access Liked Songs.")
        }
        val startedAt = System.currentTimeMillis()
        val tracks = mutableListOf<NetTrack>()
        var offset = 0
        while (
            offset < MAX_PLAYLIST_TRACKS &&
            System.currentTimeMillis() - startedAt < PLAYLIST_BUDGET_MS
        ) {
            val (parsed, total) = if (api.shouldUsePathfinder()) {
                val page = api.pathfinder.fetchLibraryTracks(offset = offset, limit = 50)
                SpotifyParsers.parsePathfinderLibraryTracksPage(page)
            } else {
                val page = api.getLikedSongs(offset = offset, limit = 50)
                SpotifyParsers.parseSavedTracksPage(page) to page.optInt("total", 0)
            }
            if (parsed.isEmpty()) break
            parsed.forEach(::cacheTrack)
            tracks.addAll(parsed)
            offset += parsed.size
            if (total > 0 && offset >= total) break
        }
        return NetList(
            id = LIKED_PLAYLIST_ID,
            title = "Liked Songs",
            author = "Spotify",
            tracks = tracks,
            kind = NetList.Kind.PLAYLIST,
        )
    }

    private fun loadTrackExtras(trackId: String): SpotifyParsers.TrackExtras {
        trackCache[trackId]?.let { return it }

        val fromPrimary = runCatching {
            if (api.shouldUsePathfinder()) {
                val json = api.pathfinder.getTrack(trackId)
                SpotifyParsers.parsePathfinderTrack(json)
            } else {
                val json = api.getTrack(trackId)
                SpotifyParsers.parseTrackWithExtras(json)
            }
        }.getOrNull()
        if (fromPrimary != null) {
            cacheTrackExtras(fromPrimary)
            return fromPrimary
        }

        val fromEmbed = runCatching {
            val entity = api.getEmbedEntity("track", trackId)
            entity?.let { SpotifyParsers.parseEmbedTrack(it, trackId) }
        }.getOrNull()
        if (fromEmbed != null) {
            cacheTrackExtras(fromEmbed)
            return fromEmbed
        }

        throw IOException("Could not load Spotify track details for $trackId")
    }

    private fun parseLinkWithRedirects(text: String): NetLink? {
        SpotifyLinkParser.parse(text)?.let { return it }
        val shortUrl = SpotifyLinkParser.extractShortUrl(text) ?: return null
        val expanded = api.resolveRedirectUrl(shortUrl) ?: return null
        return SpotifyLinkParser.parse(expanded)
    }

    private suspend fun resolveLinkAsSearchResults(link: NetLink, kind: NetKind): List<NetResult>? =
        runCatching {
            when (link) {
                is NetLink.Song -> {
                    val track = song(link.uri)
                    listOf(NetResult.Song(track))
                }
                is NetLink.Album -> {
                    val albumList = album(link.id)
                    when (kind) {
                        NetKind.SONGS -> albumList.tracks.map { NetResult.Song(it) }
                        else -> listOf(
                            NetResult.Album(
                                id = albumList.id,
                                title = albumList.title,
                                caption = albumList.author,
                                thumbnail = albumList.tracks.firstOrNull()?.thumbnail,
                            ),
                        )
                    }
                }
                is NetLink.Playlist -> {
                    val pl = playlist(link.id)
                    when (kind) {
                        NetKind.SONGS -> pl.tracks.map { NetResult.Song(it) }
                        else -> listOf(
                            NetResult.Playlist(
                                id = pl.id,
                                title = pl.title,
                                caption = pl.author ?: "${pl.tracks.size} songs",
                                thumbnail = pl.tracks.firstOrNull()?.thumbnail,
                            ),
                        )
                    }
                }
                is NetLink.Artist -> {
                    val art = artist(link.id)
                    when (kind) {
                        NetKind.SONGS -> art.songs.map { NetResult.Song(it) }
                        else -> listOf(
                            NetResult.Artist(
                                id = art.id,
                                name = art.name,
                                caption = null,
                                thumbnail = art.thumbnail,
                            ),
                        )
                    }
                }
            }
        }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun cacheTrackExtras(extras: SpotifyParsers.TrackExtras) {
        val id = SpotifyParsers.extractTrackIdFromUri(extras.track.uri) ?: return
        if (trackCache.size >= MAX_TRACK_CACHE_ENTRIES) trackCache.clear()
        trackCache[id] = extras
    }

    private fun cacheTrack(track: NetTrack) {
        val id = SpotifyParsers.extractTrackIdFromUri(track.uri) ?: return
        trackCache.putIfAbsent(id, SpotifyParsers.TrackExtras(track = track, isrc = track.isrc))
    }

    private fun requireTrackId(uri: String): String {
        val scheme = NetUris.schemeOf(uri)
        if (scheme != SpotifyParsers.SCHEME) {
            throw IOException("Unsupported URI scheme: $uri")
        }
        return SpotifyParsers.extractTrackIdFromUri(uri)
            ?: throw IOException("Missing track id in URI: $uri")
    }

    companion object {
        const val LIKED_PLAYLIST_ID = "LIKED"
        private const val GLOBAL_TOP_HITS_PLAYLIST_ID = "37i9dQZF1DXcBWIGoYBM5M"
        private const val MAX_PLAYLIST_TRACKS = 2000
        private const val MAX_ALBUM_TRACKS = 300
        private const val PLAYLIST_BUDGET_MS = 24_000L
        private const val MAX_FEED_TRACKS = 120
        private const val FEED_BUDGET_MS = 18_000L
        private const val MAX_TRACK_CACHE_ENTRIES = 512
    }
}
