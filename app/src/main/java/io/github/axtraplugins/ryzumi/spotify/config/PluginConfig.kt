package io.github.axtraplugins.ryzumi.spotify.config

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.util.Locale

enum class AudioQuality {
    AUTO,
    HIGH,
    LOW,
}

enum class StreamClientPreference {
    AUTO,
    VISIONOS,
    ANDROID_VR,
    IOS,
}

interface SpotifyConfig {
    val audioQuality: AudioQuality
    val streamClient: StreamClientPreference
    val allowOfflineCache: Boolean
        get() = true
    val preferSpotifyLyrics: Boolean
        get() = true
    val allowPreviewFallback: Boolean
        get() = false
    val pureSpotifyRadio: Boolean
        get() = true
    val cookie: String?
    val clientId: String?
        get() = null
    val clientSecret: String?
        get() = null
    val languageCode: String
    val countryCode: String

    fun exportNonAuthSettingsJson(): String? = null
    fun importNonAuthSettingsJson(json: String) = Unit
}

class PrefsSpotifyConfig(context: Context) : SpotifyConfig {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override var audioQuality: AudioQuality
        get() = prefs.getString(KEY_QUALITY, AudioQuality.AUTO.name)
            ?.let { runCatching { AudioQuality.valueOf(it) }.getOrNull() }
            ?: AudioQuality.AUTO
        set(value) {
            prefs.edit().putString(KEY_QUALITY, value.name).apply()
        }

    override var streamClient: StreamClientPreference
        get() = prefs.getString(KEY_STREAM_CLIENT, StreamClientPreference.AUTO.name)
            ?.let { runCatching { StreamClientPreference.valueOf(it) }.getOrNull() }
            ?: StreamClientPreference.AUTO
        set(value) {
            prefs.edit().putString(KEY_STREAM_CLIENT, value.name).apply()
        }

    override var allowOfflineCache: Boolean
        get() = prefs.getBoolean(KEY_OFFLINE_CACHE, true)
        set(value) {
            prefs.edit().putBoolean(KEY_OFFLINE_CACHE, value).apply()
        }

    override var preferSpotifyLyrics: Boolean
        get() = prefs.getBoolean(KEY_PREFER_SPOTIFY_LYRICS, true)
        set(value) {
            prefs.edit().putBoolean(KEY_PREFER_SPOTIFY_LYRICS, value).apply()
        }

    override var allowPreviewFallback: Boolean
        get() = prefs.getBoolean(KEY_PREVIEW_FALLBACK, false)
        set(value) {
            prefs.edit().putBoolean(KEY_PREVIEW_FALLBACK, value).apply()
        }

    override var pureSpotifyRadio: Boolean
        get() = prefs.getBoolean(KEY_PURE_SPOTIFY_RADIO, true)
        set(value) {
            prefs.edit().putBoolean(KEY_PURE_SPOTIFY_RADIO, value).apply()
        }

    override var cookie: String?
        get() = prefs.getString(KEY_COOKIE, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) {
            val cleaned = value?.trim()?.takeIf { it.isNotEmpty() }
            if (cleaned == null) {
                prefs.edit().remove(KEY_COOKIE).apply()
            } else {
                prefs.edit().putString(KEY_COOKIE, cleaned).apply()
            }
        }

    override var clientId: String?
        get() = prefs.getString(KEY_CLIENT_ID, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) {
            val cleaned = value?.trim()?.takeIf { it.isNotEmpty() }
            if (cleaned == null) prefs.edit().remove(KEY_CLIENT_ID).apply()
            else prefs.edit().putString(KEY_CLIENT_ID, cleaned).apply()
        }

    override var clientSecret: String?
        get() = prefs.getString(KEY_CLIENT_SECRET, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) {
            val cleaned = value?.trim()?.takeIf { it.isNotEmpty() }
            if (cleaned == null) prefs.edit().remove(KEY_CLIENT_SECRET).apply()
            else prefs.edit().putString(KEY_CLIENT_SECRET, cleaned).apply()
        }

    override var languageCode: String
        get() {
            val raw = prefs.getString(KEY_LANG, null)?.takeIf { it.isNotBlank() }
                ?: Locale.getDefault().language.ifBlank { "en" }
            return when (raw.lowercase()) {
                "in" -> "id"
                "iw" -> "he"
                "ji" -> "yi"
                else -> raw
            }
        }
        set(value) {
            val cleaned = value.trim().takeIf { it.isNotEmpty() }
            if (cleaned == null) prefs.edit().remove(KEY_LANG).apply()
            else prefs.edit().putString(KEY_LANG, cleaned).apply()
        }

    override var countryCode: String
        get() = prefs.getString(KEY_COUNTRY, null)?.takeIf { it.isNotBlank() }
            ?: Locale.getDefault().country.ifBlank { "US" }
        set(value) {
            val cleaned = value.trim().takeIf { it.isNotEmpty() }
            if (cleaned == null) prefs.edit().remove(KEY_COUNTRY).apply()
            else prefs.edit().putString(KEY_COUNTRY, cleaned).apply()
        }

    var accountName: String?
        get() = prefs.getString(KEY_ACCOUNT_NAME, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) {
            val cleaned = value?.trim()?.takeIf { it.isNotEmpty() }
            if (cleaned == null) prefs.edit().remove(KEY_ACCOUNT_NAME).apply()
            else prefs.edit().putString(KEY_ACCOUNT_NAME, cleaned).apply()
        }

    var accountHandle: String?
        get() = prefs.getString(KEY_ACCOUNT_HANDLE, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) {
            val cleaned = value?.trim()?.takeIf { it.isNotEmpty() }
            if (cleaned == null) prefs.edit().remove(KEY_ACCOUNT_HANDLE).apply()
            else prefs.edit().putString(KEY_ACCOUNT_HANDLE, cleaned).apply()
        }

    var accountAvatarUrl: String?
        get() = prefs.getString(KEY_ACCOUNT_AVATAR_URL, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) {
            val cleaned = value?.trim()?.takeIf { it.isNotEmpty() }
            if (cleaned == null) prefs.edit().remove(KEY_ACCOUNT_AVATAR_URL).apply()
            else prefs.edit().putString(KEY_ACCOUNT_AVATAR_URL, cleaned).apply()
        }

    var lastSyncSummary: String?
        get() = prefs.getString(KEY_LAST_SYNC_SUMMARY, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) {
            val cleaned = value?.trim()?.takeIf { it.isNotEmpty() }
            if (cleaned == null) prefs.edit().remove(KEY_LAST_SYNC_SUMMARY).apply()
            else prefs.edit().putString(KEY_LAST_SYNC_SUMMARY, cleaned).apply()
        }

    fun clearAccount() {
        prefs.edit()
            .remove(KEY_COOKIE)
            .remove(KEY_ACCOUNT_NAME)
            .remove(KEY_ACCOUNT_HANDLE)
            .remove(KEY_ACCOUNT_AVATAR_URL)
            .remove(KEY_LAST_SYNC_SUMMARY)
            .apply()
    }

    var lastUpdateCheckMs: Long
        get() = prefs.getLong(KEY_LAST_UPDATE_CHECK_MS, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_UPDATE_CHECK_MS, value).apply()
        }

    var latestReleaseTag: String?
        get() = prefs.getString(KEY_LATEST_RELEASE_TAG, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) {
            val cleaned = value?.trim()?.takeIf { it.isNotEmpty() }
            if (cleaned == null) prefs.edit().remove(KEY_LATEST_RELEASE_TAG).apply()
            else prefs.edit().putString(KEY_LATEST_RELEASE_TAG, cleaned).apply()
        }

    var latestReleaseUrl: String?
        get() = prefs.getString(KEY_LATEST_RELEASE_URL, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) {
            val cleaned = value?.trim()?.takeIf { it.isNotEmpty() }
            if (cleaned == null) prefs.edit().remove(KEY_LATEST_RELEASE_URL).apply()
            else prefs.edit().putString(KEY_LATEST_RELEASE_URL, cleaned).apply()
        }

    var latestApkUrl: String?
        get() = prefs.getString(KEY_LATEST_APK_URL, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) {
            val cleaned = value?.trim()?.takeIf { it.isNotEmpty() }
            if (cleaned == null) prefs.edit().remove(KEY_LATEST_APK_URL).apply()
            else prefs.edit().putString(KEY_LATEST_APK_URL, cleaned).apply()
        }

    var latestReleaseNotes: String?
        get() = prefs.getString(KEY_LATEST_RELEASE_NOTES, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) {
            val cleaned = value?.trim()?.takeIf { it.isNotEmpty() }
            if (cleaned == null) prefs.edit().remove(KEY_LATEST_RELEASE_NOTES).apply()
            else prefs.edit().putString(KEY_LATEST_RELEASE_NOTES, cleaned).apply()
        }

    var lastNotifiedReleaseTag: String?
        get() = prefs.getString(KEY_LAST_NOTIFIED_RELEASE_TAG, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) {
            val cleaned = value?.trim()?.takeIf { it.isNotEmpty() }
            if (cleaned == null) prefs.edit().remove(KEY_LAST_NOTIFIED_RELEASE_TAG).apply()
            else prefs.edit().putString(KEY_LAST_NOTIFIED_RELEASE_TAG, cleaned).apply()
        }

    override fun exportNonAuthSettingsJson(): String {
        val obj = JSONObject().apply {
            put(KEY_QUALITY, audioQuality.name)
            put(KEY_STREAM_CLIENT, streamClient.name)
            put(KEY_OFFLINE_CACHE, allowOfflineCache)
            put(KEY_PREFER_SPOTIFY_LYRICS, preferSpotifyLyrics)
            put(KEY_PREVIEW_FALLBACK, allowPreviewFallback)
            put(KEY_PURE_SPOTIFY_RADIO, pureSpotifyRadio)
            prefs.getString(KEY_LANG, null)?.takeIf { it.isNotBlank() }?.let { put(KEY_LANG, it) }
            prefs.getString(KEY_COUNTRY, null)?.takeIf { it.isNotBlank() }?.let { put(KEY_COUNTRY, it) }
        }
        return obj.toString()
    }

    override fun importNonAuthSettingsJson(json: String) {
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return
        obj.optString(KEY_QUALITY).takeIf { it.isNotBlank() }?.let { name ->
            runCatching { AudioQuality.valueOf(name) }.getOrNull()?.let { audioQuality = it }
        }
        obj.optString(KEY_STREAM_CLIENT).takeIf { it.isNotBlank() }?.let { name ->
            runCatching { StreamClientPreference.valueOf(name) }.getOrNull()?.let { streamClient = it }
        }
        if (obj.has(KEY_OFFLINE_CACHE)) {
            allowOfflineCache = obj.optBoolean(KEY_OFFLINE_CACHE, true)
        }
        if (obj.has(KEY_PREFER_SPOTIFY_LYRICS)) {
            preferSpotifyLyrics = obj.optBoolean(KEY_PREFER_SPOTIFY_LYRICS, true)
        }
        if (obj.has(KEY_PREVIEW_FALLBACK)) {
            allowPreviewFallback = obj.optBoolean(KEY_PREVIEW_FALLBACK, false)
        }
        if (obj.has(KEY_PURE_SPOTIFY_RADIO)) {
            pureSpotifyRadio = obj.optBoolean(KEY_PURE_SPOTIFY_RADIO, true)
        }
        if (obj.has(KEY_LANG)) {
            languageCode = obj.optString(KEY_LANG, "")
        }
        if (obj.has(KEY_COUNTRY)) {
            countryCode = obj.optString(KEY_COUNTRY, "")
        }
    }

    companion object {
        private const val PREFS_NAME = "spotify_plugin_prefs"
        private const val KEY_QUALITY = "audio_quality"
        private const val KEY_STREAM_CLIENT = "stream_client"
        private const val KEY_OFFLINE_CACHE = "offline_cache"
        private const val KEY_PREFER_SPOTIFY_LYRICS = "prefer_spotify_lyrics"
        private const val KEY_PREVIEW_FALLBACK = "preview_fallback"
        private const val KEY_PURE_SPOTIFY_RADIO = "pure_spotify_radio"
        private const val KEY_COOKIE = "cookie"
        private const val KEY_ACCOUNT_NAME = "account_name"
        private const val KEY_ACCOUNT_HANDLE = "account_handle"
        private const val KEY_ACCOUNT_AVATAR_URL = "account_avatar_url"
        private const val KEY_LAST_SYNC_SUMMARY = "last_sync_summary"
        private const val KEY_LAST_UPDATE_CHECK_MS = "last_update_check_ms"
        private const val KEY_LATEST_RELEASE_TAG = "latest_release_tag"
        private const val KEY_LATEST_RELEASE_URL = "latest_release_url"
        private const val KEY_LATEST_APK_URL = "latest_apk_url"
        private const val KEY_LATEST_RELEASE_NOTES = "latest_release_notes"
        private const val KEY_LAST_NOTIFIED_RELEASE_TAG = "last_notified_release_tag"
        private const val KEY_CLIENT_ID = "client_id"
        private const val KEY_CLIENT_SECRET = "client_secret"
        private const val KEY_LANG = "lang"
        private const val KEY_COUNTRY = "country"
    }
}
