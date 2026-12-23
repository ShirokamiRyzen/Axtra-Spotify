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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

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
        val startedAt = System.currentTimeMillis()
        val seedTrack = runCatching { loadTrackExtras(trackId).track }.getOrNull() ?: return@withContext emptyList()

        val seenIds = HashSet<String>().apply {
            add(trackId)
            add(seedTrack.uri)
        }
        val usedSeeds = HashSet<String>().apply { add(trackId) }
        val usedRadioPlaylists = HashSet<String>()
        val primaryTracks = mutableListOf<NetTrack>()
        var uniquePrimaryCount = 0

        fun appendPrimary(tracks: List<NetTrack>): Int {
            var added = 0
            for (t in tracks) {
                primaryTracks.add(t)
                val id = SpotifyParsers.extractTrackIdFromUri(t.uri) ?: t.uri
                if (seenIds.add(id)) {
                    seenIds.add(t.uri)
                    uniquePrimaryCount++
                    added++
                }
            }
            return added
        }

        suspend fun fetchSpotifyRadioForSeed(seedId: String): List<NetTrack> {
            return if (!api.shouldUsePathfinder()) {
                val resp = api.getRecommendations(seedTrackId = seedId, limit = 100)
                SpotifyParsers.parseTrackList(resp, "tracks")
            } else {
                val radioPlaylistId = api.getTrackRadioPlaylistId(seedId) ?: return emptyList()
                if (!usedRadioPlaylists.add(radioPlaylistId)) return emptyList()
                playlist(radioPlaylistId).tracks
            }
        }

        runCatching { fetchSpotifyRadioForSeed(trackId) }
            .getOrNull()
            ?.let(::appendPrimary)

        // Tail-reseed Spotify Song Radio / Recommendations to build a deep overnight queue
        var reseedCount = 0
        while (
            uniquePrimaryCount in 1 until TARGET_SIMILAR_TRACKS &&
            reseedCount < MAX_RADIO_RESEEDS &&
            System.currentTimeMillis() - startedAt < SIMILAR_BUDGET_MS
        ) {
            var nextSeedId: String? = null
            for (i in primaryTracks.indices.reversed()) {
                val candidateId = SpotifyParsers.extractTrackIdFromUri(primaryTracks[i].uri)
                    ?.takeIf { it.isNotBlank() } ?: continue
                if (candidateId !in usedSeeds) {
                    nextSeedId = candidateId
                    break
                }
            }
            if (nextSeedId == null) break
            usedSeeds.add(nextSeedId)
            reseedCount++

            val moreTracks = runCatching { fetchSpotifyRadioForSeed(nextSeedId) }.getOrNull() ?: break
            val added = appendPrimary(moreTracks)
            if (added == 0) break
        }

        val skipRelatedForPureRadio = config.pureSpotifyRadio && uniquePrimaryCount >= MIN_SIMILAR_CANDIDATES
        val seedArtistPage = if (!skipRelatedForPureRadio && uniquePrimaryCount < TARGET_SIMILAR_TRACKS) {
            seedTrack.artistId?.let { artId ->
                if (System.currentTimeMillis() - startedAt < SIMILAR_BUDGET_MS) {
                    runCatching { artist(artId) }.getOrNull()
                } else {
                    null
                }
            }
        } else {
            null
        }
        val seedArtistTracks = seedArtistPage?.songs.orEmpty()

        val relatedArtists = seedArtistPage?.related.orEmpty().take(MAX_RELATED_ARTISTS)
        val relatedArtistTracks = if (
            !skipRelatedForPureRadio &&
            relatedArtists.isNotEmpty() &&
            System.currentTimeMillis() - startedAt < SIMILAR_BUDGET_MS
        ) {
            val lists = coroutineScope {
                relatedArtists.map { rel ->
                    async {
                        runCatching { artist(rel.id).songs }.getOrDefault(emptyList())
                    }
                }.awaitAll()
            }
            interleaveRoundRobin(lists)
        } else {
            emptyList()
        }

        val fallbackTracks = if (
            uniquePrimaryCount + relatedArtistTracks.size + seedArtistTracks.size < MIN_SIMILAR_CANDIDATES &&
            System.currentTimeMillis() - startedAt < SIMILAR_BUDGET_MS
        ) {
            val query = seedTrack.artist?.takeIf { it.isNotBlank() } ?: seedTrack.title
            runCatching {
                search(query, NetKind.SONGS).filterIsInstance<NetResult.Song>().map { it.track }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val result = buildSimilarQueue(
            seedTrackId = trackId,
            seedTrack = seedTrack,
            primaryTracks = primaryTracks,
            relatedArtistTracks = relatedArtistTracks,
            seedArtistTracks = seedArtistTracks,
            fallbackTracks = fallbackTracks,
            maxTracks = MAX_SIMILAR_TRACKS,
            pureMode = config.pureSpotifyRadio,
        )
        result.forEach(::cacheTrack)
        result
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

    suspend fun accountInfo(): SpotifyParsers.AccountInfo? = withContext(Dispatchers.IO) {
        if (!api.auth.hasSpDcCookie()) return@withContext null
        val token = api.auth.getAccessToken(forceRefresh = true)
        if (token.isAnonymous) return@withContext null

        val fromPathfinder = runCatching {
            SpotifyParsers.parsePathfinderProfile(api.pathfinder.fetchProfileAttributes())
        }.getOrNull()
        if (fromPathfinder != null) return@withContext fromPathfinder

        val fromWebApi = runCatching {
            SpotifyParsers.parseWebApiProfile(api.getCurrentUserProfile())
        }.getOrNull()
        if (fromWebApi != null) return@withContext fromWebApi

        SpotifyParsers.AccountInfo(name = "Spotify Account", handle = null, avatarUrl = null)
    }

    suspend fun userLibraryItems(): Pair<List<SpotifyParsers.LibraryItemRef>, List<SpotifyParsers.LibraryItemRef>> =
        withContext(Dispatchers.IO) {
            if (!api.auth.hasSpDcCookie()) return@withContext emptyList<SpotifyParsers.LibraryItemRef>() to emptyList()
            val fromPathfinder = runCatching {
                SpotifyParsers.parsePathfinderLibraryV3(api.pathfinder.fetchLibraryV3(limit = 50, offset = 0))
            }.getOrNull()
            if (fromPathfinder != null && (fromPathfinder.first.isNotEmpty() || fromPathfinder.second.isNotEmpty())) {
                return@withContext fromPathfinder
            }

            val playlists = runCatching {
                SpotifyParsers.parseWebApiUserPlaylists(api.getUserPlaylists(limit = 50, offset = 0))
            }.getOrDefault(emptyList())
            val albums = runCatching {
                SpotifyParsers.parseWebApiSavedAlbums(api.getSavedAlbums(limit = 50, offset = 0))
            }.getOrDefault(emptyList())
            playlists to albums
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
        private const val SIMILAR_BUDGET_MS = 20_000L
        private const val MAX_RELATED_ARTISTS = 12
        private const val MIN_SIMILAR_CANDIDATES = 15
        private const val TARGET_SIMILAR_TRACKS = 200
        private const val MAX_SIMILAR_TRACKS = 200
        private const val MAX_RADIO_RESEEDS = 4
        private const val PRIMARY_HEAD_COUNT = 4
        private const val ARTIST_MIN_GAP = 2
        private const val MAX_SEED_ARTIST_IN_TOP_WINDOW = 3
        private const val TOP_WINDOW_SIZE = 15

        private val PAREN_REGEX = Regex("\\s*[(\\[][^)\\]]*[)\\]]")
        private val NON_ALNUM_REGEX = Regex("[^\\p{L}\\p{N}\\s]+")
        private val SPACE_REGEX = Regex("\\s+")
        private val NOISE_TITLE_KEYWORDS = listOf(
            "karaoke",
            "made popular by",
            "in the style of",
            "originally performed by",
            "tribute to",
        )

        internal fun interleaveRoundRobin(lists: List<List<NetTrack>>): List<NetTrack> {
            val nonEmpty = lists.filter { it.isNotEmpty() }
            if (nonEmpty.isEmpty()) return emptyList()
            val maxLen = nonEmpty.maxOf { it.size }
            val out = mutableListOf<NetTrack>()
            for (idx in 0 until maxLen) {
                for (list in nonEmpty) {
                    if (idx < list.size) out += list[idx]
                }
            }
            return out
        }

        internal fun buildSimilarQueue(
            seedTrackId: String,
            seedTrack: NetTrack,
            primaryTracks: List<NetTrack>,
            relatedArtistTracks: List<NetTrack>,
            seedArtistTracks: List<NetTrack>,
            fallbackTracks: List<NetTrack>,
            maxTracks: Int = MAX_SIMILAR_TRACKS,
            pureMode: Boolean = true,
        ): List<NetTrack> {
            val seedSignature = trackDedupeKey(seedTrack)
            val seedArtist = normalizePrimaryArtist(seedTrack.artist)
            val seedIsNoise = isLowQualityQueueNoise(seedTrack)

            val seenIds = HashSet<String>().apply {
                add(seedTrack.uri)
                add(seedTrackId)
            }
            val seenKeys = HashSet<String>().apply {
                if (seedSignature != null) add(seedSignature)
            }

            fun dedupe(tracks: List<NetTrack>): List<NetTrack> {
                val out = mutableListOf<NetTrack>()
                for (track in tracks) {
                    val id = SpotifyParsers.extractTrackIdFromUri(track.uri) ?: track.uri
                    if (!seenIds.add(id)) continue
                    seenIds.add(track.uri)
                    val key = trackDedupeKey(track)
                    if (key != null && !seenKeys.add(key)) continue
                    out += track
                }
                return out
            }

            val dedupedPrimary = dedupe(primaryTracks)
            val dedupedRelated = dedupe(relatedArtistTracks)
            val dedupedSeedArtist = dedupe(seedArtistTracks)
            val dedupedFallback = dedupe(fallbackTracks)

            if (pureMode) {
                return if (dedupedPrimary.size >= MIN_SIMILAR_CANDIDATES) {
                    dedupedPrimary.take(maxTracks)
                } else {
                    (dedupedPrimary + dedupedRelated + dedupedSeedArtist + dedupedFallback).take(maxTracks)
                }
            }

            val totalCount = dedupedPrimary.size + dedupedRelated.size + dedupedSeedArtist.size + dedupedFallback.size
            val cleanPrimary = filterQueueNoise(dedupedPrimary, seedIsNoise, totalCount)
            val cleanRelated = filterQueueNoise(dedupedRelated, seedIsNoise, totalCount)
            val cleanSeedArtist = filterQueueNoise(dedupedSeedArtist, seedIsNoise, totalCount)
            val cleanFallback = filterQueueNoise(dedupedFallback, seedIsNoise, totalCount)

            val blended = mutableListOf<NetTrack>()
            if (cleanPrimary.isNotEmpty()) {
                blended.addAll(cleanPrimary.take(PRIMARY_HEAD_COUNT))
                val tailPrimary = cleanPrimary.drop(PRIMARY_HEAD_COUNT)
                var relIdx = 0
                var seedIdx = 0
                for (i in tailPrimary.indices) {
                    blended.add(tailPrimary[i])
                    if ((i + 1) % 2 == 0 && relIdx < cleanRelated.size) {
                        blended.add(cleanRelated[relIdx++])
                    }
                    if ((i + 1) % 4 == 0 && seedIdx < cleanSeedArtist.size) {
                        blended.add(cleanSeedArtist[seedIdx++])
                    }
                }
                while (relIdx < cleanRelated.size || seedIdx < cleanSeedArtist.size) {
                    repeat(2) {
                        if (relIdx < cleanRelated.size) blended.add(cleanRelated[relIdx++])
                    }
                    if (seedIdx < cleanSeedArtist.size) blended.add(cleanSeedArtist[seedIdx++])
                }
            } else {
                var seedIdx = 0
                for (i in cleanRelated.indices) {
                    blended.add(cleanRelated[i])
                    if ((i + 1) % 3 == 0 && seedIdx < cleanSeedArtist.size) {
                        blended.add(cleanSeedArtist[seedIdx++])
                    }
                }
                while (seedIdx < cleanSeedArtist.size) {
                    blended.add(cleanSeedArtist[seedIdx++])
                }
            }
            blended.addAll(cleanFallback)

            return smoothArtistSpacing(blended, seedArtist).take(maxTracks)
        }

        private fun filterQueueNoise(
            tracks: List<NetTrack>,
            seedIsNoise: Boolean,
            totalCandidateCount: Int,
        ): List<NetTrack> {
            if (seedIsNoise || tracks.isEmpty()) return tracks
            val filtered = tracks.filterNot(::isLowQualityQueueNoise)
            return if (filtered.isNotEmpty() || totalCandidateCount >= 10) filtered else tracks
        }

        private fun isLowQualityQueueNoise(track: NetTrack): Boolean {
            val titleLower = track.title.lowercase()
            val artistLower = track.artist.orEmpty().lowercase()
            return NOISE_TITLE_KEYWORDS.any { kw ->
                titleLower.contains(kw) || artistLower.contains(kw)
            }
        }

        private fun smoothArtistSpacing(
            tracks: List<NetTrack>,
            seedArtist: String?,
        ): List<NetTrack> {
            if (tracks.size <= 2) return tracks
            val remaining = tracks.toMutableList()
            val result = mutableListOf<NetTrack>()
            var seedArtistInTop = 0

            while (remaining.isNotEmpty()) {
                val recentArtists = result.takeLast(ARTIST_MIN_GAP)
                    .mapNotNull { normalizePrimaryArtist(it.artist) }
                val inTopWindow = result.size < TOP_WINDOW_SIZE

                val pickIdx = remaining.indexOfFirst { candidate ->
                    val artist = normalizePrimaryArtist(candidate.artist)
                    val tooClose = artist != null && artist in recentArtists
                    val exceedsSeedCap = inTopWindow &&
                        seedArtist != null &&
                        artist == seedArtist &&
                        seedArtistInTop >= MAX_SEED_ARTIST_IN_TOP_WINDOW
                    !tooClose && !exceedsSeedCap
                }.takeIf { it >= 0 } ?: 0

                val chosen = remaining.removeAt(pickIdx)
                if (inTopWindow && seedArtist != null && normalizePrimaryArtist(chosen.artist) == seedArtist) {
                    seedArtistInTop++
                }
                result.add(chosen)
            }
            return result
        }

        private fun trackDedupeKey(track: NetTrack): String? {
            val baseTitle = normalizeForMatch(track.title.replace(PAREN_REGEX, " "))
                .ifEmpty { normalizeForMatch(track.title) }
            val artist = normalizePrimaryArtist(track.artist) ?: return null
            if (baseTitle.isEmpty()) return null
            return "$baseTitle|$artist"
        }

        private fun normalizePrimaryArtist(raw: String?): String? =
            raw?.split(",", "&", " feat.", " ft.", " x ", "·")
                ?.firstOrNull()
                ?.let(::normalizeForMatch)
                ?.takeIf { it.isNotBlank() }

        private fun normalizeForMatch(value: String): String =
            value.lowercase()
                .replace(NON_ALNUM_REGEX, " ")
                .replace(SPACE_REGEX, " ")
                .trim()
    }
}
