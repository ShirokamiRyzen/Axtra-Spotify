package io.github.axtraplugins.ryzumi.spotify.stream

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Fallback audio resolver via Invidious & Invidious Companion (ported from Rustify's
 * `InvidiousInstances.kt`), used when InnerTube fails or the CDN refuses every visitor ID.
 */
class InvidiousFallbackClient(
    private val http: OkHttpClient = defaultHttpClient(),
) {
    data class ResolvedAudio(
        val url: String,
        val mimeType: String,
        val bitrate: Int,
        val contentLength: Long,
        val via: String,
    )

    data class Instance(
        val baseUrl: String,
        val health: Double?,
    )

    private val deadUntil = ConcurrentHashMap<String, Long>()

    @Volatile
    private var lastGoodBaseUrl: String? = null

    @Volatile
    private var cachedInstances: List<Instance> = emptyList()

    @Volatile
    private var cacheFetchedAtMs: Long = 0L

    fun clearCache() {
        deadUntil.clear()
        lastGoodBaseUrl = null
        cachedInstances = emptyList()
        cacheFetchedAtMs = 0L
    }

    fun resolveAudio(
        videoId: String,
        preferOpus: Boolean = true,
        budgetMs: Long = DEFAULT_BUDGET_MS,
    ): ResolvedAudio? {
        val startedAt = System.currentTimeMillis()
        val instances = inTryOrder(getInstances())
        for (inst in instances.take(MAX_INSTANCES_TO_TRY)) {
            if (System.currentTimeMillis() - startedAt > budgetMs) break
            val resolved = resolveFromInstance(inst, videoId, preferOpus, startedAt, budgetMs)
            if (resolved != null) return resolved
        }
        return null
    }

    private fun resolveFromInstance(
        inst: Instance,
        videoId: String,
        preferOpus: Boolean,
        startedAt: Long,
        budgetMs: Long,
    ): ResolvedAudio? {
        val apiUrl = "${inst.baseUrl}/api/v1/videos/$videoId?fields=adaptiveFormats,formatStreams&local=true"
        val req = Request.Builder()
            .url(apiUrl)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()

        val (body, csp) = try {
            http.newCall(req).execute().use { response ->
                val text = if (response.isSuccessful) response.body?.string().orEmpty() else ""
                text to response.header("Content-Security-Policy")
            }
        } catch (_: IOException) {
            deadUntil[inst.baseUrl] = System.currentTimeMillis() + DEAD_FOR_MS
            return null
        }

        val apiCandidate = bestAudioFrom(body, preferOpus)
        if (apiCandidate != null && System.currentTimeMillis() - startedAt <= budgetMs) {
            val verified = verifyMediaUrl(apiCandidate.url, apiCandidate.bitrate, "api")
            if (verified != null) {
                lastGoodBaseUrl = inst.baseUrl
                return verified
            }
        }

        val itags = if (preferOpus) listOf(251 to "opus", 140 to "aac") else listOf(140 to "aac", 251 to "opus")
        for (companion in companionsFor(inst.baseUrl, csp)) {
            for ((itag, label) in itags) {
                if (System.currentTimeMillis() - startedAt > budgetMs) return null
                val companionUrl = "$companion/companion/latest_version?id=$videoId&itag=$itag&local=true"
                val approxBitrate = if (itag == 251) 160_000 else 128_000
                val verified = verifyMediaUrl(
                    url = companionUrl,
                    fallbackBitrate = approxBitrate,
                    via = "companion $label ${companion.substringAfter("://")}",
                )
                if (verified != null) {
                    lastGoodBaseUrl = inst.baseUrl
                    return verified
                }
            }
        }
        return null
    }

    internal fun verifyMediaUrl(
        url: String,
        fallbackBitrate: Int,
        via: String,
    ): ResolvedAudio? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Range", "bytes=0-0")
            .get()
            .build()
        return try {
            http.newCall(req).execute().use { response ->
                val code = response.code
                val contentType = response.header("Content-Type")
                    ?: response.body?.contentType()?.toString().orEmpty()
                val isMedia = contentType.startsWith("audio/", ignoreCase = true) ||
                    contentType.startsWith("video/", ignoreCase = true)
                if ((code == 200 || code == 206) && isMedia) {
                    val finalUrl = response.request.url.toString()
                    val baseMime = contentType.substringBefore(';').trim().lowercase()
                    val totalLen = parseContentRangeTotal(response.header("Content-Range"))
                        ?: response.header("Content-Length")?.toLongOrNull()?.takeIf { code == 200 && it > 0L }
                        ?: -1L
                    ResolvedAudio(
                        url = finalUrl,
                        mimeType = baseMime,
                        bitrate = fallbackBitrate,
                        contentLength = totalLen,
                        via = via,
                    )
                } else {
                    null
                }
            }
        } catch (_: IOException) {
            null
        }
    }

    internal fun inTryOrder(instances: List<Instance>): List<Instance> {
        val now = System.currentTimeMillis()
        val (down, up) = instances.partition { (deadUntil[it.baseUrl] ?: 0L) > now }
        val preferred = up.sortedByDescending { it.baseUrl == lastGoodBaseUrl }
        return preferred + down
    }

    private fun getInstances(): List<Instance> {
        val now = System.currentTimeMillis()
        val existing = cachedInstances
        if (existing.isNotEmpty() && now - cacheFetchedAtMs < CACHE_TTL_MS) {
            return existing
        }
        val fetched = fetchDirectoryInstances()
        val merged = (fetched + BOOTSTRAP).distinctBy { it.baseUrl }
        cachedInstances = merged
        cacheFetchedAtMs = now
        return merged
    }

    private fun fetchDirectoryInstances(): List<Instance> {
        val req = Request.Builder()
            .url(DIRECTORY_URL)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        val raw = runCatching {
            http.newCall(req).execute().use { response ->
                if (response.isSuccessful) response.body?.string() else null
            }
        }.getOrNull() ?: return emptyList()
        return parseDirectory(raw)
    }

    internal data class AudioCandidate(
        val url: String,
        val bitrate: Int,
    )

    internal fun bestAudioFrom(body: String, preferOpus: Boolean): AudioCandidate? {
        if (body.isBlank()) return null
        val obj = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val adaptive = obj.optJSONArray("adaptiveFormats")
        var bestOpus: AudioCandidate? = null
        var bestAac: AudioCandidate? = null
        var bestAny: AudioCandidate? = null

        if (adaptive != null) {
            for (i in 0 until adaptive.length()) {
                val f = adaptive.optJSONObject(i) ?: continue
                val type = f.optString("type")
                if (!type.startsWith("audio", ignoreCase = true)) continue
                val url = f.optString("url").takeIf { it.isNotBlank() } ?: continue
                val br = f.optString("bitrate").toIntOrNull()
                    ?: f.optInt("bitrate", 0)
                val cand = AudioCandidate(url, br)
                if (type.startsWith("audio/webm", ignoreCase = true)) {
                    if (bestOpus == null || br > bestOpus.bitrate) bestOpus = cand
                } else if (type.startsWith("audio/mp4", ignoreCase = true)) {
                    if (bestAac == null || br > bestAac.bitrate) bestAac = cand
                }
                if (bestAny == null || br > bestAny.bitrate) bestAny = cand
            }
        }

        val picked = if (preferOpus) {
            bestOpus ?: bestAny ?: bestAac
        } else {
            bestAac ?: bestAny ?: bestOpus
        }
        if (picked != null) return picked

        val muxed = obj.optJSONArray("formatStreams")?.optJSONObject(0)
        val muxedUrl = muxed?.optString("url")?.takeIf { it.isNotBlank() } ?: return null
        val muxedBr = muxed.optString("bitrate").toIntOrNull() ?: muxed.optInt("bitrate", 0)
        return AudioCandidate(muxedUrl, muxedBr)
    }

    internal fun companionsFor(instanceBase: String, csp: String?): List<String> {
        val fromCsp = csp.orEmpty()
            .split(';')
            .map { it.trim() }
            .filter { it.startsWith("media-src", ignoreCase = true) || it.startsWith("connect-src", ignoreCase = true) }
            .flatMap { it.split(WHITESPACE_REGEX).drop(1) }
            .filter { it.startsWith("https://", ignoreCase = true) && '*' !in it }
            .map { it.trimEnd('/').removeSuffix(":443") }
            .filterNot {
                it.contains("googlevideo.com", ignoreCase = true) ||
                    it.contains("youtube.com", ignoreCase = true)
            }
        return (fromCsp + instanceBase.trimEnd('/')).distinct()
    }

    private fun parseDirectory(json: String): List<Instance> = runCatching {
        val arr = JSONArray(json)
        val out = mutableListOf<Instance>()
        for (i in 0 until arr.length()) {
            val pair = arr.optJSONArray(i) ?: continue
            val d = pair.optJSONObject(1) ?: continue
            val uri = d.optString("uri").trimEnd('/')
            if (!isValidInstanceUri(uri)) continue
            if (uri.contains(".onion") || uri.contains(".i2p") || uri.contains(".ygg")) continue
            val type = d.optString("type", "https").ifBlank { "https" }
            if (!type.equals("https", ignoreCase = true)) continue
            val api = d.optBoolean("api", true)
            if (!api) continue

            val monitor = d.optJSONObject("monitor")
            val health = monitor?.let { m ->
                m.optJSONObject("30dRatio")?.optString("ratio")?.toDoubleOrNull()
                    ?: m.optJSONObject("90dRatio")?.optString("ratio")?.toDoubleOrNull()
                    ?: m.optDouble("uptime", Double.NaN).takeIf { !it.isNaN() }
            }
            out += Instance(uri, health)
        }
        out.sortedByDescending { it.health ?: 0.0 }
    }.getOrDefault(emptyList())

    private fun isValidInstanceUri(uri: String): Boolean {
        if (!uri.startsWith("https://", ignoreCase = true)) return false
        val host = uri.substringAfter("://", "").substringBefore('/')
        return host.length >= 4 && host.contains('.')
    }

    private fun parseContentRangeTotal(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val total = header.substringAfter('/', "").trim()
        return total.toLongOrNull()?.takeIf { it > 0L }
    }

    companion object {
        const val USER_AGENT = "Rustify/1.0"
        private const val DIRECTORY_URL = "https://api.invidious.io/instances.json?pretty=0"
        private const val CACHE_TTL_MS = 24 * 60 * 60 * 1000L
        private const val DEAD_FOR_MS = 10 * 60 * 1000L
        private const val DEFAULT_BUDGET_MS = 7_500L
        private const val MAX_INSTANCES_TO_TRY = 4
        private val WHITESPACE_REGEX = Regex("\\s+")

        private val BOOTSTRAP: List<Instance> = listOf(
            "https://invidious.f5.si",
            "https://inv.nadeko.net",
            "https://invidious.nerdvpn.de",
            "https://yewtu.be",
            "https://invidious.jing.rocks",
            "https://iv.melmac.space",
            "https://invidious.privacyredirect.com",
        ).map { Instance(it, health = null) }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }
}
