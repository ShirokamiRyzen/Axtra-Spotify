package io.github.axtraplugins.ryzumi.spotify

import frb.axtra.network.NetKind
import frb.axtra.network.NetResult
import frb.axtra.network.NetTrack
import frb.axtra.network.NetUnavailable
import io.github.axtraplugins.ryzumi.spotify.config.AudioQuality
import io.github.axtraplugins.ryzumi.spotify.config.SpotifyConfig
import io.github.axtraplugins.ryzumi.spotify.config.StreamClientPreference
import io.github.axtraplugins.ryzumi.spotify.parser.SpotifyParsers
import io.github.axtraplugins.ryzumi.spotify.parser.SpotifyTrackMatcher
import io.github.axtraplugins.ryzumi.spotify.spotify.SpotifyTotp
import io.github.axtraplugins.ryzumi.spotify.stream.InnerTubeBridgeClient
import io.github.axtraplugins.ryzumi.spotify.stream.SpotifyStreamResolver
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyParsersTest {
    @Test
    fun parsesSearchSongsAndColorLyrics() {
        val searchJson = JSONObject(
            """
            {
              "tracks": {
                "items": [
                  {
                    "id": "4cOdK2wGLETKBW3PvgPWqT",
                    "name": "Never Gonna Give You Up",
                    "duration_ms": 213573,
                    "explicit": false,
                    "artists": [{"id": "0gxyHStUsqpMadRV0Di1Qt", "name": "Rick Astley"}],
                    "album": {
                      "id": "5Z9iiGl2FcIfa3BMiv6OIw",
                      "name": "Whenever You Need Somebody",
                      "release_date": "1987-11-12",
                      "images": [{"url": "https://i.scdn.co/image/large", "width": 640}]
                    }
                  }
                ]
              }
            }
            """.trimIndent(),
        )
        val results = SpotifyParsers.parseSearch(searchJson, NetKind.SONGS)
        assertEquals(1, results.size)
        val song = (results.first() as NetResult.Song).track
        assertEquals("spotify:large?t=4cOdK2wGLETKBW3PvgPWqT", song.uri)
        assertEquals("4cOdK2wGLETKBW3PvgPWqT", SpotifyParsers.extractTrackIdFromUri(song.uri))
        assertEquals("Never Gonna Give You Up", song.title)
        assertEquals("Rick Astley", song.artist)
        assertEquals(1987, song.year)
        assertEquals("https://i.scdn.co/image/large", song.thumbnail)

        val lyricsJson = JSONObject(
            """
            {
              "lyrics": {
                "syncType": "LINE_SYNCED",
                "providerDisplayName": "Musixmatch",
                "lines": [
                  {"startTimeMs": "18500", "words": "We're no strangers to love"},
                  {"startTimeMs": "22400", "words": "You know the rules and so do I"}
                ]
              }
            }
            """.trimIndent(),
        )
        val lyrics = SpotifyParsers.parseColorLyrics(lyricsJson)
        assertNotNull(lyrics)
        assertEquals("Musixmatch", lyrics!!.credit)
        assertTrue(lyrics.text.contains("[00:18.50] We're no strangers to love"))
        assertTrue(lyrics.text.contains("[00:22.40] You know the rules and so do I"))
    }

    @Test
    fun parsesTotpSecretsAndGeneratesSixDigitCode() {
        val raw = """[{"version": 59, "secret": [1, 2, 3]}, {"version": 61, "secret": [44, 55, 47, 42]}]"""
        val latest = SpotifyTotp.parseLatestSecretJson(raw)
        assertNotNull(latest)
        assertEquals(61, latest!!.version)

        val code = SpotifyTotp.generateCode(SpotifyTotp.FALLBACK_SECRET.secretBytes, 1_750_000_000_000L)
        assertEquals(6, code.length)
        assertTrue(code.all { it.isDigit() })
    }

    @Test
    fun trackMatcherPrefersOriginalOverSlowedRemix() {
        val candidates = listOf(
            SpotifyTrackMatcher.Candidate(
                videoId = "bad1",
                title = "Never Gonna Give You Up (Slowed + Reverb Remix)",
                artist = "Random DJ",
                album = null,
                durationMs = 260_000L,
                isOfficialSong = false,
            ),
            SpotifyTrackMatcher.Candidate(
                videoId = "good1",
                title = "Never Gonna Give You Up",
                artist = "Rick Astley",
                album = "Whenever You Need Somebody",
                durationMs = 213_000L,
                isOfficialSong = true,
            ),
        )
        val best = SpotifyTrackMatcher.selectBestMatch(
            targetTitle = "Never Gonna Give You Up",
            targetArtist = "Rick Astley",
            targetAlbum = "Whenever You Need Somebody",
            targetDurationMs = 213_573L,
            candidates = candidates,
        )
        assertNotNull(best)
        assertEquals("good1", best!!.videoId)
    }

    @Test
    fun parsesPathfinderSearchAndTrack() {
        val pfSearch = JSONObject(
            """
            {
              "data": {
                "searchV2": {
                  "tracksV2": {
                    "items": [
                      {
                        "item": {
                          "data": {
                            "id": "4cOdK2wGLETKBW3PvgPWqT",
                            "uri": "spotify:track:4cOdK2wGLETKBW3PvgPWqT",
                            "name": "Never Gonna Give You Up",
                            "duration": {"totalMilliseconds": 213573},
                            "contentRating": {"label": "NONE"},
                            "artists": {"items": [{"uri": "spotify:artist:0gxyHStUsqpMadRV0Di1Qt", "profile": {"name": "Rick Astley"}}]},
                            "albumOfTrack": {
                              "id": "6eUW0wxWtzkFdaEFsTJto6",
                              "name": "Whenever You Need Somebody",
                              "coverArt": {"sources": [{"url": "https://i.scdn.co/image/640", "width": 640}]}
                            }
                          }
                        }
                      }
                    ]
                  }
                }
              }
            }
            """.trimIndent(),
        )
        val results = SpotifyParsers.parsePathfinderSearch(pfSearch, NetKind.SONGS)
        assertEquals(1, results.size)
        val song = (results.first() as NetResult.Song).track
        assertEquals("spotify:640?t=4cOdK2wGLETKBW3PvgPWqT", song.uri)
        assertEquals("4cOdK2wGLETKBW3PvgPWqT", SpotifyParsers.extractTrackIdFromUri(song.uri))
        assertEquals("4cOdK2wGLETKBW3PvgPWqT", SpotifyParsers.extractTrackIdFromUri("spotify:4cOdK2wGLETKBW3PvgPWqT"))
        assertEquals("Never Gonna Give You Up", song.title)
        assertEquals("Rick Astley", song.artist)
        assertEquals(213573L, song.durationMs)
        assertEquals("https://i.scdn.co/image/640", song.thumbnail)
    }

    @Test
    fun normalizesAndAttachesIsrcOnNetTrack() {
        assertEquals("USUM71703861", SpotifyParsers.normalizeIsrc("us-um7-17-03861"))
        assertNull(SpotifyParsers.normalizeIsrc("not-an-isrc"))
        assertNull(SpotifyParsers.normalizeIsrc(""))

        val trackJson = JSONObject(
            """
            {
              "id": "4cOdK2wGLETKBW3PvgPWqT",
              "name": "Never Gonna Give You Up",
              "duration_ms": 213573,
              "external_ids": {"isrc": "gb-arl-93-00135"},
              "artists": [{"id": "0gxyHStUsqpMadRV0Di1Qt", "name": "Rick Astley"}],
              "album": {"id": "5Z9iiGl2FcIfa3BMiv6OIw", "name": "Whenever You Need Somebody"}
            }
            """.trimIndent(),
        )
        val extras = SpotifyParsers.parseTrackWithExtras(trackJson)
        assertNotNull(extras)
        assertEquals("GBARL9300135", extras!!.isrc)
        assertEquals("GBARL9300135", extras.track.isrc)
    }

    @Test
    fun parsesPathfinderArtistDescriptionAndRelated() {
        val overview = JSONObject(
            """
            {
              "data": {
                "artistUnion": {
                  "id": "0gxyHStUsqpMadRV0Di1Qt",
                  "profile": {
                    "name": "Rick Astley",
                    "biography": {
                      "text": "English singer &amp; songwriter known for <a href=\"spotify:track:4cOdK2wGLETKBW3PvgPWqT\">Never Gonna Give You Up</a>.<br/>Born in 1966."
                    }
                  },
                  "visuals": {
                    "avatarImage": {"sources": [{"url": "https://i.scdn.co/image/rick", "width": 640}]}
                  },
                  "relatedContent": {
                    "relatedArtists": {
                      "items": [
                        {
                          "id": "0gxyHStUsqpMadRV0Di1Qt",
                          "profile": {"name": "Rick Astley"}
                        },
                        {
                          "id": "2jzc5TC5TVFLXQlBNiIUzE",
                          "profile": {"name": "a-ha"},
                          "visuals": {"avatarImage": {"sources": [{"url": "https://i.scdn.co/image/aha", "width": 640}]}}
                        },
                        {
                          "uri": "spotify:artist:4bthk9UfsYUYdcFyqxmSUU",
                          "profile": {"name": "Tears For Fears"}
                        }
                      ]
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        )
        val artist = SpotifyParsers.parsePathfinderArtist(overview, "0gxyHStUsqpMadRV0Di1Qt")
        assertEquals("Rick Astley", artist.name)
        assertEquals(
            "English singer & songwriter known for Never Gonna Give You Up.\nBorn in 1966.",
            artist.description,
        )
        assertEquals(2, artist.related.size)
        assertEquals("2jzc5TC5TVFLXQlBNiIUzE", artist.related[0].id)
        assertEquals("a-ha", artist.related[0].name)
        assertEquals("https://i.scdn.co/image/aha", artist.related[0].thumbnail)
        assertEquals("4bthk9UfsYUYdcFyqxmSUU", artist.related[1].id)
        assertEquals("Tears For Fears", artist.related[1].name)
    }

    @Test
    fun classifiesPlayabilityFailuresToNetUnavailableReason() {
        assertEquals(
            NetUnavailable.Reason.REGION,
            SpotifyStreamResolver.classifyPlayabilityFailure("UNPLAYABLE", "The uploader has not made this video available in your country"),
        )
        assertEquals(
            NetUnavailable.Reason.REMOVED,
            SpotifyStreamResolver.classifyPlayabilityFailure("ERROR", "This video has been removed by the uploader"),
        )
        assertEquals(
            NetUnavailable.Reason.SIGN_IN,
            SpotifyStreamResolver.classifyPlayabilityFailure("LOGIN_REQUIRED", "Sign in to confirm your age"),
        )
        assertEquals(
            NetUnavailable.Reason.PLAN,
            SpotifyStreamResolver.classifyPlayabilityFailure("UNPLAYABLE", "This video is available to Music Premium members only"),
        )
        assertEquals(
            NetUnavailable.Reason.BUSY,
            SpotifyStreamResolver.classifyPlayabilityFailure("UNPLAYABLE", "Too many requests, please try again later"),
        )
    }

    @Test
    fun interleaveRoundRobinAlternatesAcrossArtists() {
        val a1 = NetTrack("spotify:t1", "Song A1", "Artist A", 180_000L, null)
        val a2 = NetTrack("spotify:t2", "Song A2", "Artist A", 180_000L, null)
        val b1 = NetTrack("spotify:t3", "Song B1", "Artist B", 180_000L, null)
        val c1 = NetTrack("spotify:t4", "Song C1", "Artist C", 180_000L, null)

        val interleaved = SpotifyNetworkSource.interleaveRoundRobin(
            listOf(listOf(a1, a2), emptyList(), listOf(b1), listOf(c1)),
        )
        assertEquals(listOf(a1, b1, c1, a2), interleaved)
    }

    @Test
    fun buildSimilarQueueExcludesSeedFiltersNoiseDedupsAndSpacesArtists() {
        val seed = NetTrack("spotify:large?t=seed1", "Orange", "7!!", 350_000L, null)
        val related = listOf(
            NetTrack("spotify:t_rel1", "Utakata Hanabi", "supercell", 360_000L, null),
            NetTrack("spotify:t_rel2", "Hikarunara", "Goose house", 253_000L, null),
            NetTrack("spotify:t_rel3", "Sparkle", "RADWIMPS", 410_000L, null),
            NetTrack("spotify:t_rel4", "Secret Base", "Cytharia", 330_000L, null),
            NetTrack("spotify:t_karaoke", "Orange (Karaoke Version)", "Party Tyme", 200_000L, null),
        )
        val seedArtistTracks = listOf(
            // Duplicate of seed by normalized title+artist (different track id) -> excluded
            NetTrack("spotify:large?t=seed_dup", "Orange (Acoustic)", "7!!", 350_000L, null),
            NetTrack("spotify:t_s1", "Lovers", "7!!", 230_000L, null),
            NetTrack("spotify:t_s2", "Bye Bye", "7!!", 240_000L, null),
            NetTrack("spotify:t_s3", "Rewind", "7!!", 250_000L, null),
            NetTrack("spotify:t_s4", "Start Line", "7!!", 260_000L, null),
        )
        val fallback = listOf(
            // Duplicate of t_rel1 by track id -> excluded
            NetTrack("spotify:small?t=t_rel1", "Utakata Hanabi", "supercell", 360_000L, null),
            NetTrack("spotify:t_fb1", "Kataomoi", "Aimer", 207_000L, null),
        )

        val queue = SpotifyNetworkSource.buildSimilarQueue(
            seedTrackId = "seed1",
            seedTrack = seed,
            primaryTracks = emptyList(),
            relatedArtistTracks = related,
            seedArtistTracks = seedArtistTracks,
            fallbackTracks = fallback,
            pureMode = false,
        )

        assertTrue(queue.none { it.uri.contains("seed_dup") })
        assertTrue(queue.none { it.uri == "spotify:t_karaoke" })
        assertTrue(queue.none { it.uri == "spotify:small?t=t_rel1" })
        assertTrue(queue.any { it.uri == "spotify:t_fb1" })
        // Seed artist should be capped and spaced while other artists are available
        val headArtists = queue.take(7).map { it.artist }
        assertTrue(headArtists.count { it == "7!!" } <= 2)
        for (i in 0 until 6) {
            assertTrue("Adjacent duplicate artist at index $i", queue[i].artist != queue[i + 1].artist)
        }
    }

    @Test
    fun buildSimilarQueuePureModePreservesExactSpotifyOrder() {
        val seed = NetTrack("spotify:large?t=seed1", "Orange", "7!!", 350_000L, null)
        val primary = (1..16).map { idx ->
            NetTrack("spotify:p$idx", "Radio Track $idx", if (idx <= 3) "7!!" else "Artist $idx", 210_000L, null)
        }
        val related = listOf(NetTrack("spotify:rel1", "Related 1", "Other", 200_000L, null))

        val queue = SpotifyNetworkSource.buildSimilarQueue(
            seedTrackId = "seed1",
            seedTrack = seed,
            primaryTracks = primary,
            relatedArtistTracks = related,
            seedArtistTracks = emptyList(),
            fallbackTracks = emptyList(),
            pureMode = true,
        )

        assertEquals(primary.map { it.uri }, queue.map { it.uri })

        val smallPrimary = primary.take(3)
        val fallbackQueue = SpotifyNetworkSource.buildSimilarQueue(
            seedTrackId = "seed1",
            seedTrack = seed,
            primaryTracks = smallPrimary,
            relatedArtistTracks = related,
            seedArtistTracks = emptyList(),
            fallbackTracks = emptyList(),
            pureMode = true,
        )
        assertEquals(
            (smallPrimary + related).map { it.uri },
            fallbackQueue.map { it.uri },
        )
    }

    @Test
    fun parseSeedToPlaylistExtractsRadioPlaylistId() {
        val json = JSONObject(
            """
            {
              "mediaItems": [
                { "uri": "spotify:playlist:37i9dQZF1E8AbCdEfGhIjK" }
              ]
            }
            """.trimIndent(),
        )
        assertEquals("37i9dQZF1E8AbCdEfGhIjK", SpotifyParsers.parseSeedToPlaylistId(json))
        assertNull(SpotifyParsers.parseSeedToPlaylistId(JSONObject("{}")))
    }

    @Test
    fun innerTubeSearchFallsBackToYoutubeiWhenMusicYoutubeReturns403() {
        val searchJson = JSONObject(
            """
            {
              "contents": {
                "tabbedSearchResultsRenderer": {
                  "tabs": [{
                    "tabRenderer": {
                      "content": {
                        "sectionListRenderer": {
                          "contents": [{
                            "musicShelfRenderer": {
                              "contents": [{
                                "musicResponsiveListItemRenderer": {
                                  "playlistItemData": { "videoId": "dQw4w9WgXcQ" },
                                  "flexColumns": [
                                    { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Never Gonna Give You Up" }] } } },
                                    { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Rick Astley" }, { "text": " • " }, { "text": "3:33" }] } } }
                                  ]
                                }
                              }]
                            }
                          }]
                        }
                      }
                    }
                  }]
                }
              }
            }
            """.trimIndent(),
        ).toString()

        val fakeHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    url.contains("sw.js_data") -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(")]}'\n[[null,null,[[[\"\",null,null,null,null,null,null,null,null,null,null,null,null,\"CgtestVisitor\"]]]]]".toResponseBody("application/json".toMediaType()))
                        .build()
                    url.startsWith("https://music.youtube.com/youtubei/v1/search") -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(403)
                        .message("Forbidden")
                        .body("Forbidden".toResponseBody("text/plain".toMediaType()))
                        .build()
                    url.startsWith("https://youtubei.googleapis.com/youtubei/v1/search") -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(searchJson.toResponseBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                    else -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                }
            }
            .build()

        val cfg = object : SpotifyConfig {
            override val audioQuality = AudioQuality.AUTO
            override val streamClient = StreamClientPreference.AUTO
            override val cookie: String? = null
            override val languageCode = "en"
            override val countryCode = "US"
        }
        val bridge = InnerTubeBridgeClient(cfg, http = fakeHttp)
        val candidates = bridge.searchCandidates("Never Gonna Give You Up Rick Astley", videosOnly = false)
        assertEquals(1, candidates.size)
        assertEquals("dQw4w9WgXcQ", candidates[0].videoId)
        assertEquals("Never Gonna Give You Up", candidates[0].title)
    }

    @Test
    fun innerTubeSearchFallsBackToWebHtmlWhenInnerTubeReturns403() {
        val htmlWithInitialData = """
            <html><head></head><body><script>var ytInitialData = {
              "contents": {
                "twoColumnSearchResultsRenderer": {
                  "primaryContents": {
                    "sectionListRenderer": {
                      "contents": [{
                        "itemSectionRenderer": {
                          "contents": [
                            {
                              "videoRenderer": {
                                "videoId": "fHI8X4OXluQ",
                                "title": { "runs": [{ "text": "The Weeknd - Blinding Lights (Official Audio)" }] },
                                "ownerText": { "runs": [{ "text": "The Weeknd" }] },
                                "lengthText": { "simpleText": "3:24" }
                              }
                            },
                            {
                              "videoRenderer": {
                                "videoId": "topicVid1",
                                "title": { "runs": [{ "text": "Blinding Lights" }] },
                                "ownerText": { "runs": [{ "text": "The Weeknd - Topic" }] },
                                "lengthText": { "simpleText": "3:20" }
                              }
                            }
                          ]
                        }
                      }]
                    }
                  }
                }
              }
            };</script></body></html>
        """.trimIndent()

        val fakeHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    url.contains("sw.js_data") -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(")]}'\n[[null,null,[[[\"\",null,null,null,null,null,null,null,null,null,null,null,null,\"CgtestVisitor\"]]]]]".toResponseBody("application/json".toMediaType()))
                        .build()
                    url.contains("/youtubei/v1/search") -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(403)
                        .message("Forbidden")
                        .body("Forbidden".toResponseBody("text/plain".toMediaType()))
                        .build()
                    url.startsWith("https://www.youtube.com/results") -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(htmlWithInitialData.toResponseBody("text/html; charset=utf-8".toMediaType()))
                        .build()
                    else -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                }
            }
            .build()

        val cfg = object : SpotifyConfig {
            override val audioQuality = AudioQuality.AUTO
            override val streamClient = StreamClientPreference.AUTO
            override val cookie: String? = null
            override val languageCode = "en"
            override val countryCode = "US"
        }
        val bridge = InnerTubeBridgeClient(cfg, http = fakeHttp)
        val candidates = bridge.searchCandidates("Blinding Lights The Weeknd", videosOnly = false)
        assertEquals(2, candidates.size)
        assertTrue(candidates.all { it.isOfficialSong })
        assertEquals("fHI8X4OXluQ", candidates[0].videoId)
        assertEquals("topicVid1", candidates[1].videoId)
    }

    @Test
    fun probeRangeRetriesFromStartOnHttp416() {
        val requestedRanges = mutableListOf<String>()
        val fakeProbeHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val range = req.header("Range").orEmpty()
                requestedRanges += range
                val code = if (range == "bytes=1200000-1200000") 416 else 206
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 206) "Partial Content" else "Range Not Satisfiable")
                    .body("".toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }
            .build()

        val cfg = object : SpotifyConfig {
            override val audioQuality = AudioQuality.AUTO
            override val streamClient = StreamClientPreference.AUTO
            override val cookie: String? = null
            override val languageCode = "en"
            override val countryCode = "US"
        }
        val bridge = InnerTubeBridgeClient(cfg, plainProbeHttp = fakeProbeHttp)
        val status = bridge.probeRange("https://cdn.example.com/audio.m4a", contentLength = -1L)
        assertEquals(206, status)
        assertEquals(listOf("bytes=1200000-1200000", "bytes=0-1023"), requestedRanges)
    }

    @Test
    fun resolveAudioRetriesNextMatchedCandidateWhenFirstIsUnplayable() {
        val searchJson = JSONObject(
            """
            {
              "contents": {
                "tabbedSearchResultsRenderer": {
                  "tabs": [{
                    "tabRenderer": {
                      "content": {
                        "sectionListRenderer": {
                          "contents": [{
                            "musicShelfRenderer": {
                              "contents": [
                                {
                                  "musicResponsiveListItemRenderer": {
                                    "playlistItemData": { "videoId": "badVideo1" },
                                    "flexColumns": [
                                      { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Blinding Lights" }] } } },
                                      { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "The Weeknd" }, { "text": " • " }, { "text": "3:20" }] } } }
                                    ]
                                  }
                                },
                                {
                                  "musicResponsiveListItemRenderer": {
                                    "playlistItemData": { "videoId": "goodVideo2" },
                                    "flexColumns": [
                                      { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Blinding Lights" }] } } },
                                      { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "The Weeknd" }, { "text": " • " }, { "text": "3:21" }] } } }
                                    ]
                                  }
                                }
                              ]
                            }
                          }]
                        }
                      }
                    }
                  }]
                }
              }
            }
            """.trimIndent(),
        ).toString()

        val fakeHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    url.contains("sw.js_data") -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(")]}'\n[[null,null,[[[\"\",null,null,null,null,null,null,null,null,null,null,null,null,\"CgtestVisitor\"]]]]]".toResponseBody("application/json".toMediaType()))
                        .build()
                    url.contains("/youtubei/v1/search") -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(searchJson.toResponseBody("application/json".toMediaType()))
                        .build()
                    url.contains("/youtubei/v1/player") -> {
                        val bodyBuffer = okio.Buffer()
                        req.body?.writeTo(bodyBuffer)
                        val bodyStr = bodyBuffer.readUtf8()
                        val respBody = if (bodyStr.contains("badVideo1")) {
                            """{"playabilityStatus":{"status":"UNPLAYABLE","reason":"Video unavailable"}}"""
                        } else {
                            """
                            {
                              "playabilityStatus":{"status":"OK"},
                              "videoDetails":{"lengthSeconds":"201"},
                              "streamingData":{
                                "expiresInSeconds":"21540",
                                "adaptiveFormats":[
                                  {"itag":251,"mimeType":"audio/webm; codecs=\"opus\"","bitrate":140000,"contentLength":"3200000","url":"https://cdn.example.com/good2.webm"}
                                ]
                              }
                            }
                            """.trimIndent()
                        }
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(respBody.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    else -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                }
            }
            .build()

        val fakeProbe = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(206)
                    .message("Partial Content")
                    .body("x".toResponseBody("audio/webm".toMediaType()))
                    .build()
            }
            .build()

        val cfg = object : SpotifyConfig {
            override val audioQuality = AudioQuality.AUTO
            override val streamClient = StreamClientPreference.AUTO
            override val cookie: String? = null
            override val languageCode = "en"
            override val countryCode = "US"
        }
        val bridge = InnerTubeBridgeClient(cfg, http = fakeHttp, plainProbeHttp = fakeProbe)
        val resolver = SpotifyStreamResolver(bridge, cfg)
        val track = NetTrack("spotify:t1", "Blinding Lights", "The Weeknd", 200_000L, null)
        val stream = resolver.resolveAudio("t1", track)
        assertEquals("https://cdn.example.com/good2.webm", stream.uri)
    }
}
