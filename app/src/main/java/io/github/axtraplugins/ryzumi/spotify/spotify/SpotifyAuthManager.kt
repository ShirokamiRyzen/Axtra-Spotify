package io.github.axtraplugins.ryzumi.spotify.spotify

import io.github.axtraplugins.ryzumi.spotify.config.SpotifyConfig
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.Base64

/**
 * Manages Spotify access tokens and client tokens across three authentication paths:
 *
 * 1. **Web Player with `sp_dc` cookie** (user-authenticated): unlocks user Liked Songs,
 *    recently played, top tracks, user playlists, and Spotify native synced lyrics.
 * 2. **Web Player anonymous** (no login required): uses `open.spotify.com/api/token` with TOTP,
 *    falling back to `open.spotify.com/embed` session extraction if TOTP is rejected.
 * 3. **Official Client Credentials** (optional fallback if user configured `clientId` + `clientSecret`).
 */
class SpotifyAuthManager(
    private val config: SpotifyConfig,
    private val http: OkHttpClient,
    private val totp: SpotifyTotp = SpotifyTotp(http),
) {
    enum class AuthMode {
        COOKIE_WEB_PLAYER,
        ANONYMOUS_WEB_PLAYER,
        EMBED_ANONYMOUS,
        CLIENT_CREDENTIALS,
    }

    data class AccessToken(
        val token: String,
        val clientId: String?,
        val expiresAtMs: Long,
        val isAnonymous: Boolean,
        val mode: AuthMode,
    )

    private data class ClientToken(
        val token: String,
        val expiresAtMs: Long,
    )

    private val lock = Any()

    @Volatile
    private var cachedToken: AccessToken? = null

    @Volatile
    private var cachedClientToken: ClientToken? = null

    @Volatile
    private var lastAuthFingerprint: Int? = null

    fun clearSession() {
        synchronized(lock) {
            cachedToken = null
            cachedClientToken = null
            lastAuthFingerprint = null
            totp.clearCache()
        }
    }

    fun hasSpDcCookie(): Boolean = extractSpDcCookie(config.cookie) != null

    @Throws(IOException::class)
    fun getAccessToken(forceRefresh: Boolean = false): AccessToken {
        synchronized(lock) {
            val fingerprint = computeAuthFingerprint()
            if (fingerprint != lastAuthFingerprint) {
                cachedToken = null
                cachedClientToken = null
                lastAuthFingerprint = fingerprint
            }

            val now = System.currentTimeMillis()
            if (!forceRefresh) {
                cachedToken?.takeIf { it.expiresAtMs - now > EXPIRY_SAFETY_MS }?.let { return it }
            }

            val errors = mutableListOf<String>()
            val spDc = extractSpDcCookie(config.cookie)

            // 1. If user provided sp_dc cookie, always try Web Player token with cookie first
            if (spDc != null) {
                try {
                    val token = fetchWebPlayerToken(cookieHeader = normalizeCookieHeader(config.cookie!!))
                    cachedToken = token
                    return token
                } catch (e: IOException) {
                    errors += "cookie-web-player: ${e.message}"
                }
            }

            // 2. If user provided official Client Credentials (and no sp_dc or sp_dc failed)
            val cid = config.clientId
            val csec = config.clientSecret
            if (!cid.isNullOrBlank() && !csec.isNullOrBlank()) {
                try {
                    val token = fetchClientCredentialsToken(cid, csec)
                    cachedToken = token
                    return token
                } catch (e: IOException) {
                    errors += "client-credentials: ${e.message}"
                }
            }

            // 3. Anonymous Web Player token via TOTP
            try {
                val token = fetchWebPlayerToken(cookieHeader = null)
                cachedToken = token
                return token
            } catch (e: IOException) {
                errors += "anon-web-player: ${e.message}"
            }

            // 4. Fallback: scrape anonymous token from open.spotify.com/embed page
            try {
                val token = fetchEmbedAnonymousToken()
                cachedToken = token
                return token
            } catch (e: IOException) {
                errors += "embed-anon: ${e.message}"
            }

            throw IOException("Failed to obtain Spotify access token (${errors.joinToString("; ")})")
        }
    }

    fun getClientToken(clientId: String?): String? {
        val effectiveClientId = clientId?.takeIf { it.isNotBlank() } ?: return null
        synchronized(lock) {
            val now = System.currentTimeMillis()
            cachedClientToken?.takeIf { it.expiresAtMs - now > EXPIRY_SAFETY_MS }?.let { return it.token }

            val payload = JSONObject().apply {
                put(
                    "client_data",
                    JSONObject().apply {
                        put("client_version", WEB_PLAYER_VERSION)
                        put("client_id", effectiveClientId)
                        put(
                            "js_sdk_data",
                            JSONObject().apply {
                                put("device_brand", "unknown")
                                put("device_model", "unknown")
                                put("os", "windows")
                                put("os_version", "NT 10.0")
                                put("device_id", DEFAULT_DEVICE_ID)
                                put("device_type", "computer")
                            },
                        )
                    },
                )
            }

            val req = Request.Builder()
                .url(CLIENT_TOKEN_URL)
                .header("Accept", "application/json")
                .header("User-Agent", WEB_USER_AGENT)
                .header("Origin", "https://open.spotify.com")
                .header("Referer", "https://open.spotify.com/")
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()

            return runCatching {
                http.newCall(req).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val raw = response.body?.string().orEmpty()
                    val json = JSONObject(raw)
                    val granted = json.optJSONObject("granted_token") ?: return@use null
                    val token = granted.optString("token").takeIf { it.isNotBlank() } ?: return@use null
                    val expiresInSec = granted.optLong("expires_after_seconds", 3600L).coerceAtLeast(120L)
                    cachedClientToken = ClientToken(
                        token = token,
                        expiresAtMs = System.currentTimeMillis() + expiresInSec * 1000L,
                    )
                    token
                }
            }.getOrNull()
        }
    }

    @Throws(IOException::class)
    private fun fetchWebPlayerToken(cookieHeader: String?): AccessToken {
        val payload = totp.generatePayload()
        val url = WEB_TOKEN_URL.toHttpUrl().newBuilder()
            .addQueryParameter("reason", "init")
            .addQueryParameter("productType", "web-player")
            .addQueryParameter("totp", payload.totp)
            .addQueryParameter("totpServer", payload.totpServer)
            .addQueryParameter("totpVer", payload.version.toString())
            .addQueryParameter("sTime", payload.sTimeSec.toString())
            .addQueryParameter("cTime", payload.cTimeMs.toString())
            .addQueryParameter("buildVer", WEB_BUILD_VER)
            .addQueryParameter("buildDate", WEB_BUILD_DATE)
            .build()

        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_USER_AGENT)
            .header("Accept", "application/json")
            .header("App-Platform", "WebPlayer")
            .header("Spotify-App-Version", WEB_PLAYER_VERSION)
            .header("Referer", "https://open.spotify.com/")
            .header("Origin", "https://open.spotify.com")
            .get()

        if (!cookieHeader.isNullOrBlank()) {
            reqBuilder.header("Cookie", cookieHeader)
        }

        http.newCall(reqBuilder.build()).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}: ${raw.take(180)}")
            }
            val json = try {
                JSONObject(raw)
            } catch (e: Exception) {
                throw IOException("Invalid token JSON", e)
            }
            val accessToken = json.optString("accessToken").takeIf { it.isNotBlank() }
                ?: throw IOException("Missing accessToken in response")
            val clientId = json.optString("clientId").takeIf { it.isNotBlank() }
            val expiresAtMs = json.optLong("accessTokenExpirationTimestampMs", 0L)
                .takeIf { it > System.currentTimeMillis() }
                ?: (System.currentTimeMillis() + DEFAULT_TOKEN_TTL_MS)
            val isAnonymous = json.optBoolean("isAnonymous", cookieHeader.isNullOrBlank())

            return AccessToken(
                token = accessToken,
                clientId = clientId,
                expiresAtMs = expiresAtMs,
                isAnonymous = isAnonymous,
                mode = if (isAnonymous) AuthMode.ANONYMOUS_WEB_PLAYER else AuthMode.COOKIE_WEB_PLAYER,
            )
        }
    }

    @Throws(IOException::class)
    private fun fetchEmbedAnonymousToken(): AccessToken {
        val req = Request.Builder()
            .url(EMBED_SEED_URL)
            .header("User-Agent", WEB_USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml")
            .header("Accept-Language", "${config.languageCode},en;q=0.9")
            .get()
            .build()

        http.newCall(req).execute().use { response ->
            val html = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Embed HTTP ${response.code}")
            }
            val nextData = extractNextDataJson(html)
                ?: throw IOException("Missing __NEXT_DATA__ in embed page")
            val session = nextData.optJSONObject("props")
                ?.optJSONObject("pageProps")
                ?.optJSONObject("state")
                ?.optJSONObject("settings")
                ?.optJSONObject("session")
                ?: throw IOException("Missing session in embed __NEXT_DATA__")

            val accessToken = session.optString("accessToken").takeIf { it.isNotBlank() }
                ?: throw IOException("Missing accessToken in embed session")
            val expiresAtMs = session.optLong("accessTokenExpirationTimestampMs", 0L)
                .takeIf { it > System.currentTimeMillis() }
                ?: (System.currentTimeMillis() + DEFAULT_TOKEN_TTL_MS)

            return AccessToken(
                token = accessToken,
                clientId = null,
                expiresAtMs = expiresAtMs,
                isAnonymous = true,
                mode = AuthMode.EMBED_ANONYMOUS,
            )
        }
    }

    @Throws(IOException::class)
    private fun fetchClientCredentialsToken(clientId: String, clientSecret: String): AccessToken {
        val credentials = Base64.getEncoder()
            .encodeToString("$clientId:$clientSecret".toByteArray(Charsets.UTF_8))
        val body = FormBody.Builder()
            .add("grant_type", "client_credentials")
            .build()
        val req = Request.Builder()
            .url(ACCOUNTS_TOKEN_URL)
            .header("Authorization", "Basic $credentials")
            .header("Accept", "application/json")
            .post(body)
            .build()

        http.newCall(req).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Accounts HTTP ${response.code}: ${raw.take(180)}")
            }
            val json = JSONObject(raw)
            val token = json.optString("access_token").takeIf { it.isNotBlank() }
                ?: throw IOException("Missing access_token")
            val expiresIn = json.optLong("expires_in", 3600L).coerceAtLeast(60L)
            return AccessToken(
                token = token,
                clientId = clientId,
                expiresAtMs = System.currentTimeMillis() + expiresIn * 1000L,
                isAnonymous = true,
                mode = AuthMode.CLIENT_CREDENTIALS,
            )
        }
    }

    private fun computeAuthFingerprint(): Int {
        var h = 17
        h = 31 * h + (config.cookie?.hashCode() ?: 0)
        h = 31 * h + (config.clientId?.hashCode() ?: 0)
        h = 31 * h + (config.clientSecret?.hashCode() ?: 0)
        return h
    }

    companion object {
        private const val WEB_TOKEN_URL = "https://open.spotify.com/api/token"
        private const val CLIENT_TOKEN_URL = "https://clienttoken.spotify.com/v1/clienttoken"
        private const val ACCOUNTS_TOKEN_URL = "https://accounts.spotify.com/api/token"
        private const val EMBED_SEED_URL = "https://open.spotify.com/embed/track/4cOdK2wGLETKBW3PvgPWqT"
        private const val EXPIRY_SAFETY_MS = 60_000L
        private const val DEFAULT_TOKEN_TTL_MS = 30 * 60 * 1000L
        private const val DEFAULT_DEVICE_ID = "axtra-spotify-web-device"

        const val WEB_PLAYER_VERSION = "1.2.68.428.g8d7f2a10"
        private const val WEB_BUILD_VER = "web-player_2025-07-01_1751328000000_00000000"
        private const val WEB_BUILD_DATE = "2025-07-01"
        const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val NEXT_DATA_REGEX = Regex(
            """<script\s+id="__NEXT_DATA__"\s+type="application/json"[^>]*>(.*?)</script>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )

        internal fun extractNextDataJson(html: String): JSONObject? {
            val match = NEXT_DATA_REGEX.find(html) ?: return null
            val raw = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (raw.isEmpty()) return null
            return runCatching { JSONObject(raw) }.getOrNull()
        }

        fun sanitizeCookieHeader(raw: String): String {
            val withoutPrefix = raw.trim().replaceFirst(Regex("(?i)^cookie\\s*:\\s*"), "")
            val hasSeparators = withoutPrefix.contains('=') || withoutPrefix.contains(';')
            if (!hasSeparators) {
                return withoutPrefix.filter { it in '\u0021'..'\u007E' }.trim()
            }
            return withoutPrefix
                .replace("\r\n", ";")
                .replace('\r', ';')
                .replace('\n', ';')
                .split(';')
                .mapNotNull { part ->
                    val cleaned = part.filter { it in '\u0020'..'\u007E' }.trim()
                    val eqIdx = cleaned.indexOf('=')
                    if (eqIdx <= 0) return@mapNotNull null
                    val name = cleaned.substring(0, eqIdx).trim()
                    val value = cleaned.substring(eqIdx + 1).trim()
                    if (name.isEmpty()) null else "$name=$value"
                }
                .joinToString("; ")
        }

        /**
         * Accepts either a raw `sp_dc` token value (e.g. `AQB...`) or a full Cookie header
         * (e.g. `sp_dc=AQB...; sp_key=...`) and returns the `sp_dc` value if present.
         */
        fun extractSpDcCookie(raw: String?): String? {
            val cleaned = raw?.let(::sanitizeCookieHeader)?.takeIf { it.isNotEmpty() } ?: return null
            if (!cleaned.contains('=') && !cleaned.contains(';')) {
                // User pasted the raw sp_dc token directly
                return cleaned.takeIf { it.length >= 20 }
            }
            for (part in cleaned.split(';')) {
                val idx = part.indexOf('=')
                if (idx > 0) {
                    val key = part.substring(0, idx).trim()
                    val value = part.substring(idx + 1).trim()
                    if (key == "sp_dc" && value.isNotEmpty()) return value
                }
            }
            return null
        }

        fun normalizeCookieHeader(raw: String): String {
            val cleaned = sanitizeCookieHeader(raw)
            if (!cleaned.contains('=') && !cleaned.contains(';')) {
                return "sp_dc=$cleaned"
            }
            return cleaned
        }
    }
}
