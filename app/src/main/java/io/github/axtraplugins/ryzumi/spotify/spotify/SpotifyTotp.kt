package io.github.axtraplugins.ryzumi.spotify.spotify

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.pow

/**
 * Generates Spotify Web Player TOTP codes required by `open.spotify.com/api/token`.
 *
 * Spotify obfuscates its TOTP secrets by XOR-ing each byte at index `i` with `((i % 33) + 9)`,
 * decimal-joining the transformed integers, UTF-8 encoding the decimal string, and hex-encoding
 * the resulting bytes into the HMAC-SHA1 key (6 digits, 30 s step).
 *
 * Secret versions are fetched dynamically from the community-maintained secretBytes JSON and
 * cached in memory, with built-in fallback secrets if the remote list is unreachable.
 */
class SpotifyTotp(
    private val http: OkHttpClient,
    private val secretsUrl: String = DEFAULT_SECRETS_URL,
) {
    data class TotpSecret(
        val version: Int,
        val secretBytes: IntArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is TotpSecret) return false
            return version == other.version && secretBytes.contentEquals(other.secretBytes)
        }

        override fun hashCode(): Int = 31 * version + secretBytes.contentHashCode()
    }

    data class TotpPayload(
        val version: Int,
        val totp: String,
        val totpServer: String,
        val cTimeMs: Long,
        val sTimeSec: Long,
    )

    @Volatile
    private var cachedSecret: TotpSecret? = null

    @Volatile
    private var cachedSecretFetchedAtMs: Long = 0L

    fun clearCache() {
        cachedSecret = null
        cachedSecretFetchedAtMs = 0L
    }

    fun generatePayload(): TotpPayload {
        val secret = resolveLatestSecret()
        val cTimeMs = System.currentTimeMillis()
        val sTimeSec = fetchServerTimeSeconds() ?: (cTimeMs / 1000L)
        val totp = generateCode(secret.secretBytes, cTimeMs)
        val totpServer = generateCode(secret.secretBytes, sTimeSec * 1000L)
        return TotpPayload(
            version = secret.version,
            totp = totp,
            totpServer = totpServer,
            cTimeMs = cTimeMs,
            sTimeSec = sTimeSec,
        )
    }

    private fun resolveLatestSecret(): TotpSecret {
        val now = System.currentTimeMillis()
        cachedSecret?.takeIf { now - cachedSecretFetchedAtMs < SECRET_CACHE_TTL_MS }?.let { return it }

        val fetched = runCatching { fetchRemoteLatestSecret() }.getOrNull()
        if (fetched != null) {
            cachedSecret = fetched
            cachedSecretFetchedAtMs = now
            return fetched
        }
        return cachedSecret ?: FALLBACK_SECRET
    }

    private fun fetchRemoteLatestSecret(): TotpSecret? {
        val req = Request.Builder()
            .url(secretsUrl)
            .header("Accept", "application/json")
            .get()
            .build()
        return http.newCall(req).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val raw = response.body?.string()?.trim().orEmpty()
            parseLatestSecretJson(raw)
        }
    }

    private fun fetchServerTimeSeconds(): Long? {
        val req = Request.Builder()
            .url(SERVER_TIME_URL)
            .header("User-Agent", WEB_USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build()
        return runCatching {
            http.newCall(req).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val raw = response.body?.string().orEmpty()
                val json = JSONObject(raw)
                json.optLong("serverTime", -1L).takeIf { it > 0L }
            }
        }.getOrNull()
    }

    companion object {
        private const val PERIOD_SECONDS = 30L
        private const val DIGITS = 6
        private const val SECRET_CACHE_TTL_MS = 6 * 60 * 60 * 1000L
        private const val SERVER_TIME_URL = "https://open.spotify.com/api/server-time"
        private const val DEFAULT_SECRETS_URL =
            "https://raw.githubusercontent.com/Thereallo1026/spotify-secrets/main/secrets/secretBytes.json"
        private const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"

        // Fallback secret (v61) used only when remote secretBytes.json cannot be fetched.
        internal val FALLBACK_SECRET = TotpSecret(
            version = 61,
            secretBytes = intArrayOf(
                44, 55, 47, 42, 70, 40, 34, 114, 76, 74, 50, 111, 120, 97, 75, 76, 94, 102, 43, 69, 49, 120, 118, 80, 64, 78,
            ),
        )

        /**
         * Parses `secretBytes.json` (array of `{"version": N, "secret": [int, ...]}`) or
         * `secretDict.json` (object mapping `"N": [int, ...]`) and returns the highest version.
         */
        internal fun parseLatestSecretJson(raw: String): TotpSecret? {
            if (raw.isBlank()) return null
            val candidates = mutableListOf<TotpSecret>()
            if (raw.startsWith("[")) {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val version = obj.optInt("version", -1)
                    val secretArr = obj.optJSONArray("secret") ?: continue
                    if (version > 0 && secretArr.length() > 0) {
                        val bytes = IntArray(secretArr.length()) { secretArr.optInt(it) }
                        candidates += TotpSecret(version, bytes)
                    }
                }
            } else if (raw.startsWith("{")) {
                val obj = JSONObject(raw)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val version = key.toIntOrNull() ?: continue
                    val secretArr = obj.optJSONArray(key) ?: continue
                    if (version > 0 && secretArr.length() > 0) {
                        val bytes = IntArray(secretArr.length()) { secretArr.optInt(it) }
                        candidates += TotpSecret(version, bytes)
                    }
                }
            }
            return candidates.maxByOrNull { it.version }
        }

        /**
         * Computes Spotify's 6-digit TOTP code for [timestampMs] using [secretBytes].
         */
        internal fun generateCode(secretBytes: IntArray, timestampMs: Long): String {
            val transformed = StringBuilder(secretBytes.size * 3)
            for (i in secretBytes.indices) {
                val xored = secretBytes[i] xor ((i % 33) + 9)
                transformed.append(xored)
            }
            val keyBytes = transformed.toString().toByteArray(Charsets.UTF_8)
            val counter = (timestampMs / 1000L) / PERIOD_SECONDS
            val counterBytes = ByteBuffer.allocate(8).putLong(counter).array()

            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(keyBytes, "HmacSHA1"))
            val hash = mac.doFinal(counterBytes)

            val offset = hash[hash.size - 1].toInt() and 0x0F
            val binary = ((hash[offset].toInt() and 0x7F) shl 24) or
                ((hash[offset + 1].toInt() and 0xFF) shl 16) or
                ((hash[offset + 2].toInt() and 0xFF) shl 8) or
                (hash[offset + 3].toInt() and 0xFF)

            val mod = 10.0.pow(DIGITS).toInt()
            val otp = binary % mod
            return otp.toString().padStart(DIGITS, '0')
        }
    }
}
