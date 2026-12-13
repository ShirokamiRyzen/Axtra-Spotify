package io.github.axtraplugins.ryzumi.spotify

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import frb.axtra.network.AxtraLibrary
import frb.axtra.network.LibraryAccess
import frb.axtra.network.LibraryRefused
import frb.axtra.network.NetKind
import frb.axtra.network.NetLink
import frb.axtra.network.NetResult
import frb.axtra.network.NetTrack
import frb.axtra.network.NetworkHost
import io.github.axtraplugins.ryzumi.spotify.config.AudioQuality
import io.github.axtraplugins.ryzumi.spotify.config.PrefsSpotifyConfig
import io.github.axtraplugins.ryzumi.spotify.config.StreamClientPreference
import io.github.axtraplugins.ryzumi.spotify.parser.SpotifyLinkParser
import io.github.axtraplugins.ryzumi.spotify.spotify.SpotifyAuthManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Lightweight settings & diagnostics screen in plain Android Views (no Compose / AppCompat).
 * Opened by Axtra MP via `frb.axtra.network.action.SETTINGS`.
 */
class SettingsActivity : Activity() {
    private lateinit var config: PrefsSpotifyConfig
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var hostStatusView: TextView
    private lateinit var openHostButton: Button
    private lateinit var qualitySpinner: Spinner
    private lateinit var clientSpinner: Spinner
    private lateinit var offlineCacheCheckBox: CheckBox
    private lateinit var spotifyLyricsCheckBox: CheckBox
    private lateinit var previewFallbackCheckBox: CheckBox
    private lateinit var cookieInput: EditText
    private lateinit var clientIdInput: EditText
    private lateinit var clientSecretInput: EditText
    private lateinit var libraryStatusView: TextView
    private lateinit var importLikedButton: Button
    private lateinit var importFeedButton: Button
    private lateinit var importLinkInput: EditText
    private lateinit var importLinkButton: Button
    private lateinit var libraryOutputView: TextView
    private lateinit var testButton: Button
    private lateinit var testOutputView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        config = PrefsSpotifyConfig(this)

        hostStatusView = findViewById(R.id.host_status)
        openHostButton = findViewById(R.id.btn_open_host)
        qualitySpinner = findViewById(R.id.spinner_quality)
        clientSpinner = findViewById(R.id.spinner_client)
        offlineCacheCheckBox = findViewById(R.id.checkbox_offline_cache)
        spotifyLyricsCheckBox = findViewById(R.id.checkbox_spotify_lyrics)
        previewFallbackCheckBox = findViewById(R.id.checkbox_preview_fallback)
        cookieInput = findViewById(R.id.input_cookie)
        clientIdInput = findViewById(R.id.input_client_id)
        clientSecretInput = findViewById(R.id.input_client_secret)
        libraryStatusView = findViewById(R.id.library_status)
        importLikedButton = findViewById(R.id.btn_import_liked)
        importFeedButton = findViewById(R.id.btn_import_feed)
        importLinkInput = findViewById(R.id.input_import_link)
        importLinkButton = findViewById(R.id.btn_import_link)
        libraryOutputView = findViewById(R.id.library_output)
        testButton = findViewById(R.id.btn_test)
        testOutputView = findViewById(R.id.test_output)

        setupQualitySpinner()
        setupClientSpinner()
        setupPlaybackToggles()
        setupCookieControls()
        setupClientCredentialsControls()
        setupLibraryControls()
        setupSelfTest()
    }

    override fun onResume() {
        super.onResume()
        refreshHostStatus()
        refreshLibraryStatus()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun refreshHostStatus() {
        val status = NetworkHost.status(this)
        hostStatusView.setText(
            when (status) {
                NetworkHost.Status.READY -> R.string.host_ready
                NetworkHost.Status.MISSING -> R.string.host_missing
                NetworkHost.Status.TOO_OLD -> R.string.host_too_old
            },
        )
        val host = NetworkHost.preferred(this)
        val intent = host?.let { NetworkHost.openIntent(it) }
        if (intent != null && status == NetworkHost.Status.READY) {
            openHostButton.visibility = View.VISIBLE
            openHostButton.setOnClickListener {
                runCatching { startActivity(intent) }
            }
        } else {
            openHostButton.visibility = View.GONE
        }
    }

    private fun setupQualitySpinner() {
        val values = AudioQuality.entries
        val labels = listOf(
            getString(R.string.quality_auto),
            getString(R.string.quality_high),
            getString(R.string.quality_low),
        )
        qualitySpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        qualitySpinner.setSelection(values.indexOf(config.audioQuality).coerceAtLeast(0))
        qualitySpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                config.audioQuality = values[position]
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun setupClientSpinner() {
        val values = StreamClientPreference.entries
        val labels = listOf(
            getString(R.string.client_auto),
            getString(R.string.client_visionos),
            getString(R.string.client_android_vr),
            getString(R.string.client_ios),
        )
        clientSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        clientSpinner.setSelection(values.indexOf(config.streamClient).coerceAtLeast(0))
        clientSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                config.streamClient = values[position]
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun setupPlaybackToggles() {
        offlineCacheCheckBox.isChecked = config.allowOfflineCache
        offlineCacheCheckBox.setOnCheckedChangeListener { _, isChecked ->
            config.allowOfflineCache = isChecked
        }
        spotifyLyricsCheckBox.isChecked = config.preferSpotifyLyrics
        spotifyLyricsCheckBox.setOnCheckedChangeListener { _, isChecked ->
            config.preferSpotifyLyrics = isChecked
        }
        previewFallbackCheckBox.isChecked = config.allowPreviewFallback
        previewFallbackCheckBox.setOnCheckedChangeListener { _, isChecked ->
            config.allowPreviewFallback = isChecked
        }
    }

    private fun setupCookieControls() {
        cookieInput.setText(config.cookie.orEmpty())
        findViewById<Button>(R.id.btn_save_cookie).setOnClickListener {
            val raw = cookieInput.text?.toString()?.trim().orEmpty()
            config.cookie = raw
            val messageRes = if (raw.isNotEmpty() && SpotifyAuthManager.extractSpDcCookie(raw) == null) {
                R.string.cookie_saved_incomplete
            } else {
                R.string.cookie_saved
            }
            Toast.makeText(this, messageRes, Toast.LENGTH_LONG).show()
        }
        findViewById<Button>(R.id.btn_clear_cookie).setOnClickListener {
            cookieInput.setText("")
            config.cookie = null
            Toast.makeText(this, R.string.cookie_cleared, Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupClientCredentialsControls() {
        clientIdInput.setText(config.clientId.orEmpty())
        clientSecretInput.setText(config.clientSecret.orEmpty())
        findViewById<Button>(R.id.btn_save_credentials).setOnClickListener {
            config.clientId = clientIdInput.text?.toString()?.trim()
            config.clientSecret = clientSecretInput.text?.toString()?.trim()
            Toast.makeText(this, R.string.credentials_saved, Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btn_clear_credentials).setOnClickListener {
            clientIdInput.setText("")
            clientSecretInput.setText("")
            config.clientId = null
            config.clientSecret = null
            Toast.makeText(this, R.string.credentials_cleared, Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupLibraryControls() {
        importLikedButton.setOnClickListener {
            if (SpotifyAuthManager.extractSpDcCookie(config.cookie) == null) {
                showLibraryOutput("Save a valid Spotify sp_dc cookie first to import Liked Songs.")
                return@setOnClickListener
            }
            runLibraryImport("Importing Liked Songs from Spotify…") { source ->
                val list = source.playlist(SpotifyNetworkSource.LIKED_PLAYLIST_ID)
                "Spotify • Liked Songs" to list.tracks
            }
        }
        importFeedButton.setOnClickListener {
            runLibraryImport("Importing Feed / Mix from Spotify…") { source ->
                val tracks = source.feed()
                "Spotify • Mix" to tracks
            }
        }
        importLinkButton.setOnClickListener {
            val raw = importLinkInput.text?.toString()?.trim().orEmpty()
            if (raw.isEmpty()) {
                showLibraryOutput("Paste a Spotify playlist, album, or track link first.")
                return@setOnClickListener
            }
            runLibraryImport("Loading playlist/album from Spotify…") { source ->
                when (val parsed = source.link(raw)) {
                    is NetLink.Album -> {
                        val album = source.album(parsed.id)
                        "Spotify • ${album.title}" to album.tracks
                    }
                    is NetLink.Playlist -> {
                        val pl = source.playlist(parsed.id)
                        "Spotify • ${pl.title}" to pl.tracks
                    }
                    is NetLink.Song -> {
                        val track = source.song(parsed.uri)
                        "Spotify • Saved" to listOf(track)
                    }
                    else -> {
                        if (SpotifyLinkParser.isValidSpotifyId(raw)) {
                            val pl = source.playlist(raw)
                            "Spotify • ${pl.title}" to pl.tracks
                        } else {
                            throw IllegalArgumentException("Unrecognized Spotify link or ID")
                        }
                    }
                }
            }
        }
    }

    private fun refreshLibraryStatus() {
        scope.launch {
            val access = withContext(Dispatchers.IO) {
                runCatching { AxtraLibrary.connect(this@SettingsActivity)?.access() }.getOrNull()
            }
            val textRes = when (access) {
                null -> R.string.library_unavailable
                LibraryAccess.NONE -> R.string.library_access_none
                LibraryAccess.READ -> R.string.library_access_read
                LibraryAccess.EDIT -> R.string.library_access_edit
            }
            libraryStatusView.setText(textRes)
            val canEdit = access == LibraryAccess.EDIT
            setLibraryButtonsEnabled(canEdit)
        }
    }

    private fun runLibraryImport(
        progressMessage: String,
        loader: suspend (SpotifyNetworkSource) -> Pair<String, List<NetTrack>>,
    ) {
        setLibraryButtonsEnabled(false)
        showLibraryOutput(progressMessage)
        scope.launch {
            val resultText = withContext(Dispatchers.IO) {
                try {
                    val library = AxtraLibrary.connect(this@SettingsActivity)
                        ?: return@withContext getString(R.string.library_unavailable)
                    if (library.access() != LibraryAccess.EDIT) {
                        return@withContext "Grant 'Read & change' Library access in Axtra MP → Network → Spotify first."
                    }
                    val source = SpotifyNetworkSource(config, appContext = applicationContext)
                    val (rawName, tracks) = loader(source)
                    if (tracks.isEmpty()) {
                        return@withContext "No tracks found to import."
                    }
                    val playlistName = rawName.trim().take(100).ifBlank { "Spotify Import" }
                    val existing = library.playlists().firstOrNull { it.yours && it.name == playlistName }
                    val playlistId = existing?.id ?: library.createPlaylist(playlistName)
                    val existingUris = if (existing != null) {
                        buildSet {
                            var offset = 0
                            while (true) {
                                val page = library.playlist(playlistId, offset = offset, limit = 500)
                                if (page.isEmpty()) break
                                for (entry in page) {
                                    entry.song.uri?.let(::add)
                                }
                                if (page.size < 500) break
                                offset += page.size
                            }
                        }
                    } else {
                        emptySet()
                    }
                    val toAdd = tracks.filter { it.uri !in existingUris }
                    var addedCount = 0
                    for (chunk in toAdd.chunked(200)) {
                        addedCount += library.addTracks(playlistId, chunk)
                    }
                    val action = if (existing != null) "Synced" else "Imported"
                    "$action '$playlistName': +$addedCount tracks (${tracks.size} total in Spotify)."
                } catch (e: LibraryRefused) {
                    "Refused by Axtra MP (${e.reason}): ${e.message}"
                } catch (e: Exception) {
                    "Import failed: ${e.javaClass.simpleName}: ${e.message}"
                }
            }
            showLibraryOutput(resultText)
            refreshLibraryStatus()
        }
    }

    private fun setLibraryButtonsEnabled(enabled: Boolean) {
        importLikedButton.isEnabled = enabled
        importFeedButton.isEnabled = enabled
        importLinkButton.isEnabled = enabled
    }

    private fun showLibraryOutput(message: String) {
        libraryOutputView.visibility = View.VISIBLE
        libraryOutputView.text = message
    }

    private fun setupSelfTest() {
        testButton.setOnClickListener {
            testButton.isEnabled = false
            testOutputView.setText(R.string.test_running)
            scope.launch {
                val report = withContext(Dispatchers.IO) { runDiagnostics() }
                testOutputView.text = report
                testButton.isEnabled = true
            }
        }
    }

    private suspend fun runDiagnostics(): String {
        val source = SpotifyNetworkSource(config)
        val sb = StringBuilder()
        try {
            val tAuth = System.currentTimeMillis()
            val token = source.api.auth.getAccessToken(forceRefresh = true)
            val authMs = System.currentTimeMillis() - tAuth
            sb.appendLine("Auth OK (${authMs} ms): ${token.mode.name} (anon=${token.isAnonymous})")

            val t0 = System.currentTimeMillis()
            val results = source.search("Rick Astley Never Gonna Give You Up", NetKind.SONGS)
            val searchMs = System.currentTimeMillis() - t0
            val songs = results.filterIsInstance<NetResult.Song>().map { it.track }
            val firstSong = songs.firstOrNull {
                it.artist?.contains("Rick Astley", ignoreCase = true) == true
            } ?: runCatching { source.song("spotify:4cOdK2wGLETKBW3PvgPWqT") }.getOrNull()
                ?: songs.firstOrNull()
                ?: return sb.append("Search returned 0 songs (${searchMs} ms)").toString()

            sb.appendLine("Search OK (${searchMs} ms, ${results.size} hits)")
            sb.appendLine("Track: ${firstSong.title} - ${firstSong.artist ?: "Unknown"}")
            sb.appendLine("URI: ${firstSong.uri} (${firstSong.durationMs / 1000}s)")

            val t1 = System.currentTimeMillis()
            val stream = source.stream(firstSong.uri)
            val streamMs = System.currentTimeMillis() - t1
            val lufs = stream.loudnessLufs?.let { "%.1f LUFS".format(it) } ?: "n/a"
            sb.appendLine("Stream OK (${streamMs} ms) [${stream.format}/${stream.cache}]")
            sb.appendLine("Format: ${stream.mimeType} @ ${stream.bitrate / 1000} kbps, $lufs, exp ${stream.expiresInSec}s")

            val t2 = System.currentTimeMillis()
            val lyrics = runCatching { source.lyrics(firstSong.uri) }.getOrNull()
            val lyricsMs = System.currentTimeMillis() - t2
            if (lyrics != null) {
                val isTimed = Regex("""\[\d{2}:\d{2}\.\d{2}\]""").containsMatchIn(lyrics.text)
                val kind = if (isTimed) "Timed LRC" else "Plain"
                sb.appendLine("Lyrics OK (${lyricsMs} ms): $kind (${lyrics.credit ?: "Spotify"})")
            } else {
                sb.appendLine("Lyrics: none (${lyricsMs} ms)")
            }

            val t3 = System.currentTimeMillis()
            val feed = runCatching { source.feed() }.getOrNull().orEmpty()
            val feedMs = System.currentTimeMillis() - t3
            sb.appendLine("Feed OK (${feedMs} ms): ${feed.size} tracks")

            val library = runCatching { AxtraLibrary.connect(this) }.getOrNull()
            val access = runCatching { library?.access() }.getOrNull()
            val plCount = if (access == LibraryAccess.READ || access == LibraryAccess.EDIT) {
                runCatching { library?.playlists()?.size }.getOrNull()
            } else {
                null
            }
            sb.append("Library: ${access?.name ?: "UNAVAILABLE"}${plCount?.let { " ($it playlists)" }.orEmpty()}")
        } catch (e: Exception) {
            sb.append("Failed: ${e.javaClass.simpleName}: ${e.message}")
        }
        return sb.toString()
    }
}
