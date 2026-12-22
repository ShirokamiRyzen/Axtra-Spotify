package io.github.axtraplugins.ryzumi.spotify

import io.github.axtraplugins.ryzumi.spotify.parser.SpotifyParsers
import io.github.axtraplugins.ryzumi.spotify.spotify.SpotifyAuthManager
import io.github.axtraplugins.ryzumi.spotify.update.PluginUpdateChecker
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginFeaturesTest {

    @Test
    fun sanitizeCookieHeaderAndExtractSpDcWorks() {
        val raw = "Cookie: sp_t=abc\u0001def; \r\nsp_dc=AQB_VALID_TOKEN_1234567890\u0000\u007F\nsp_key=xyz"
        val cleaned = SpotifyAuthManager.sanitizeCookieHeader(raw)
        assertEquals("sp_t=abcdef; sp_dc=AQB_VALID_TOKEN_1234567890; sp_key=xyz", cleaned)
        assertEquals("AQB_VALID_TOKEN_1234567890", SpotifyAuthManager.extractSpDcCookie(cleaned))

        val rawTokenOnly = "AQB_DIRECT_TOKEN_1234567890\u0001\n"
        assertEquals("AQB_DIRECT_TOKEN_1234567890", SpotifyAuthManager.extractSpDcCookie(rawTokenOnly))
        assertEquals("sp_dc=AQB_DIRECT_TOKEN_1234567890", SpotifyAuthManager.normalizeCookieHeader(rawTokenOnly))
    }

    @Test
    fun parseProfileExtractsNameHandleAndAvatar() {
        val pathfinderJson = JSONObject(
            """
            {
              "data": {
                "me": {
                  "profile": {
                    "name": "Fatih Firdaus",
                    "username": "fatih123",
                    "avatar": {
                      "sources": [
                        { "url": "https://i.scdn.co/image/small", "width": 64 },
                        { "url": "https://i.scdn.co/image/large", "width": 300 }
                      ]
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        )
        val pfInfo = SpotifyParsers.parsePathfinderProfile(pathfinderJson)
        assertNotNull(pfInfo)
        assertEquals("Fatih Firdaus", pfInfo?.name)
        assertEquals("@fatih123", pfInfo?.handle)
        assertEquals("https://i.scdn.co/image/large", pfInfo?.avatarUrl)

        val webApiJson = JSONObject(
            """
            {
              "id": "fatih_web",
              "display_name": "Fatih",
              "images": [
                { "url": "https://i.scdn.co/image/web_avatar", "width": 300 }
              ]
            }
            """.trimIndent(),
        )
        val webInfo = SpotifyParsers.parseWebApiProfile(webApiJson)
        assertNotNull(webInfo)
        assertEquals("Fatih", webInfo?.name)
        assertEquals("@fatih_web", webInfo?.handle)
        assertEquals("https://i.scdn.co/image/web_avatar", webInfo?.avatarUrl)
    }

    @Test
    fun parseLibraryItemsExtractsPlaylistsAndAlbums() {
        val libraryV3Json = JSONObject(
            """
            {
              "data": {
                "me": {
                  "libraryV3": {
                    "items": [
                      {
                        "item": {
                          "_uri": "spotify:playlist:37i9dQZF1DXcBWIGoYBM5M",
                          "data": { "__typename": "Playlist", "name": "Today's Top Hits" }
                        }
                      },
                      {
                        "item": {
                          "_uri": "spotify:album:4aawyAB9vmqN3uQ7FjRGTy",
                          "data": { "__typename": "Album", "name": "Global Warming" }
                        }
                      },
                      {
                        "item": {
                          "_uri": "spotify:artist:0TnOYISbd1XYRBk9myaseg",
                          "data": { "__typename": "Artist", "name": "Pitbull" }
                        }
                      }
                    ]
                  }
                }
              }
            }
            """.trimIndent(),
        )
        val (playlists, albums) = SpotifyParsers.parsePathfinderLibraryV3(libraryV3Json)
        assertEquals(1, playlists.size)
        assertEquals("37i9dQZF1DXcBWIGoYBM5M", playlists[0].id)
        assertEquals("Today's Top Hits", playlists[0].title)
        assertEquals(1, albums.size)
        assertEquals("4aawyAB9vmqN3uQ7FjRGTy", albums[0].id)
        assertEquals("Global Warming", albums[0].title)

        val webPlaylists = SpotifyParsers.parseWebApiUserPlaylists(
            JSONObject("""{"items": [{"id": "pl1", "name": "My Mix"}]}"""),
        )
        assertEquals(1, webPlaylists.size)
        assertEquals("pl1", webPlaylists[0].id)

        val webAlbums = SpotifyParsers.parseWebApiSavedAlbums(
            JSONObject("""{"items": [{"album": {"id": "alb1", "name": "Saved Album"}}]}"""),
        )
        assertEquals(1, webAlbums.size)
        assertEquals("alb1", webAlbums[0].id)
    }

    @Test
    fun updateCheckerComparesFormatsAndParsesRelease() {
        assertTrue(PluginUpdateChecker.isNewerVersion("1.1.0", "v1.2.0"))
        assertFalse(PluginUpdateChecker.isNewerVersion("1.2.0", "v1.2.0"))

        val releaseJson = JSONObject(
            """
            {
              "tag_name": "v1.2.0",
              "html_url": "https://github.com/ShirokamiRyzen/Axtra-Spotify/releases/tag/v1.2.0",
              "draft": false,
              "body": "## Spotify for Axtra v1.2.0\n\n### Changes\n- feat: add Spotify login (abc1234)\n\n### Requirements\n- **Axtra MP** (versionCode 20+)\n**Full Changelog**: https://github.com/ShirokamiRyzen/Axtra-Spotify/compare/v1.1.0...v1.2.0",
              "assets": [
                {
                  "name": "axtra-spotify-v1.2.0-universal.apk",
                  "browser_download_url": "https://example.com/spotify.apk"
                }
              ]
            }
            """.trimIndent(),
        )
        val release = PluginUpdateChecker.parseLatestRelease(releaseJson)
        assertNotNull(release)
        assertEquals("https://example.com/spotify.apk", release?.apkDownloadUrl)
        assertEquals(
            "What's new:\n• feat: add Spotify login",
            PluginUpdateChecker.formatReleaseNotes(release?.notes, maxLines = 6),
        )
        assertNull(PluginUpdateChecker.parseLatestRelease(JSONObject("""{"tag_name": "v1.3.0", "draft": true}""")))
    }
}
