package io.github.axtraplugins.ryzumi.spotify

import frb.axtra.network.NetTrack
import io.github.axtraplugins.ryzumi.spotify.config.AudioQuality
import io.github.axtraplugins.ryzumi.spotify.config.SpotifyConfig
import io.github.axtraplugins.ryzumi.spotify.config.StreamClientPreference
import io.github.axtraplugins.ryzumi.spotify.stream.InnerTubeBridgeClient
import io.github.axtraplugins.ryzumi.spotify.stream.InvidiousFallbackClient
import io.github.axtraplugins.ryzumi.spotify.stream.SpotifyStreamResolver
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class RustifyStreamResolverTest {

    private val testConfig = object : SpotifyConfig {
        override val audioQuality: AudioQuality = AudioQuality.AUTO
        override val streamClient: StreamClientPreference = StreamClientPreference.AUTO
        override val cookie: String? = null
        override val languageCode: String = "en"
        override val countryCode: String = "US"
    }

    @Test
    fun detectsCutExperimentFexpInUrl() {
        assertTrue(InnerTubeBridgeClient.isCutExperimentUrl("https://rr1.googlevideo.com/videoplayback?fexp=1,52227522,2"))
        assertTrue(InnerTubeBridgeClient.isCutExperimentUrl("https://rr1.googlevideo.com/videoplayback?fexp=1%2C52227522&itag=251"))
        assertFalse(InnerTubeBridgeClient.isCutExperimentUrl("https://rr1.googlevideo.com/videoplayback?fexp=1,99999999"))
        assertFalse(InnerTubeBridgeClient.isCutExperimentUrl("https://rr1.googlevideo.com/videoplayback?itag=251"))
    }

    @Test
    fun extractsCompanionsFromCspCorrectly() {
        val client = InvidiousFallbackClient()
        val csp = "default-src 'self'; media-src https://comp1.example.com:443/ https://*.googlevideo.com https://youtube.com https://comp2.example.com; connect-src 'self' https://comp1.example.com https://www.youtube.com"
        val companions = client.companionsFor("https://inv.example.com/", csp)
        assertEquals(
            listOf(
                "https://comp1.example.com",
                "https://comp2.example.com",
                "https://inv.example.com",
            ),
            companions,
        )
    }

    @Test
    fun picksBestAudioFromInvidiousResponse() {
        val client = InvidiousFallbackClient()
        val json = """
            {
              "adaptiveFormats": [
                {"type": "video/mp4", "bitrate": "2000000", "url": "https://inv/video"},
                {"type": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": "128000", "url": "https://inv/aac128"},
                {"type": "audio/webm; codecs=\"opus\"", "bitrate": "160000", "url": "https://inv/opus160"},
                {"type": "audio/webm; codecs=\"opus\"", "bitrate": "64000", "url": "https://inv/opus64"}
              ],
              "formatStreams": [
                {"bitrate": "500000", "url": "https://inv/muxed"}
              ]
            }
        """.trimIndent()

        val opus = client.bestAudioFrom(json, preferOpus = true)
        assertNotNull(opus)
        assertEquals("https://inv/opus160", opus?.url)
        assertEquals(160000, opus?.bitrate)

        val aac = client.bestAudioFrom(json, preferOpus = false)
        assertNotNull(aac)
        assertEquals("https://inv/aac128", aac?.url)

        val muxedOnly = """{"formatStreams": [{"bitrate": "400000", "url": "https://inv/muxed"}]}"""
        val muxed = client.bestAudioFrom(muxedOnly, preferOpus = true)
        assertEquals("https://inv/muxed", muxed?.url)
    }

    @Test
    fun rotatesVisitorIdWhenCdnReturns403Past1Mb() {
        val visitorCalls = AtomicInteger(0)

        val apiClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                val bodyStr = req.body?.let {
                    val buf = Buffer()
                    it.writeTo(buf)
                    buf.readUtf8()
                }.orEmpty()

                val json = when {
                    url.contains("music.youtube.com/youtubei/v1/search") -> """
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
                                              "playlistItemData": {"videoId": "vid123"},
                                              "flexColumns": [
                                                {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Test Song"}]}}},
                                                {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Test Artist"}]}}}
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
                    """.trimIndent()
                    url.contains("visitor_id") -> {
                        val n = visitorCalls.incrementAndGet()
                        """{"responseContext":{"visitorData":"VD_$n"}}"""
                    }
                    url.contains("/player") -> {
                        val vd = req.header("X-Goog-Visitor-Id")
                            ?: if (bodyStr.contains("VD_1")) "VD_1" else "VD_2"
                        val streamUrl = if (vd == "VD_1") {
                            "https://cdn.example.com/audio?vd=1&fexp=1,52227522&expire=1999999999"
                        } else {
                            "https://cdn.example.com/audio?vd=2&expire=1999999999"
                        }
                        """
                            {
                              "playabilityStatus": {"status": "OK"},
                              "videoDetails": {"lengthSeconds": "200"},
                              "streamingData": {
                                "expiresInSeconds": "3600",
                                "adaptiveFormats": [{
                                  "itag": 251,
                                  "mimeType": "audio/webm; codecs=\"opus\"",
                                  "bitrate": 160000,
                                  "contentLength": "3000000",
                                  "url": "$streamUrl"
                                }]
                              }
                            }
                        """.trimIndent()
                    }
                    else -> "{}"
                }

                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(json.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val probeClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                val range = req.header("Range").orEmpty()
                val isCut = url.contains("vd=1") && range.contains("1200000")
                val code = if (isCut) 403 else 206
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 403) "Forbidden" else "Partial Content")
                    .body(ByteArray(0).toResponseBody("audio/webm".toMediaType()))
                    .build()
            }
            .build()

        val innerTube = InnerTubeBridgeClient(testConfig, http = apiClient, plainProbeHttp = probeClient)
        val invidious = InvidiousFallbackClient(http = probeClient)
        val resolver = SpotifyStreamResolver(innerTube, testConfig, invidious)

        val track = NetTrack(
            uri = "spotify:track:abc",
            title = "Test Song",
            artist = "Test Artist",
            thumbnail = null,
            durationMs = 200_000L,
        )

        val stream = resolver.resolveAudio("abc", track)
        assertTrue("Expected rotated visitor stream URL, got ${stream.uri}", stream.uri.contains("vd=2"))
        assertEquals(2, visitorCalls.get())
    }

    @Test
    fun fallsBackToInvidiousWhenAllVisitorRotationsFailWith403() {
        val visitorCalls = AtomicInteger(0)

        val apiClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                val json = when {
                    url.contains("music.youtube.com/youtubei/v1/search") -> """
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
                                              "playlistItemData": {"videoId": "vid999"},
                                              "flexColumns": [
                                                {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Fallback Song"}]}}},
                                                {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Fallback Artist"}]}}}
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
                    """.trimIndent()
                    url.contains("visitor_id") -> {
                        val n = visitorCalls.incrementAndGet()
                        """{"responseContext":{"visitorData":"VD_$n"}}"""
                    }
                    url.contains("/player") -> """
                        {
                          "playabilityStatus": {"status": "OK"},
                          "videoDetails": {"lengthSeconds": "200"},
                          "streamingData": {
                            "expiresInSeconds": "3600",
                            "adaptiveFormats": [{
                              "itag": 251,
                              "mimeType": "audio/webm; codecs=\"opus\"",
                              "bitrate": 160000,
                              "contentLength": "3000000",
                              "url": "https://cdn.example.com/blocked?fexp=52227522"
                            }]
                          }
                        }
                    """.trimIndent()
                    else -> "{}"
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(json.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val probeClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                if (url.contains("cdn.example.com/blocked")) {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(403)
                        .message("Forbidden")
                        .body(ByteArray(0).toResponseBody("audio/webm".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(206)
                        .message("Partial Content")
                        .body(ByteArray(0).toResponseBody("audio/webm".toMediaType()))
                        .build()
                }
            }
            .build()

        val invidiousHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    url.contains("api.invidious.io/instances.json") -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(503)
                        .message("Unavailable")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                    url.contains("/api/v1/videos/vid999") -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Security-Policy", "media-src https://comp.example.com")
                        .body("".toResponseBody("application/json".toMediaType()))
                        .build()
                    url.contains("/companion/latest_version") -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(206)
                        .message("Partial Content")
                        .header("Content-Range", "bytes 0-0/3200000")
                        .header("Content-Type", "audio/webm; codecs=\"opus\"")
                        .body(ByteArray(1).toResponseBody("audio/webm; codecs=\"opus\"".toMediaType()))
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

        val innerTube = InnerTubeBridgeClient(testConfig, http = apiClient, plainProbeHttp = probeClient)
        val invidious = InvidiousFallbackClient(http = invidiousHttp)
        val resolver = SpotifyStreamResolver(innerTube, testConfig, invidious)

        val track = NetTrack(
            uri = "spotify:track:xyz",
            title = "Fallback Song",
            artist = "Fallback Artist",
            thumbnail = null,
            durationMs = 200_000L,
        )

        val stream = resolver.resolveAudio("xyz", track)
        assertTrue("Expected Invidious companion URL, got ${stream.uri}", stream.uri.contains("comp.example.com/companion/latest_version"))
        assertEquals("audio/webm", stream.mimeType)
        assertEquals(3_200_000L, stream.contentLength)
        assertEquals(3, visitorCalls.get())
    }
}
