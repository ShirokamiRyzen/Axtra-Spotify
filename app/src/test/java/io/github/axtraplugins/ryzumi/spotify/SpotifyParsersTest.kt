package io.github.axtraplugins.ryzumi.spotify

import frb.axtra.network.NetKind
import frb.axtra.network.NetResult
import io.github.axtraplugins.ryzumi.spotify.parser.SpotifyParsers
import io.github.axtraplugins.ryzumi.spotify.parser.SpotifyTrackMatcher
import io.github.axtraplugins.ryzumi.spotify.spotify.SpotifyTotp
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
}
