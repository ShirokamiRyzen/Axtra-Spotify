package io.github.axtraplugins.ryzumi.spotify

import frb.axtra.network.NetKind
import frb.axtra.network.NetResult
import frb.axtra.network.NetUnavailable
import io.github.axtraplugins.ryzumi.spotify.parser.SpotifyParsers
import io.github.axtraplugins.ryzumi.spotify.parser.SpotifyTrackMatcher
import io.github.axtraplugins.ryzumi.spotify.spotify.SpotifyTotp
import io.github.axtraplugins.ryzumi.spotify.stream.SpotifyStreamResolver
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
}
