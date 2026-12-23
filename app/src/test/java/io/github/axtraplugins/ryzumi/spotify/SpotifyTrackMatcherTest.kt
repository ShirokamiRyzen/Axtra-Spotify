package io.github.axtraplugins.ryzumi.spotify

import io.github.axtraplugins.ryzumi.spotify.config.SpotifyConfig
import io.github.axtraplugins.ryzumi.spotify.config.AudioQuality
import io.github.axtraplugins.ryzumi.spotify.config.StreamClientPreference
import io.github.axtraplugins.ryzumi.spotify.parser.SpotifyTrackMatcher
import io.github.axtraplugins.ryzumi.spotify.stream.InnerTubeBridgeClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SpotifyTrackMatcherTest {

    @Test
    fun rejectsDifferentTitleEvenWhenArtistAlbumAndDurationMatch() {
        val candidates = listOf(
            SpotifyTrackMatcher.Candidate(
                videoId = "wrongSong",
                title = "Save Your Tears",
                artist = "The Weeknd",
                album = "After Hours",
                durationMs = 200_000L,
                isOfficialSong = true,
            ),
        )
        val best = SpotifyTrackMatcher.selectBestMatch(
            targetTitle = "Blinding Lights",
            targetArtist = "The Weeknd",
            targetAlbum = "After Hours",
            targetDurationMs = 200_040L,
            candidates = candidates,
        )
        assertNull("Must not fall back to a different song title", best)
    }

    @Test
    fun rejectsPartialSingleAndTwoWordFalseMatches() {
        val stayCandidates = listOf(
            SpotifyTrackMatcher.Candidate(
                videoId = "wrong1",
                title = "Stay With Me",
                artist = "The Kid LAROI",
                album = null,
                durationMs = 141_000L,
                isOfficialSong = true,
            ),
        )
        assertNull(
            SpotifyTrackMatcher.selectBestMatch(
                targetTitle = "Stay",
                targetArtist = "The Kid LAROI, Justin Bieber",
                targetAlbum = null,
                targetDurationMs = 141_806L,
                candidates = stayCandidates,
            ),
        )

        val badGuyCandidates = listOf(
            SpotifyTrackMatcher.Candidate(
                videoId = "wrong2",
                title = "Bad Blood",
                artist = "Billie Eilish",
                album = null,
                durationMs = 194_000L,
                isOfficialSong = true,
            ),
        )
        assertNull(
            SpotifyTrackMatcher.selectBestMatch(
                targetTitle = "Bad Guy",
                targetArtist = "Billie Eilish",
                targetAlbum = null,
                targetDurationMs = 194_088L,
                candidates = badGuyCandidates,
            ),
        )
    }

    @Test
    fun rejectsSameTitleByDifferentArtistWhenDurationDiffers() {
        val candidates = listOf(
            SpotifyTrackMatcher.Candidate(
                videoId = "wrongArtist",
                title = "Hello",
                artist = "Lionel Richie",
                album = "Can't Slow Down",
                durationMs = 248_000L,
                isOfficialSong = true,
            ),
        )
        val best = SpotifyTrackMatcher.selectBestMatch(
            targetTitle = "Hello",
            targetArtist = "Adele",
            targetAlbum = "25",
            targetDurationMs = 295_502L,
            candidates = candidates,
        )
        assertNull(best)
    }

    @Test
    fun matchesRemasteredFeaturedDiacriticsAndArtistPrefixedTitles() {
        val remasterMatch = SpotifyTrackMatcher.selectBestMatch(
            targetTitle = "Bohemian Rhapsody - Remastered 2011",
            targetArtist = "Queen",
            targetAlbum = "A Night At The Opera",
            targetDurationMs = 354_320L,
            candidates = listOf(
                SpotifyTrackMatcher.Candidate(
                    videoId = "queen1",
                    title = "Bohemian Rhapsody",
                    artist = "Queen",
                    album = "A Night At The Opera",
                    durationMs = 355_000L,
                    isOfficialSong = true,
                ),
            ),
        )
        assertEquals("queen1", remasterMatch?.videoId)

        val featAndDiacriticMatch = SpotifyTrackMatcher.selectBestMatch(
            targetTitle = "Señorita (with Camila Cabello)",
            targetArtist = "Shawn Mendes, Camila Cabello",
            targetAlbum = null,
            targetDurationMs = 190_800L,
            candidates = listOf(
                SpotifyTrackMatcher.Candidate(
                    videoId = "senorita1",
                    title = "Shawn Mendes - Senorita (Official Music Video)",
                    artist = "ShawnMendesVEVO",
                    album = null,
                    durationMs = 191_000L,
                    isOfficialSong = false,
                ),
            ),
        )
        assertEquals("senorita1", featAndDiacriticMatch?.videoId)
    }

    @Test
    fun splitArtistsPreservesLetterXInsideNames() {
        assertEquals(listOf("alex warren"), SpotifyTrackMatcher.splitArtists("Alex Warren"))
        assertEquals(listOf("rex orange county"), SpotifyTrackMatcher.splitArtists("Rex Orange County"))
        assertEquals(listOf("charli xcx"), SpotifyTrackMatcher.splitArtists("Charli xcx"))
        assertEquals(listOf("artist a", "artist b"), SpotifyTrackMatcher.splitArtists("Artist A x Artist B"))
    }

    @Test
    fun matchesCjkTitle() {
        val match = SpotifyTrackMatcher.selectBestMatch(
            targetTitle = "夜に駆ける",
            targetArtist = "YOASOBI",
            targetAlbum = "THE BOOK",
            targetDurationMs = 261_000L,
            candidates = listOf(
                SpotifyTrackMatcher.Candidate(
                    videoId = "yoasobi1",
                    title = "夜に駆ける",
                    artist = "YOASOBI",
                    album = "THE BOOK",
                    durationMs = 261_000L,
                    isOfficialSong = true,
                ),
            ),
        )
        assertEquals("yoasobi1", match?.videoId)
    }

    @Test
    fun parsesIndonesianInnerTubeSubtitleWithoutUsingLaguAsArtist() {
        val dummyConfig = object : SpotifyConfig {
            override val cookie: String? = null
            override val countryCode: String = "ID"
            override val languageCode: String = "id"
            override val audioQuality: AudioQuality = AudioQuality.AUTO
            override val streamClient: StreamClientPreference = StreamClientPreference.AUTO
        }
        val client = InnerTubeBridgeClient(dummyConfig)
        val searchJson = JSONObject(
            """
            {
              "contents": {
                "tabbedSearchResultsRenderer": {
                  "tabs": [
                    {
                      "tabRenderer": {
                        "content": {
                          "sectionListRenderer": {
                            "contents": [
                              {
                                "musicShelfRenderer": {
                                  "contents": [
                                    {
                                      "musicResponsiveListItemRenderer": {
                                        "playlistItemData": { "videoId": "dQw4w9WgXcQ" },
                                        "flexColumns": [
                                          {
                                            "musicResponsiveListItemFlexColumnRenderer": {
                                              "text": {
                                                "runs": [{ "text": "Never Gonna Give You Up" }]
                                              }
                                            }
                                          },
                                          {
                                            "musicResponsiveListItemFlexColumnRenderer": {
                                              "text": {
                                                "runs": [
                                                  { "text": "Lagu" },
                                                  { "text": " • " },
                                                  {
                                                    "text": "Rick Astley",
                                                    "navigationEndpoint": {
                                                      "browseEndpoint": {
                                                        "browseEndpointContextSupportedConfigs": {
                                                          "browseEndpointContextMusicConfig": {
                                                            "pageType": "MUSIC_PAGE_TYPE_ARTIST"
                                                          }
                                                        }
                                                      }
                                                    }
                                                  },
                                                  { "text": " • " },
                                                  {
                                                    "text": "Whenever You Need Somebody",
                                                    "navigationEndpoint": {
                                                      "browseEndpoint": {
                                                        "browseEndpointContextSupportedConfigs": {
                                                          "browseEndpointContextMusicConfig": {
                                                            "pageType": "MUSIC_PAGE_TYPE_ALBUM"
                                                          }
                                                        }
                                                      }
                                                    }
                                                  },
                                                  { "text": " • " },
                                                  { "text": "3:33" }
                                                ]
                                              }
                                            }
                                          }
                                        ]
                                      }
                                    }
                                  ]
                                }
                              }
                            ]
                          }
                        }
                      }
                    }
                  ]
                }
              }
            }
            """.trimIndent(),
        )

        val candidates = client.parseSearchCandidates(searchJson, isOfficialSong = true)
        assertEquals(1, candidates.size)
        val c = candidates.first()
        assertEquals("dQw4w9WgXcQ", c.videoId)
        assertEquals("Never Gonna Give You Up", c.title)
        assertEquals("Rick Astley", c.artist)
        assertEquals("Whenever You Need Somebody", c.album)
        assertEquals(213_000L, c.durationMs)
    }

    @Test
    fun parsesIndonesianDotFormattedDurations() {
        val dummyConfig = object : SpotifyConfig {
            override val cookie: String? = null
            override val countryCode: String = "ID"
            override val languageCode: String = "id"
            override val audioQuality: AudioQuality = AudioQuality.AUTO
            override val streamClient: StreamClientPreference = StreamClientPreference.AUTO
        }
        val client = InnerTubeBridgeClient(dummyConfig)
        assertEquals(351_000L, client.parseDurationMs("5.51"))
        assertEquals(247_000L, client.parseDurationMs("4.07"))
        assertEquals(3_750_000L, client.parseDurationMs("1.02.30"))
        assertEquals(351_000L, client.parseDurationMs("5:51"))
        assertEquals(0L, client.parseDurationMs("1.2M views"))
        assertEquals(0L, client.parseDurationMs("2.99"))
    }

    @Test
    fun matchesSevenOopsOrangeDualScriptOverWrongOrangeTracks() {
        val candidates = listOf(
            SpotifyTrackMatcher.Candidate(
                videoId = "O48gok_FLCg",
                title = "オレンジ - Orange",
                artist = "seven oops",
                album = "Setsunaemotion",
                durationMs = 351_000L, // 5:51
                isOfficialSong = true,
            ),
            SpotifyTrackMatcher.Candidate(
                videoId = "gWlJcHqTnMc",
                title = "オレンジ - Orange",
                artist = "Fumiya Sashida",
                album = "Orange",
                durationMs = 352_000L, // 5:52
                isOfficialSong = true,
            ),
            SpotifyTrackMatcher.Candidate(
                videoId = "3PVeLJzL03Y",
                title = "オレンジ（オーケストラver.） - Orange (Orchestra Version)",
                artist = "seven oops",
                album = "Anipps",
                durationMs = 361_000L, // 6:01
                isOfficialSong = true,
            ),
            SpotifyTrackMatcher.Candidate(
                videoId = "Co2M2g7e6J4",
                title = "オレンジ",
                artist = "KK",
                album = "BEST OF KKBOX",
                durationMs = 247_000L, // 4:07
                isOfficialSong = true,
            ),
        )

        val best = SpotifyTrackMatcher.selectBestMatch(
            targetTitle = "オレンジ",
            targetArtist = "7!!",
            targetAlbum = "アニップス",
            targetDurationMs = 350_000L, // 5:50
            candidates = candidates,
        )
        assertNotNull(best)
        assertEquals("O48gok_FLCg", best!!.videoId)

        // Ensure wrong-artist wrong-duration exact title ("KK - オレンジ", 4:07) is rejected on its own
        val wrongOnly = SpotifyTrackMatcher.selectBestMatch(
            targetTitle = "オレンジ",
            targetArtist = "7!!",
            targetAlbum = "アニップス",
            targetDurationMs = 350_000L,
            candidates = listOf(candidates.last()),
        )
        assertNull(wrongOnly)
    }

    @Test
    fun matchesWebHtmlUploadTitlesWithArtistAndUnbracketedSuffix() {
        val komangMatch = SpotifyTrackMatcher.selectBestMatch(
            targetTitle = "Komang",
            targetArtist = "Raim Laode",
            targetAlbum = null,
            targetDurationMs = 222_000L,
            candidates = listOf(
                SpotifyTrackMatcher.Candidate(
                    videoId = "fKRtnMYMW08",
                    title = "KOMANG - RAIM LAODE LYRIC OFFICIAL",
                    artist = "Raim Laode",
                    album = null,
                    durationMs = 239_000L,
                    isOfficialSong = false,
                ),
            ),
        )
        assertNotNull(komangMatch)
        assertEquals("fKRtnMYMW08", komangMatch!!.videoId)

        val weekndMatch = SpotifyTrackMatcher.selectBestMatch(
            targetTitle = "Blinding Lights",
            targetArtist = "The Weeknd",
            targetAlbum = "After Hours",
            targetDurationMs = 200_040L,
            candidates = listOf(
                SpotifyTrackMatcher.Candidate(
                    videoId = "fHI8X4OXluQ",
                    title = "The Weeknd - Blinding Lights (Official Audio)",
                    artist = "The Weeknd",
                    album = null,
                    durationMs = 204_000L,
                    isOfficialSong = true,
                ),
            ),
        )
        assertNotNull(weekndMatch)
        assertEquals("fHI8X4OXluQ", weekndMatch!!.videoId)
    }
}
