package io.github.axtraplugins.ryzumi.spotify.parser

import frb.axtra.network.NetArtist
import frb.axtra.network.NetKind
import frb.axtra.network.NetList
import frb.axtra.network.NetLyrics
import frb.axtra.network.NetResult
import frb.axtra.network.NetTrack
import frb.axtra.network.NetUris
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure org.json parsers for Spotify Web API v1, Embed `__NEXT_DATA__`,
 * Spotify Color-Lyrics v2, and LRCLIB responses.
 */
object SpotifyParsers {
    const val SCHEME = SpotifyLinkParser.SCHEME
    private const val SCDN_IMAGE_PREFIX = "https://i.scdn.co/image/"

    fun parseSeedToPlaylistId(json: JSONObject): String? {
        val items = json.optJSONArray("mediaItems") ?: return null
        for (i in 0 until items.length()) {
            val uri = items.optJSONObject(i)?.optString("uri").orEmpty()
            val prefix = "spotify:playlist:"
            if (uri.startsWith(prefix)) {
                val id = uri.removePrefix(prefix).substringBefore(':').trim()
                if (id.isNotEmpty()) return id
            }
        }
        return null
    }

    /**
     * Builds the Axtra `NetTrack.uri` for a Spotify track.
     *
     * Axtra MP's `frb.axtra.network.artwork` strictly requires an `https://` template with `{id}`
     * (via `Web.picture`), and `AxtraLibrary.addTracks` does not persist `thumbnail`. By encoding
     * `<imageHash>?t=<trackId>` as `{id}`, `https://i.scdn.co/image/{id}` resolves directly to
     * Spotify's 640x640 cover JPEG (`i.scdn.co` ignores `?t=`) while remaining unique per track.
     */
    fun buildTrackUri(trackId: String, thumbnail: String?): String {
        val imageHash = thumbnail
            ?.takeIf { it.startsWith(SCDN_IMAGE_PREFIX) }
            ?.removePrefix(SCDN_IMAGE_PREFIX)
            ?.substringBefore('?')
            ?.substringBefore('#')
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !it.contains('/') }
        val encodedId = if (imageHash != null) "$imageHash?t=$trackId" else trackId
        return NetUris.of(SCHEME, encodedId)
    }

    /**
     * Extracts the 22-char Spotify track ID from either `spotify:<imageHash>?t=<trackId>`
     * or plain `spotify:<trackId>`.
     */
    fun extractTrackIdFromUri(uri: String): String? {
        val rawId = NetUris.idOf(uri)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val markerIdx = rawId.indexOf("?t=")
        return if (markerIdx >= 0) {
            rawId.substring(markerIdx + 3).substringBefore('&').takeIf { it.isNotBlank() }
        } else {
            rawId
        }
    }

    data class TrackExtras(
        val track: NetTrack,
        val isrc: String? = null,
        val previewUrl: String? = null,
    )

    fun parseSearch(root: JSONObject, kind: NetKind): List<NetResult> = when (kind) {
        NetKind.SONGS -> {
            val items = root.optJSONObject("tracks")?.optJSONArray("items") ?: return emptyList()
            buildList {
                for (i in 0 until items.length()) {
                    val obj = items.optJSONObject(i) ?: continue
                    parseTrack(obj)?.let { add(NetResult.Song(it)) }
                }
            }
        }
        NetKind.ARTISTS -> {
            val items = root.optJSONObject("artists")?.optJSONArray("items") ?: return emptyList()
            buildList {
                for (i in 0 until items.length()) {
                    val obj = items.optJSONObject(i) ?: continue
                    val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val name = obj.optString("name").takeIf { it.isNotBlank() } ?: continue
                    val followers = obj.optJSONObject("followers")?.optLong("total", -1L) ?: -1L
                    val genres = obj.optJSONArray("genres")
                    val caption = buildArtistCaption(followers, genres)
                    val thumb = pickBestImage(obj.optJSONArray("images"))
                    add(
                        NetResult.Artist(
                            id = id,
                            name = name,
                            caption = caption,
                            thumbnail = thumb,
                        ),
                    )
                }
            }
        }
        NetKind.ALBUMS -> {
            val items = root.optJSONObject("albums")?.optJSONArray("items") ?: return emptyList()
            buildList {
                for (i in 0 until items.length()) {
                    val obj = items.optJSONObject(i) ?: continue
                    parseAlbumResult(obj)?.let(::add)
                }
            }
        }
        NetKind.PLAYLISTS -> {
            val items = root.optJSONObject("playlists")?.optJSONArray("items") ?: return emptyList()
            buildList {
                for (i in 0 until items.length()) {
                    val obj = items.optJSONObject(i) ?: continue
                    val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val title = obj.optString("name").takeIf { it.isNotBlank() } ?: continue
                    val owner = obj.optJSONObject("owner")?.optString("display_name")?.takeIf { it.isNotBlank() }
                    val total = obj.optJSONObject("tracks")?.optInt("total", -1) ?: -1
                    val caption = listOfNotNull(
                        owner,
                        total.takeIf { it > 0 }?.let { "$it songs" },
                    ).joinToString(" • ").ifBlank { null }
                    val thumb = pickBestImage(obj.optJSONArray("images"))
                    add(
                        NetResult.Playlist(
                            id = id,
                            title = title,
                            caption = caption,
                            thumbnail = thumb,
                        ),
                    )
                }
            }
        }
    }

    fun parseTrackWithExtras(obj: JSONObject, fallbackAlbum: JSONObject? = null): TrackExtras? {
        val id = obj.optString("id").takeIf { it.isNotBlank() } ?: return null
        val title = obj.optString("name").takeIf { it.isNotBlank() } ?: return null
        val artistsArr = obj.optJSONArray("artists")
        val artistNames = extractArtistNames(artistsArr)
        val primaryArtistId = artistsArr?.optJSONObject(0)?.optString("id")?.takeIf { it.isNotBlank() }

        val albumObj = obj.optJSONObject("album") ?: fallbackAlbum
        val albumName = albumObj?.optString("name")?.takeIf { it.isNotBlank() }
        val albumId = albumObj?.optString("id")?.takeIf { it.isNotBlank() }
        val year = parseReleaseYear(albumObj?.optString("release_date"))
        val thumbnail = pickBestImage(albumObj?.optJSONArray("images"))
        val durationMs = obj.optLong("duration_ms", 0L).coerceAtLeast(0L)
        val explicit = obj.optBoolean("explicit", false)
        val isrc = normalizeIsrc(obj.optJSONObject("external_ids")?.optString("isrc"))
        val previewUrl = obj.optString("preview_url").takeIf { it.startsWith("https://") }

        val netTrack = NetTrack(
            uri = buildTrackUri(id, thumbnail),
            title = title,
            artist = artistNames,
            durationMs = durationMs,
            thumbnail = thumbnail,
            album = albumName,
            artistId = primaryArtistId,
            albumId = albumId,
            year = year,
            explicit = explicit,
            isrc = isrc,
        )
        return TrackExtras(track = netTrack, isrc = isrc, previewUrl = previewUrl)
    }

    fun parseTrack(obj: JSONObject, fallbackAlbum: JSONObject? = null): NetTrack? =
        parseTrackWithExtras(obj, fallbackAlbum)?.track

    fun parseAlbumResult(obj: JSONObject): NetResult.Album? {
        val id = obj.optString("id").takeIf { it.isNotBlank() } ?: return null
        val title = obj.optString("name").takeIf { it.isNotBlank() } ?: return null
        val artists = extractArtistNames(obj.optJSONArray("artists"))
        val year = parseReleaseYear(obj.optString("release_date"))
        val caption = listOfNotNull(
            artists,
            year.takeIf { it > 0 }?.toString(),
        ).joinToString(" • ").ifBlank { null }
        val thumb = pickBestImage(obj.optJSONArray("images"))
        return NetResult.Album(
            id = id,
            title = title,
            caption = caption,
            thumbnail = thumb,
        )
    }

    fun parseAlbum(root: JSONObject, extraTrackItems: List<JSONObject> = emptyList()): NetList {
        val id = root.optString("id").takeIf { it.isNotBlank() } ?: ""
        val title = root.optString("name").takeIf { it.isNotBlank() } ?: id
        val author = extractArtistNames(root.optJSONArray("artists"))
        val tracks = mutableListOf<NetTrack>()

        val firstItems = root.optJSONObject("tracks")?.optJSONArray("items")
        if (firstItems != null) {
            for (i in 0 until firstItems.length()) {
                val item = firstItems.optJSONObject(i) ?: continue
                parseTrack(item, fallbackAlbum = root)?.let(tracks::add)
            }
        }
        for (item in extraTrackItems) {
            parseTrack(item, fallbackAlbum = root)?.let(tracks::add)
        }

        return NetList(
            id = id,
            title = title,
            author = author,
            tracks = tracks,
            kind = NetList.Kind.ALBUM,
        )
    }

    fun parsePlaylist(root: JSONObject, extraTrackItems: List<JSONObject> = emptyList()): NetList {
        val id = root.optString("id").takeIf { it.isNotBlank() } ?: ""
        val title = root.optString("name").takeIf { it.isNotBlank() } ?: id
        val author = root.optJSONObject("owner")?.optString("display_name")?.takeIf { it.isNotBlank() }
        val tracks = mutableListOf<NetTrack>()

        val firstItems = root.optJSONObject("tracks")?.optJSONArray("items")
        if (firstItems != null) {
            for (i in 0 until firstItems.length()) {
                val wrapper = firstItems.optJSONObject(i) ?: continue
                val trackObj = wrapper.optJSONObject("track") ?: continue
                if (trackObj.optBoolean("is_local", false)) continue
                parseTrack(trackObj)?.let(tracks::add)
            }
        }
        for (wrapper in extraTrackItems) {
            val trackObj = wrapper.optJSONObject("track") ?: continue
            if (trackObj.optBoolean("is_local", false)) continue
            parseTrack(trackObj)?.let(tracks::add)
        }

        return NetList(
            id = id,
            title = title,
            author = author,
            tracks = tracks,
            kind = NetList.Kind.PLAYLIST,
        )
    }

    fun parseSavedTracksPage(root: JSONObject): List<NetTrack> {
        val items = root.optJSONArray("items") ?: return emptyList()
        return buildList {
            for (i in 0 until items.length()) {
                val wrapper = items.optJSONObject(i) ?: continue
                val trackObj = wrapper.optJSONObject("track") ?: continue
                parseTrack(trackObj)?.let(::add)
            }
        }
    }

    fun parseTrackList(root: JSONObject, arrayKey: String = "tracks"): List<NetTrack> {
        val items = root.optJSONArray(arrayKey) ?: return emptyList()
        return buildList {
            for (i in 0 until items.length()) {
                val obj = items.optJSONObject(i) ?: continue
                parseTrack(obj)?.let(::add)
            }
        }
    }

    fun parseArtist(
        artistJson: JSONObject,
        topTracksJson: JSONObject?,
        albumsJson: JSONObject?,
        relatedArtistsJson: JSONObject? = null,
    ): NetArtist {
        val id = artistJson.optString("id")
        val name = artistJson.optString("name").ifBlank { id }
        val thumb = pickBestImage(artistJson.optJSONArray("images"))
        val songs = topTracksJson?.let { parseTrackList(it, "tracks") }.orEmpty()
        val albums = buildList {
            val items = albumsJson?.optJSONArray("items")
            if (items != null) {
                for (i in 0 until items.length()) {
                    val obj = items.optJSONObject(i) ?: continue
                    parseAlbumResult(obj)?.let(::add)
                }
            }
        }.distinctBy { it.id }

        val related = buildList {
            val items = relatedArtistsJson?.optJSONArray("artists")
            if (items != null) {
                for (i in 0 until items.length()) {
                    val obj = items.optJSONObject(i) ?: continue
                    val relId = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                    if (relId == id) continue
                    val relName = obj.optString("name").takeIf { it.isNotBlank() } ?: continue
                    val followers = obj.optJSONObject("followers")?.optLong("total", -1L) ?: -1L
                    val genres = obj.optJSONArray("genres")
                    val caption = buildArtistCaption(followers, genres)
                    val relThumb = pickBestImage(obj.optJSONArray("images"))
                    add(
                        NetResult.Artist(
                            id = relId,
                            name = relName,
                            caption = caption,
                            thumbnail = relThumb,
                        ),
                    )
                }
            }
        }.distinctBy { it.id }.take(MAX_RELATED_ARTISTS)

        return NetArtist(
            id = id,
            name = name,
            thumbnail = thumb,
            songs = songs,
            allSongs = null,
            albums = albums,
            related = related,
        )
    }

    /**
     * Parses Spotify Pathfinder v2 GraphQL search responses (`searchTracks`, `searchArtists`,
     * `searchAlbums`, `searchPlaylists`).
     */
    fun parsePathfinderSearch(root: JSONObject, kind: NetKind): List<NetResult> {
        val searchV2 = root.optJSONObject("data")?.optJSONObject("searchV2") ?: return emptyList()
        return when (kind) {
            NetKind.SONGS -> {
                val items = searchV2.optJSONObject("tracksV2")?.optJSONArray("items") ?: return emptyList()
                buildList {
                    for (i in 0 until items.length()) {
                        val trackData = items.optJSONObject(i)
                            ?.optJSONObject("item")
                            ?.optJSONObject("data") ?: continue
                        parsePathfinderTrackData(trackData)?.let { add(NetResult.Song(it)) }
                    }
                }
            }
            NetKind.ARTISTS -> {
                val items = searchV2.optJSONObject("artists")?.optJSONArray("items") ?: return emptyList()
                buildList {
                    for (i in 0 until items.length()) {
                        val data = items.optJSONObject(i)?.optJSONObject("data") ?: continue
                        val id = extractSpotifyId(data) ?: continue
                        val name = data.optJSONObject("profile")?.optString("name")?.takeIf { it.isNotBlank() } ?: continue
                        val thumb = extractPathfinderImage(data)
                        val verified = data.optJSONObject("onPlatformReputationTrait")
                            ?.optJSONObject("verification")
                            ?.optBoolean("isVerified", false) == true
                        add(
                            NetResult.Artist(
                                id = id,
                                name = name,
                                caption = if (verified) "Verified Artist" else "Artist",
                                thumbnail = thumb,
                            ),
                        )
                    }
                }
            }
            NetKind.ALBUMS -> {
                val items = searchV2.optJSONObject("albumsV2")?.optJSONArray("items") ?: return emptyList()
                buildList {
                    for (i in 0 until items.length()) {
                        val data = items.optJSONObject(i)?.optJSONObject("data") ?: continue
                        parsePathfinderAlbumResult(data)?.let(::add)
                    }
                }
            }
            NetKind.PLAYLISTS -> {
                val items = searchV2.optJSONObject("playlists")?.optJSONArray("items") ?: return emptyList()
                buildList {
                    for (i in 0 until items.length()) {
                        val data = items.optJSONObject(i)?.optJSONObject("data") ?: continue
                        val id = extractSpotifyId(data) ?: continue
                        val name = data.optString("name").takeIf { it.isNotBlank() } ?: continue
                        val owner = data.optJSONObject("ownerV2")?.optJSONObject("data")?.optString("name")?.takeIf { it.isNotBlank() }
                        val thumb = extractPathfinderImage(data)
                        add(
                            NetResult.Playlist(
                                id = id,
                                title = name,
                                caption = owner,
                                thumbnail = thumb,
                            ),
                        )
                    }
                }
            }
        }
    }

    fun parsePathfinderTrack(root: JSONObject): TrackExtras? {
        val trackUnion = root.optJSONObject("data")?.optJSONObject("trackUnion") ?: return null
        val track = parsePathfinderTrackData(trackUnion) ?: return null
        return TrackExtras(track = track, isrc = track.isrc)
    }

    fun parsePathfinderAlbum(root: JSONObject, extraTrackObjects: List<JSONObject> = emptyList()): NetList {
        val albumUnion = root.optJSONObject("data")?.optJSONObject("albumUnion")
            ?: return NetList(id = "", title = "", author = null, tracks = emptyList(), kind = NetList.Kind.ALBUM)
        val id = extractSpotifyId(albumUnion).orEmpty()
        val title = albumUnion.optString("name").ifBlank { id }
        val author = extractPathfinderArtistNames(albumUnion.optJSONObject("artists"))
        val cover = extractPathfinderImage(albumUnion)
        val year = parseReleaseYear(albumUnion.optJSONObject("date")?.optString("isoString"))

        val tracks = mutableListOf<NetTrack>()
        fun addTrackItem(trackObj: JSONObject) {
            parsePathfinderTrackData(
                data = trackObj,
                fallbackAlbumName = title,
                fallbackAlbumId = id,
                fallbackCover = cover,
                fallbackYear = year,
            )?.let(tracks::add)
        }

        val items = albumUnion.optJSONObject("tracksV2")?.optJSONArray("items")
        if (items != null) {
            for (i in 0 until items.length()) {
                items.optJSONObject(i)?.optJSONObject("track")?.let(::addTrackItem)
            }
        }
        for (obj in extraTrackObjects) {
            obj.optJSONObject("track")?.let(::addTrackItem)
        }

        return NetList(
            id = id,
            title = title,
            author = author,
            tracks = tracks,
            kind = NetList.Kind.ALBUM,
        )
    }

    fun parsePathfinderPlaylist(root: JSONObject, extraItemWrappers: List<JSONObject> = emptyList()): NetList {
        val playlistV2 = root.optJSONObject("data")?.optJSONObject("playlistV2")
            ?: return NetList(id = "", title = "", author = null, tracks = emptyList(), kind = NetList.Kind.PLAYLIST)
        val id = extractSpotifyId(playlistV2).orEmpty()
        val title = playlistV2.optString("name").ifBlank { id }
        val author = playlistV2.optJSONObject("ownerV2")?.optJSONObject("data")?.optString("name")?.takeIf { it.isNotBlank() }

        val tracks = mutableListOf<NetTrack>()
        fun addWrapper(wrapper: JSONObject) {
            val trackData = wrapper.optJSONObject("itemV2")?.optJSONObject("data") ?: return
            if (trackData.optString("__typename").equals("LocalTrack", ignoreCase = true)) return
            parsePathfinderTrackData(trackData)?.let(tracks::add)
        }

        val items = playlistV2.optJSONObject("content")?.optJSONArray("items")
        if (items != null) {
            for (i in 0 until items.length()) {
                items.optJSONObject(i)?.let(::addWrapper)
            }
        }
        for (wrapper in extraItemWrappers) {
            addWrapper(wrapper)
        }

        return NetList(
            id = id,
            title = title,
            author = author,
            tracks = tracks,
            kind = NetList.Kind.PLAYLIST,
        )
    }

    fun parsePathfinderLibraryTracksPage(root: JSONObject): Pair<List<NetTrack>, Int> {
        val tracksObj = root.optJSONObject("data")
            ?.optJSONObject("me")
            ?.optJSONObject("library")
            ?.optJSONObject("tracks")
            ?: return emptyList<NetTrack>() to 0
        val total = tracksObj.optInt("totalCount", 0)
        val items = tracksObj.optJSONArray("items") ?: return emptyList<NetTrack>() to total
        val tracks = buildList {
            for (i in 0 until items.length()) {
                val trackData = items.optJSONObject(i)
                    ?.optJSONObject("track")
                    ?.optJSONObject("data") ?: continue
                parsePathfinderTrackData(trackData)?.let(::add)
            }
        }
        return tracks to total
    }

    fun parsePathfinderArtist(root: JSONObject, fallbackId: String): NetArtist {
        val artistUnion = root.optJSONObject("data")?.optJSONObject("artistUnion")
            ?: return NetArtist(id = fallbackId, name = fallbackId, thumbnail = null, songs = emptyList(), allSongs = null, albums = emptyList())
        val id = extractSpotifyId(artistUnion) ?: fallbackId
        val profile = artistUnion.optJSONObject("profile")
        val name = profile?.optString("name")?.takeIf { it.isNotBlank() } ?: id
        val description = stripHtmlToPlainText(profile?.optJSONObject("biography")?.optString("text"))
            ?.take(MAX_ARTIST_DESCRIPTION_CHARS)
        val thumb = extractPathfinderImage(artistUnion)
        val discog = artistUnion.optJSONObject("discography")

        val songs = buildList {
            val topItems = discog?.optJSONObject("topTracks")?.optJSONArray("items")
            if (topItems != null) {
                for (i in 0 until topItems.length()) {
                    val trackData = topItems.optJSONObject(i)?.optJSONObject("track") ?: continue
                    parsePathfinderTrackData(trackData, fallbackArtistName = name, fallbackArtistId = id)?.let(::add)
                }
            }
        }

        val albums = buildList {
            for (groupKey in listOf("popularReleasesAlbums", "albums", "singles")) {
                val groupItems = discog?.optJSONObject(groupKey)?.optJSONArray("items") ?: continue
                for (i in 0 until groupItems.length()) {
                    val item = groupItems.optJSONObject(i) ?: continue
                    val releases = item.optJSONObject("releases")?.optJSONArray("items")
                    if (releases != null) {
                        for (r in 0 until releases.length()) {
                            releases.optJSONObject(r)?.let { parsePathfinderAlbumResult(it, fallbackArtist = name) }?.let(::add)
                        }
                    } else {
                        parsePathfinderAlbumResult(item, fallbackArtist = name)?.let(::add)
                    }
                }
            }
        }.distinctBy { it.id }

        val related = buildList {
            val relatedItems = artistUnion.optJSONObject("relatedContent")
                ?.optJSONObject("relatedArtists")
                ?.optJSONArray("items")
            if (relatedItems != null) {
                for (i in 0 until relatedItems.length()) {
                    val item = relatedItems.optJSONObject(i) ?: continue
                    val relId = extractSpotifyId(item) ?: continue
                    if (relId == id) continue
                    val relName = item.optJSONObject("profile")?.optString("name")?.takeIf { it.isNotBlank() }
                        ?: item.optString("name").takeIf { it.isNotBlank() }
                        ?: continue
                    val relThumb = extractPathfinderImage(item)
                    add(
                        NetResult.Artist(
                            id = relId,
                            name = relName,
                            caption = null,
                            thumbnail = relThumb,
                        ),
                    )
                }
            }
        }.distinctBy { it.id }.take(MAX_RELATED_ARTISTS)

        return NetArtist(
            id = id,
            name = name,
            thumbnail = thumb,
            songs = songs,
            allSongs = null,
            albums = albums,
            description = description,
            related = related,
        )
    }

    private fun parsePathfinderTrackData(
        data: JSONObject,
        fallbackAlbumName: String? = null,
        fallbackAlbumId: String? = null,
        fallbackCover: String? = null,
        fallbackYear: Int = 0,
        fallbackArtistName: String? = null,
        fallbackArtistId: String? = null,
    ): NetTrack? {
        val id = extractSpotifyId(data) ?: return null
        val title = data.optString("name").takeIf { it.isNotBlank() } ?: return null

        val artistsObj = data.optJSONObject("artists")
        val firstArtistsObj = data.optJSONObject("firstArtist")
        val otherArtistsObj = data.optJSONObject("otherArtists")
        val artistNames = extractPathfinderArtistNames(artistsObj)
            ?: listOfNotNull(
                extractPathfinderArtistNames(firstArtistsObj),
                extractPathfinderArtistNames(otherArtistsObj),
            ).joinToString(", ").ifBlank { fallbackArtistName }
        val primaryArtistId = extractFirstPathfinderArtistId(artistsObj)
            ?: extractFirstPathfinderArtistId(firstArtistsObj)
            ?: fallbackArtistId

        val albumObj = data.optJSONObject("albumOfTrack")
        val albumName = albumObj?.optString("name")?.takeIf { it.isNotBlank() } ?: fallbackAlbumName
        val albumId = albumObj?.let(::extractSpotifyId) ?: fallbackAlbumId
        val cover = albumObj?.let(::extractPathfinderImage) ?: extractPathfinderImage(data) ?: fallbackCover
        val year = parseReleaseYear(albumObj?.optJSONObject("date")?.optString("isoString"))
            .takeIf { it > 0 } ?: fallbackYear

        val durationMs = data.optJSONObject("duration")?.optLong("totalMilliseconds", 0L)
            ?: data.optJSONObject("trackDuration")?.optLong("totalMilliseconds", 0L)
            ?: 0L
        val ratingLabel = data.optJSONObject("contentRating")?.optString("label").orEmpty()
        val explicit = ratingLabel.equals("EXPLICIT", ignoreCase = true)
        val isrc = normalizeIsrc(
            data.optJSONObject("externalIds")?.optString("isrc")
                ?: data.optString("isrc"),
        )

        return NetTrack(
            uri = buildTrackUri(id, cover),
            title = title,
            artist = artistNames,
            durationMs = durationMs.coerceAtLeast(0L),
            thumbnail = cover,
            album = albumName,
            artistId = primaryArtistId,
            albumId = albumId,
            year = year,
            explicit = explicit,
            isrc = isrc,
        )
    }

    private fun parsePathfinderAlbumResult(data: JSONObject, fallbackArtist: String? = null): NetResult.Album? {
        val id = extractSpotifyId(data) ?: return null
        val title = data.optString("name").takeIf { it.isNotBlank() } ?: return null
        val artists = extractPathfinderArtistNames(data.optJSONObject("artists")) ?: fallbackArtist
        val dateObj = data.optJSONObject("date")
        val year = dateObj?.optInt("year", 0)?.takeIf { it in 1000..9999 }
            ?: parseReleaseYear(dateObj?.optString("isoString"))
        val caption = listOfNotNull(
            artists,
            year.takeIf { it > 0 }?.toString(),
        ).joinToString(" • ").ifBlank { null }
        val thumb = extractPathfinderImage(data)
        return NetResult.Album(
            id = id,
            title = title,
            caption = caption,
            thumbnail = thumb,
        )
    }

    private fun extractSpotifyId(obj: JSONObject): String? {
        val id = obj.optString("id").takeIf { it.isNotBlank() }
        if (id != null) return id
        val uri = obj.optString("uri").takeIf { it.contains(':') } ?: return null
        return uri.substringAfterLast(':').takeIf { it.isNotBlank() }
    }

    private fun extractPathfinderArtistNames(artistsObj: JSONObject?): String? {
        val items = artistsObj?.optJSONArray("items") ?: return null
        val names = buildList {
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val name = item.optJSONObject("profile")?.optString("name")?.takeIf { it.isNotBlank() }
                    ?: item.optString("name").takeIf { it.isNotBlank() }
                if (name != null) add(name)
            }
        }
        return names.joinToString(", ").ifBlank { null }
    }

    private fun extractFirstPathfinderArtistId(artistsObj: JSONObject?): String? {
        val first = artistsObj?.optJSONArray("items")?.optJSONObject(0) ?: return null
        return extractSpotifyId(first)
    }

    private fun extractPathfinderImage(obj: JSONObject): String? {
        // 1. coverArt.sources (tracks, albums)
        obj.optJSONObject("coverArt")?.optJSONArray("sources")?.let(::pickBestImage)?.let { return it }
        // 2. visuals.avatarImage.sources (artists)
        obj.optJSONObject("visuals")?.optJSONObject("avatarImage")?.optJSONArray("sources")?.let(::pickBestImage)?.let { return it }
        // 3. images.items[0].sources (playlists)
        val imageItems = obj.optJSONObject("images")?.optJSONArray("items")
        if (imageItems != null && imageItems.length() > 0) {
            imageItems.optJSONObject(0)?.optJSONArray("sources")?.let(::pickBestImage)?.let { return it }
        }
        // 4. visualIdentity.squareCoverImage.image.data.sources
        obj.optJSONObject("visualIdentity")
            ?.optJSONObject("squareCoverImage")
            ?.optJSONObject("image")
            ?.optJSONObject("data")
            ?.optJSONArray("sources")
            ?.let(::pickBestImage)
            ?.let { return it }
        // 5. attributes[{key: "image_url", value: ...}] (search playlists)
        val attrs = obj.optJSONArray("attributes")
        if (attrs != null) {
            for (i in 0 until attrs.length()) {
                val a = attrs.optJSONObject(i) ?: continue
                if (a.optString("key") == "image_url") {
                    val url = a.optString("value").takeIf { it.startsWith("http") }
                    if (url != null) return url
                }
            }
        }
        return null
    }

    /**
     * Parses a Spotify Embed `__NEXT_DATA__` entity object for a single track.
     */
    fun parseEmbedTrack(entity: JSONObject, fallbackId: String): TrackExtras? {
        val id = entity.optString("id").takeIf { it.isNotBlank() }
            ?: entity.optString("uri").substringAfterLast(':').takeIf { it.isNotBlank() }
            ?: fallbackId
        val title = entity.optString("name").takeIf { it.isNotBlank() }
            ?: entity.optString("title").takeIf { it.isNotBlank() }
            ?: return null
        val artistsArr = entity.optJSONArray("artists")
        val artistNames = buildList {
            if (artistsArr != null) {
                for (i in 0 until artistsArr.length()) {
                    val name = artistsArr.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }
                    if (name != null) add(name)
                }
            }
        }.joinToString(", ").ifBlank { entity.optString("subtitle").takeIf { it.isNotBlank() } }
        val durationMs = entity.optLong("duration", 0L).coerceAtLeast(0L)
        val explicit = entity.optBoolean("isExplicit", false)
        val thumb = entity.optJSONObject("visualIdentity")
            ?.optJSONArray("image")
            ?.let(::pickBestImage)
            ?: entity.optJSONObject("coverArt")?.optJSONArray("sources")?.let(::pickBestImage)
        val previewUrl = entity.optJSONObject("audioPreview")?.optString("url")
            ?.takeIf { it.startsWith("https://") }
        val year = parseReleaseYear(entity.optJSONObject("releaseDate")?.optString("isoString"))

        val track = NetTrack(
            uri = buildTrackUri(id, thumb),
            title = title,
            artist = artistNames,
            durationMs = durationMs,
            thumbnail = thumb,
            year = year,
            explicit = explicit,
        )
        return TrackExtras(track = track, previewUrl = previewUrl)
    }

    /**
     * Parses a Spotify Embed `__NEXT_DATA__` entity object for an album or playlist.
     */
    fun parseEmbedList(entity: JSONObject, fallbackId: String, kind: NetList.Kind): NetList {
        val title = entity.optString("name").takeIf { it.isNotBlank() }
            ?: entity.optString("title").takeIf { it.isNotBlank() }
            ?: fallbackId
        val author = entity.optString("subtitle").takeIf { it.isNotBlank() }
        val cover = entity.optJSONObject("coverArt")?.optJSONArray("sources")?.let(::pickBestImage)
        val trackList = entity.optJSONArray("trackList")
        val tracks = buildList {
            if (trackList != null) {
                for (i in 0 until trackList.length()) {
                    val item = trackList.optJSONObject(i) ?: continue
                    val uri = item.optString("uri")
                    val trackId = uri.substringAfterLast(':').takeIf { SpotifyLinkParser.isValidSpotifyId(it) }
                        ?: continue
                    val name = item.optString("title").takeIf { it.isNotBlank() } ?: continue
                    val artist = item.optString("subtitle").takeIf { it.isNotBlank() }
                    val durationMs = item.optLong("duration", 0L).coerceAtLeast(0L)
                    val explicit = item.optBoolean("isExplicit", false)
                    add(
                        NetTrack(
                            uri = buildTrackUri(trackId, cover),
                            title = name,
                            artist = artist,
                            durationMs = durationMs,
                            thumbnail = cover,
                            album = if (kind == NetList.Kind.ALBUM) title else null,
                            albumId = if (kind == NetList.Kind.ALBUM) fallbackId else null,
                            explicit = explicit,
                        ),
                    )
                }
            }
        }
        return NetList(
            id = fallbackId,
            title = title,
            author = author,
            tracks = tracks,
            kind = kind,
        )
    }

    /**
     * Parses Spotify's `spclient.wg.spotify.com/color-lyrics/v2` response into [NetLyrics].
     * Converts `LINE_SYNCED` entries to standard `[mm:ss.xx]` LRC format.
     */
    fun parseColorLyrics(root: JSONObject): NetLyrics? {
        val lyricsObj = root.optJSONObject("lyrics") ?: return null
        val syncType = lyricsObj.optString("syncType")
        val lines = lyricsObj.optJSONArray("lines") ?: return null
        if (lines.length() == 0) return null

        val isSynced = syncType.equals("LINE_SYNCED", ignoreCase = true)
        val sb = StringBuilder()
        var nonEmptyLines = 0

        for (i in 0 until lines.length()) {
            val line = lines.optJSONObject(i) ?: continue
            val words = line.optString("words").trim()
            if (isSynced) {
                val startMs = line.optString("startTimeMs").toLongOrNull()
                    ?: line.optLong("startTimeMs", -1L)
                if (startMs >= 0L) {
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append(formatLrcTimestamp(startMs)).append(' ').append(words)
                    if (words.isNotEmpty()) nonEmptyLines++
                }
            } else {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(words)
                if (words.isNotEmpty()) nonEmptyLines++
            }
        }

        if (nonEmptyLines == 0) return null
        val provider = lyricsObj.optString("providerDisplayName").takeIf { it.isNotBlank() }
            ?: lyricsObj.optString("provider").takeIf { it.isNotBlank() }
            ?: "Spotify"
        return NetLyrics(text = sb.toString(), credit = provider)
    }

    /**
     * Parses an LRCLIB JSON response into [NetLyrics], preferring synced LRC over plain text.
     */
    fun parseLrcLibLyrics(root: JSONObject): NetLyrics? {
        val synced = root.optString("syncedLyrics").trim().takeIf { it.isNotEmpty() }
        if (synced != null) {
            return NetLyrics(text = synced, credit = "LRCLIB")
        }
        val plain = root.optString("plainLyrics").trim().takeIf { it.isNotEmpty() }
        if (plain != null) {
            return NetLyrics(text = plain, credit = "LRCLIB")
        }
        return null
    }

    internal fun formatLrcTimestamp(ms: Long): String {
        val safeMs = ms.coerceAtLeast(0L)
        val totalSeconds = safeMs / 1000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        val centis = (safeMs % 1000L) / 10L
        return "[%02d:%02d.%02d]".format(minutes, seconds, centis)
    }

    private fun extractArtistNames(artists: JSONArray?): String? {
        if (artists == null || artists.length() == 0) return null
        val names = buildList {
            for (i in 0 until artists.length()) {
                val name = artists.optJSONObject(i)?.optString("name")?.trim()
                if (!name.isNullOrEmpty()) add(name)
            }
        }
        return names.joinToString(", ").ifBlank { null }
    }

    private fun pickBestImage(images: JSONArray?): String? {
        if (images == null || images.length() == 0) return null
        var bestUrl: String? = null
        var bestWidth = -1
        for (i in 0 until images.length()) {
            val obj = images.optJSONObject(i) ?: continue
            val url = obj.optString("url").takeIf { it.startsWith("http") } ?: continue
            val width = obj.optInt("width", 0).takeIf { it > 0 } ?: obj.optInt("maxWidth", 0)
            if (bestUrl == null || width > bestWidth) {
                bestUrl = url
                bestWidth = width
            }
        }
        return bestUrl
    }

    private fun parseReleaseYear(releaseDate: String?): Int {
        if (releaseDate.isNullOrBlank() || releaseDate.length < 4) return 0
        val year = releaseDate.substring(0, 4).toIntOrNull() ?: return 0
        return if (year in 1000..9999) year else 0
    }

    private fun buildArtistCaption(followers: Long, genres: JSONArray?): String? {
        val parts = mutableListOf<String>()
        if (followers > 0L) {
            parts += formatFollowers(followers)
        }
        if (genres != null && genres.length() > 0) {
            val firstGenre = genres.optString(0).takeIf { it.isNotBlank() }
            if (firstGenre != null) parts += firstGenre
        }
        return parts.joinToString(" • ").ifBlank { null }
    }

    private const val MAX_ARTIST_DESCRIPTION_CHARS = 2_000
    private const val MAX_RELATED_ARTISTS = 30
    private val ISRC_REGEX = Regex("^[A-Z]{2}[A-Z0-9]{3}[0-9]{7}$")
    private val HTML_TAG_REGEX = Regex("<[^>]+>")
    private val MULTI_SPACE_REGEX = Regex("[ \\t\\x0B\\f\\r]+")
    private val MULTI_NEWLINE_REGEX = Regex("\\n{3,}")

    /**
     * Normalizes an ISRC string (strips hyphens/spaces, uppercases) and validates the standard
     * 12-character `CCXXXYYNNNNN` shape required by Axtra SDK 0.3.0.
     */
    fun normalizeIsrc(raw: String?): String? {
        val cleaned = raw?.replace("-", "")?.replace(" ", "")?.trim()?.uppercase()
            ?.takeIf { it.isNotEmpty() } ?: return null
        return cleaned.takeIf { ISRC_REGEX.matches(it) }
    }

    /**
     * Converts Spotify artist biography HTML (which may contain `<a href="spotify:...">` tags
     * and HTML entities) into clean plain text suitable for `NetArtist.description`.
     */
    fun stripHtmlToPlainText(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val noTags = raw
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("</p\\s*>", RegexOption.IGNORE_CASE), "\n\n")
            .replace(HTML_TAG_REGEX, "")
        val decoded = noTags
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
        return decoded
            .replace(MULTI_SPACE_REGEX, " ")
            .replace(Regex(" *\\n *"), "\n")
            .replace(MULTI_NEWLINE_REGEX, "\n\n")
            .trim()
            .takeIf { it.isNotEmpty() }
    }

    data class AccountInfo(
        val name: String,
        val handle: String?,
        val avatarUrl: String?,
    )

    data class LibraryItemRef(
        val id: String,
        val title: String,
        val isAlbum: Boolean,
    )

    fun parsePathfinderProfile(root: JSONObject): AccountInfo? {
        val profile = root.optJSONObject("data")
            ?.optJSONObject("me")
            ?.optJSONObject("profile") ?: return null
        val username = profile.optString("username").trim().takeIf { it.isNotEmpty() }
        val name = profile.optString("name").trim().takeIf { it.isNotEmpty() } ?: username ?: return null
        val handle = username?.takeIf { !it.equals(name, ignoreCase = true) }?.let { "@$it" }
        val sources = profile.optJSONObject("avatar")?.optJSONArray("sources")
        var bestAvatar: String? = null
        var bestWidth = -1
        if (sources != null) {
            for (i in 0 until sources.length()) {
                val src = sources.optJSONObject(i) ?: continue
                val url = src.optString("url").trim().takeIf { it.isNotEmpty() } ?: continue
                val w = src.optInt("width", 0)
                if (w >= bestWidth) {
                    bestWidth = w
                    bestAvatar = url
                }
            }
        }
        return AccountInfo(name = name, handle = handle, avatarUrl = bestAvatar)
    }

    fun parseWebApiProfile(root: JSONObject): AccountInfo? {
        val id = root.optString("id").trim().takeIf { it.isNotEmpty() }
        val name = root.optString("display_name").trim().takeIf { it.isNotEmpty() } ?: id ?: return null
        val handle = id?.takeIf { !it.equals(name, ignoreCase = true) }?.let { "@$it" }
        val images = root.optJSONArray("images")
        var bestAvatar: String? = null
        var bestWidth = -1
        if (images != null) {
            for (i in 0 until images.length()) {
                val img = images.optJSONObject(i) ?: continue
                val url = img.optString("url").trim().takeIf { it.isNotEmpty() } ?: continue
                val w = img.optInt("width", 0)
                if (w >= bestWidth) {
                    bestWidth = w
                    bestAvatar = url
                }
            }
        }
        return AccountInfo(name = name, handle = handle, avatarUrl = bestAvatar)
    }

    fun parsePathfinderLibraryV3(root: JSONObject): Pair<List<LibraryItemRef>, List<LibraryItemRef>> {
        val playlists = mutableListOf<LibraryItemRef>()
        val albums = mutableListOf<LibraryItemRef>()
        val seenIds = HashSet<String>()

        val items = root.optJSONObject("data")
            ?.optJSONObject("me")
            ?.optJSONObject("libraryV3")
            ?.optJSONArray("items") ?: return playlists to albums

        for (i in 0 until items.length()) {
            val wrapper = items.optJSONObject(i) ?: continue
            val itemObj = wrapper.optJSONObject("item") ?: continue
            val data = itemObj.optJSONObject("data") ?: continue
            val typeName = data.optString("__typename").trim()
            val uri = itemObj.optString("_uri").trim()
                .ifEmpty { data.optString("uri").trim() }
            val title = data.optString("name").trim().takeIf { it.isNotEmpty() } ?: continue

            when {
                typeName == "Playlist" || uri.startsWith("spotify:playlist:") -> {
                    val id = uri.substringAfter("spotify:playlist:").trim()
                    if (id.isNotEmpty() && seenIds.add("p:$id")) {
                        playlists += LibraryItemRef(id = id, title = title, isAlbum = false)
                    }
                }
                typeName == "Album" || uri.startsWith("spotify:album:") -> {
                    val id = uri.substringAfter("spotify:album:").trim()
                    if (id.isNotEmpty() && seenIds.add("a:$id")) {
                        albums += LibraryItemRef(id = id, title = title, isAlbum = true)
                    }
                }
            }
        }
        return playlists to albums
    }

    fun parseWebApiUserPlaylists(root: JSONObject): List<LibraryItemRef> {
        val out = mutableListOf<LibraryItemRef>()
        val seenIds = HashSet<String>()
        val items = root.optJSONArray("items") ?: return out
        for (i in 0 until items.length()) {
            val obj = items.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim().takeIf { it.isNotEmpty() } ?: continue
            val title = obj.optString("name").trim().takeIf { it.isNotEmpty() } ?: continue
            if (seenIds.add(id)) {
                out += LibraryItemRef(id = id, title = title, isAlbum = false)
            }
        }
        return out
    }

    fun parseWebApiSavedAlbums(root: JSONObject): List<LibraryItemRef> {
        val out = mutableListOf<LibraryItemRef>()
        val seenIds = HashSet<String>()
        val items = root.optJSONArray("items") ?: return out
        for (i in 0 until items.length()) {
            val albumObj = items.optJSONObject(i)?.optJSONObject("album") ?: continue
            val id = albumObj.optString("id").trim().takeIf { it.isNotEmpty() } ?: continue
            val title = albumObj.optString("name").trim().takeIf { it.isNotEmpty() } ?: continue
            if (seenIds.add(id)) {
                out += LibraryItemRef(id = id, title = title, isAlbum = true)
            }
        }
        return out
    }

    private fun formatFollowers(count: Long): String = when {
        count >= 1_000_000L -> "%.1fM followers".format(count / 1_000_000.0)
        count >= 1_000L -> "%.1fK followers".format(count / 1_000.0)
        else -> "$count followers"
    }
}
