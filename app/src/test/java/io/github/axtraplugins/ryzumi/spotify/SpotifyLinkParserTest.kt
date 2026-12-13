package io.github.axtraplugins.ryzumi.spotify

import frb.axtra.network.NetLink
import io.github.axtraplugins.ryzumi.spotify.parser.SpotifyLinkParser
import io.github.axtraplugins.ryzumi.spotify.spotify.SpotifyAuthManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpotifyLinkParserTest {
    @Test
    fun parsesTrackUrlsAndUris() {
        val expected = NetLink.Song("spotify:4cOdK2wGLETKBW3PvgPWqT", null)
        assertEquals(expected, SpotifyLinkParser.parse("https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT?si=abc"))
        assertEquals(expected, SpotifyLinkParser.parse("https://open.spotify.com/intl-id/track/4cOdK2wGLETKBW3PvgPWqT"))
        assertEquals(expected, SpotifyLinkParser.parse("https://open.spotify.com/embed/track/4cOdK2wGLETKBW3PvgPWqT"))
        assertEquals(expected, SpotifyLinkParser.parse("spotify:track:4cOdK2wGLETKBW3PvgPWqT"))
        assertEquals(expected, SpotifyLinkParser.parse("spotify:4cOdK2wGLETKBW3PvgPWqT"))
    }

    @Test
    fun parsesAlbumArtistAndPlaylistLinks() {
        assertEquals(
            NetLink.Album("2up3OPMp9Tb4dAKM2erWXQ"),
            SpotifyLinkParser.parse("https://open.spotify.com/album/2up3OPMp9Tb4dAKM2erWXQ"),
        )
        assertEquals(
            NetLink.Artist("0gxyHStUsqpMadRV0Di1Qt"),
            SpotifyLinkParser.parse("spotify:artist:0gxyHStUsqpMadRV0Di1Qt"),
        )
        assertEquals(
            NetLink.Playlist("37i9dQZF1DXcBWIGoYBM5M"),
            SpotifyLinkParser.parse("https://open.spotify.com/user/spotify/playlist/37i9dQZF1DXcBWIGoYBM5M"),
        )
    }

    @Test
    fun extractsShortUrlsAndSpDcCookies() {
        assertEquals(
            "https://spotify.link/abc123XYZ",
            SpotifyLinkParser.extractShortUrl("Check out https://spotify.link/abc123XYZ!"),
        )
        assertNull(SpotifyLinkParser.parse("not a spotify link"))

        assertEquals(
            "AQB12345678901234567890",
            SpotifyAuthManager.extractSpDcCookie("sp_t=foo; sp_dc=AQB12345678901234567890; sp_key=bar"),
        )
        assertEquals(
            "AQB12345678901234567890",
            SpotifyAuthManager.extractSpDcCookie("AQB12345678901234567890"),
        )
        assertNull(SpotifyAuthManager.extractSpDcCookie("sp_t=foo; sp_key=bar"))
    }
}
