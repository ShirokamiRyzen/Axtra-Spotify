package io.github.axtraplugins.ryzumi.spotify

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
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
import io.github.axtraplugins.ryzumi.spotify.config.SpotifyConfig
import io.github.axtraplugins.ryzumi.spotify.config.StreamClientPreference
import io.github.axtraplugins.ryzumi.spotify.parser.SpotifyLinkParser
import io.github.axtraplugins.ryzumi.spotify.spotify.SpotifyAuthManager
import io.github.axtraplugins.ryzumi.spotify.update.PluginUpdateChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Lightweight settings & diagnostics screen in plain Android Views (no Compose / AppCompat).
 * Opened by Axtra MP via `frb.axtra.network.action.SETTINGS`.
 */
class SettingsActivity : Activity() {
    private lateinit var config: PrefsSpotifyConfig
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val avatarHttp: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private lateinit var updateBanner: LinearLayout
    private lateinit var updateTitleView: TextView
    private lateinit var updateNotesView: TextView
    private lateinit var updateDownloadButton: Button
    private lateinit var updateReleaseButton: Button
    private lateinit var hostStatusView: TextView
    private lateinit var openHostButton: Button
    private lateinit var qualitySpinner: Spinner
    private lateinit var clientSpinner: Spinner
    private lateinit var offlineCacheCheckBox: CheckBox
    private lateinit var spotifyLyricsCheckBox: CheckBox
    private lateinit var previewFallbackCheckBox: CheckBox
    private lateinit var pureSpotifyRadioCheckBox: CheckBox
    private lateinit var loggedOutContainer: LinearLayout
    private lateinit var loginSpotifyButton: Button
    private lateinit var cookieInput: EditText
    private lateinit var loginButton: Button
    private lateinit var loginStatusView: TextView
    private lateinit var loggedInCard: LinearLayout
    private lateinit var accountAvatarView: ImageView
    private lateinit var accountNameView: TextView
    private lateinit var accountSubtitleView: TextView
    private lateinit var accountSyncStatusView: TextView
    private lateinit var syncAccountButton: Button
    private lateinit var signOutButton: Button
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
    private lateinit var versionStatusView: TextView
    private lateinit var checkUpdateButton: Button
    private var shownUpdateDialogTag: String? = null
    private var notificationPrompted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        config = PrefsSpotifyConfig(this)

        updateBanner = findViewById(R.id.update_banner)
        updateTitleView = findViewById(R.id.update_title)
        updateNotesView = findViewById(R.id.update_notes)
        updateDownloadButton = findViewById(R.id.btn_update_download)
        updateReleaseButton = findViewById(R.id.btn_update_release)
        hostStatusView = findViewById(R.id.host_status)
        openHostButton = findViewById(R.id.btn_open_host)
        qualitySpinner = findViewById(R.id.spinner_quality)
        clientSpinner = findViewById(R.id.spinner_client)
        offlineCacheCheckBox = findViewById(R.id.checkbox_offline_cache)
        spotifyLyricsCheckBox = findViewById(R.id.checkbox_spotify_lyrics)
        previewFallbackCheckBox = findViewById(R.id.checkbox_preview_fallback)
        pureSpotifyRadioCheckBox = findViewById(R.id.checkbox_pure_spotify_radio)
        loggedOutContainer = findViewById(R.id.account_logged_out_container)
        loginSpotifyButton = findViewById(R.id.btn_login_spotify)
        cookieInput = findViewById(R.id.input_cookie)
        loginButton = findViewById(R.id.btn_login_cookie)
        loginStatusView = findViewById(R.id.login_status)
        loggedInCard = findViewById(R.id.account_logged_in_card)
        accountAvatarView = findViewById(R.id.account_avatar)
        accountNameView = findViewById(R.id.account_name)
        accountSubtitleView = findViewById(R.id.account_subtitle)
        accountSyncStatusView = findViewById(R.id.account_sync_status)
        syncAccountButton = findViewById(R.id.btn_sync_account)
        signOutButton = findViewById(R.id.btn_sign_out)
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
        versionStatusView = findViewById(R.id.version_status)
        checkUpdateButton = findViewById(R.id.btn_check_update)

        setupQualitySpinner()
        setupClientSpinner()
        setupPlaybackToggles()
        setupCookieControls()
        setupClientCredentialsControls()
        setupLibraryControls()
        setupSelfTest()
        setupUpdateControls()
        requestNotificationPermissionIfNeeded()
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
        pureSpotifyRadioCheckBox.isChecked = config.pureSpotifyRadio
        pureSpotifyRadioCheckBox.setOnCheckedChangeListener { _, isChecked ->
            config.pureSpotifyRadio = isChecked
        }
    }

    private fun setupCookieControls() {
        renderAccountState()
        if (!config.cookie.isNullOrBlank() && config.accountName.isNullOrBlank()) {
            refreshAccountProfileSilently()
        }

        loginSpotifyButton.setOnClickListener {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(this, LoginActivity::class.java), REQUEST_SPOTIFY_LOGIN)
        }

        loginButton.setOnClickListener {
            val raw = cookieInput.text?.toString()?.trim().orEmpty()
            val cleaned = SpotifyAuthManager.sanitizeCookieHeader(raw)
            if (cleaned.isEmpty()) {
                showLoginStatus(getString(R.string.login_missing_cookie))
                return@setOnClickListener
            }
            if (SpotifyAuthManager.extractSpDcCookie(cleaned) == null) {
                showLoginStatus(getString(R.string.login_incomplete_cookie))
                return@setOnClickListener
            }
            performCookieLogin(cleaned)
        }

        syncAccountButton.setOnClickListener {
            syncFullAccountToAxtra(autoTriggered = false)
        }

        signOutButton.setOnClickListener {
            config.clearAccount()
            runCatching {
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().flush()
            }
            avatarCacheFile().delete()
            accountAvatarView.setImageResource(R.drawable.ic_account_placeholder)
            cookieInput.setText("")
            loginStatusView.visibility = View.GONE
            renderAccountState()
            Toast.makeText(this, R.string.signed_out, Toast.LENGTH_SHORT).show()
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_SPOTIFY_LOGIN && resultCode == RESULT_OK) {
            val raw = data?.getStringExtra(LoginActivity.EXTRA_COOKIE).orEmpty()
            val cleaned = SpotifyAuthManager.sanitizeCookieHeader(raw)
            if (SpotifyAuthManager.extractSpDcCookie(cleaned) != null) {
                performCookieLogin(cleaned)
            } else {
                showLoginStatus(getString(R.string.login_failed))
            }
        }
    }

    private fun renderAccountState() {
        val isLoggedIn = !config.cookie.isNullOrBlank()
        loggedOutContainer.visibility = if (isLoggedIn) View.GONE else View.VISIBLE
        loggedInCard.visibility = if (isLoggedIn) View.VISIBLE else View.GONE
        if (!isLoggedIn) return

        accountNameView.text = config.accountName ?: "Spotify Account"
        val handle = config.accountHandle
        accountSubtitleView.text = if (!handle.isNullOrBlank()) {
            "$handle • ${getString(R.string.account_signed_in_subtitle)}"
        } else {
            getString(R.string.account_signed_in_subtitle)
        }

        val syncSummary = config.lastSyncSummary
        if (!syncSummary.isNullOrBlank()) {
            accountSyncStatusView.visibility = View.VISIBLE
            accountSyncStatusView.text = syncSummary
        } else {
            accountSyncStatusView.visibility = View.GONE
        }

        loadAccountAvatar(config.accountAvatarUrl)
    }

    private fun showLoginStatus(message: String) {
        loginStatusView.visibility = View.VISIBLE
        loginStatusView.text = message
    }

    private fun performCookieLogin(rawCookie: String) {
        loginButton.isEnabled = false
        loginSpotifyButton.isEnabled = false
        showLoginStatus(getString(R.string.login_verifying))
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val tempConfig = object : SpotifyConfig {
                        override val audioQuality = config.audioQuality
                        override val streamClient = config.streamClient
                        override val allowOfflineCache = config.allowOfflineCache
                        override val preferSpotifyLyrics = config.preferSpotifyLyrics
                        override val allowPreviewFallback = config.allowPreviewFallback
                        override val pureSpotifyRadio = config.pureSpotifyRadio
                        override val cookie: String = rawCookie
                        override val clientId = config.clientId
                        override val clientSecret = config.clientSecret
                        override val languageCode = config.languageCode
                        override val countryCode = config.countryCode
                    }
                    SpotifyNetworkSource(tempConfig, appContext = applicationContext).accountInfo()
                }
            }
            loginButton.isEnabled = true
            loginSpotifyButton.isEnabled = true

            val info = result.getOrNull()
            if (info == null) {
                val err = result.exceptionOrNull()?.message
                val msg = if (!err.isNullOrBlank()) {
                    "${getString(R.string.login_failed)} ($err)"
                } else {
                    getString(R.string.login_failed)
                }
                showLoginStatus(msg)
                return@launch
            }

            config.cookie = rawCookie
            config.accountName = info.name
            config.accountHandle = info.handle
            config.accountAvatarUrl = info.avatarUrl
            cookieInput.setText("")
            loginStatusView.visibility = View.GONE
            renderAccountState()
            syncFullAccountToAxtra(autoTriggered = true)
        }
    }

    private fun refreshAccountProfileSilently() {
        scope.launch {
            val info = withContext(Dispatchers.IO) {
                runCatching {
                    SpotifyNetworkSource(config, appContext = applicationContext).accountInfo()
                }.getOrNull()
            } ?: return@launch
            config.accountName = info.name
            config.accountHandle = info.handle
            config.accountAvatarUrl = info.avatarUrl
            renderAccountState()
        }
    }

    private fun avatarCacheFile(): File = File(cacheDir, "account_avatar.png")

    private fun loadAccountAvatar(avatarUrl: String?) {
        val cacheFile = avatarCacheFile()
        if (cacheFile.isFile) {
            runCatching { BitmapFactory.decodeFile(cacheFile.absolutePath) }
                .getOrNull()
                ?.let { bmp ->
                    accountAvatarView.setImageBitmap(toCircularBitmap(bmp))
                }
        }
        val url = avatarUrl?.takeIf { it.isNotBlank() } ?: return
        scope.launch {
            val bmp = withContext(Dispatchers.IO) {
                runCatching {
                    val req = Request.Builder().url(url).get().build()
                    avatarHttp.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        val bytes = resp.body?.bytes() ?: return@use null
                        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@use null
                        FileOutputStream(cacheFile).use { fos ->
                            decoded.compress(Bitmap.CompressFormat.PNG, 100, fos)
                        }
                        decoded
                    }
                }.getOrNull()
            } ?: return@launch
            accountAvatarView.setImageBitmap(toCircularBitmap(bmp))
        }
    }

    private fun toCircularBitmap(source: Bitmap): Bitmap {
        val size = minOf(source.width, source.height).coerceAtLeast(1)
        val x = (source.width - size) / 2
        val y = (source.height - size) / 2
        val square = Bitmap.createBitmap(source, x, y, size, size)
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(square, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        val radius = size / 2f
        canvas.drawCircle(radius, radius, radius, paint)
        return output
    }

    private fun syncFullAccountToAxtra(autoTriggered: Boolean) {
        if (config.cookie.isNullOrBlank()) return
        syncAccountButton.isEnabled = false
        setLibraryButtonsEnabled(false)
        accountSyncStatusView.visibility = View.VISIBLE
        accountSyncStatusView.text = "Syncing Spotify account to Axtra Library…"

        scope.launch {
            val summary = withContext(Dispatchers.IO) {
                try {
                    val library = AxtraLibrary.connect(this@SettingsActivity)
                        ?: return@withContext getString(R.string.library_unavailable)
                    if (library.access() != LibraryAccess.EDIT) {
                        return@withContext if (autoTriggered) {
                            "Signed in! Enable Library 'Read & change' in Axtra MP → Network → Spotify, then tap Sync to Axtra."
                        } else {
                            "Grant 'Read & change' Library access in Axtra MP → Network → Spotify first."
                        }
                    }

                    val source = SpotifyNetworkSource(config, appContext = applicationContext)
                    var syncedLists = 0
                    var addedTracks = 0

                    suspend fun updateProgress(msg: String) {
                        withContext(Dispatchers.Main) {
                            accountSyncStatusView.text = msg
                        }
                    }

                    // 1. Liked Songs
                    updateProgress("Syncing Liked Songs…")
                    runCatching { source.playlist(SpotifyNetworkSource.LIKED_PLAYLIST_ID) }.getOrNull()?.let { liked ->
                        if (liked.tracks.isNotEmpty()) {
                            addedTracks += upsertAxtraPlaylist(library, "Spotify • Liked Songs", liked.tracks)
                            syncedLists++
                        }
                    }

                    // 2. User Playlists & Saved Albums
                    val (playlists, albums) = runCatching { source.userLibraryItems() }
                        .getOrDefault(emptyList<io.github.axtraplugins.ryzumi.spotify.parser.SpotifyParsers.LibraryItemRef>() to emptyList())

                    for ((idx, ref) in playlists.take(30).withIndex()) {
                        updateProgress("Syncing playlist ${idx + 1}/${minOf(playlists.size, 30)}: ${ref.title}…")
                        runCatching { source.playlist(ref.id) }.getOrNull()?.let { pl ->
                            if (pl.tracks.isNotEmpty()) {
                                addedTracks += upsertAxtraPlaylist(library, "Spotify • ${ref.title}", pl.tracks)
                                syncedLists++
                            }
                        }
                    }

                    for ((idx, ref) in albums.take(20).withIndex()) {
                        updateProgress("Syncing album ${idx + 1}/${minOf(albums.size, 20)}: ${ref.title}…")
                        runCatching { source.album(ref.id) }.getOrNull()?.let { album ->
                            if (album.tracks.isNotEmpty()) {
                                addedTracks += upsertAxtraPlaylist(library, "Spotify • ${ref.title}", album.tracks)
                                syncedLists++
                            }
                        }
                    }

                    // 3. Mix / Feed
                    updateProgress("Syncing Spotify Mix…")
                    runCatching { source.feed() }.getOrNull()?.let { feedTracks ->
                        if (feedTracks.isNotEmpty()) {
                            addedTracks += upsertAxtraPlaylist(library, "Spotify • Mix", feedTracks)
                            syncedLists++
                        }
                    }

                    "Synced $syncedLists playlists/albums (+$addedTracks new tracks) to Axtra."
                } catch (e: LibraryRefused) {
                    "Refused by Axtra MP (${e.reason}): ${e.message}"
                } catch (e: Exception) {
                    "Sync failed: ${e.javaClass.simpleName}: ${e.message}"
                }
            }

            config.lastSyncSummary = summary
            accountSyncStatusView.visibility = View.VISIBLE
            accountSyncStatusView.text = summary
            showLibraryOutput(summary)
            syncAccountButton.isEnabled = true
            refreshLibraryStatus()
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
                    val addedCount = upsertAxtraPlaylist(library, playlistName, tracks)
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

    private fun upsertAxtraPlaylist(
        library: AxtraLibrary,
        rawName: String,
        tracks: List<NetTrack>,
    ): Int {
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
        return addedCount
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

    @Suppress("DEPRECATION")
    private fun currentPluginVersion(): String =
        runCatching { packageManager.getPackageInfo(packageName, 0).versionName }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "1.3.1"

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            !notificationPrompted &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPrompted = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
    }

    private fun setupUpdateControls() {
        val currentVersion = currentPluginVersion()
        versionStatusView.text = "Version $currentVersion"

        val cachedTag = config.latestReleaseTag
        val cachedUrl = config.latestReleaseUrl
        if (!cachedTag.isNullOrBlank() &&
            !cachedUrl.isNullOrBlank() &&
            PluginUpdateChecker.isNewerVersion(currentVersion, cachedTag)
        ) {
            val cachedRelease = PluginUpdateChecker.ReleaseInfo(
                tagName = cachedTag,
                versionName = cachedTag.removePrefix("v").removePrefix("V"),
                htmlUrl = cachedUrl,
                apkDownloadUrl = config.latestApkUrl,
                notes = config.latestReleaseNotes,
            )
            showUpdateBanner(currentVersion, cachedRelease)
            maybeShowUpdateDialog(currentVersion, cachedRelease, force = false)
        }

        checkUpdateButton.setOnClickListener {
            checkForPluginUpdate(force = true)
        }

        val now = System.currentTimeMillis()
        if (now - config.lastUpdateCheckMs >= UPDATE_CHECK_INTERVAL_MS) {
            checkForPluginUpdate(force = false)
        }
    }

    private fun checkForPluginUpdate(force: Boolean) {
        val currentVersion = currentPluginVersion()
        if (force) {
            checkUpdateButton.isEnabled = false
            versionStatusView.text = getString(R.string.checking_updates)
        }
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { PluginUpdateChecker.fetchLatestRelease() }
            }
            if (force) {
                checkUpdateButton.isEnabled = true
            }

            val release = result.getOrNull()
            if (release == null) {
                if (force) {
                    val err = result.exceptionOrNull()?.message ?: "Unable to reach GitHub"
                    versionStatusView.text = "Version $currentVersion • Update check failed ($err)"
                    Toast.makeText(this@SettingsActivity, "Update check failed: $err", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            config.lastUpdateCheckMs = System.currentTimeMillis()
            config.latestReleaseTag = release.tagName
            config.latestReleaseUrl = release.htmlUrl
            config.latestApkUrl = release.apkDownloadUrl
            config.latestReleaseNotes = release.notes

            if (PluginUpdateChecker.isNewerVersion(currentVersion, release.tagName)) {
                showUpdateBanner(currentVersion, release)
                maybeShowUpdateDialog(currentVersion, release, force = force)
            } else {
                updateBanner.visibility = View.GONE
                versionStatusView.text = "Version $currentVersion • Up to date"
                if (force) {
                    Toast.makeText(
                        this@SettingsActivity,
                        "You're on the latest version (v$currentVersion).",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    private fun showUpdateBanner(
        currentVersion: String,
        release: PluginUpdateChecker.ReleaseInfo,
    ) {
        updateBanner.visibility = View.VISIBLE
        updateTitleView.text = "Update available: ${release.tagName} (installed v$currentVersion)"
        versionStatusView.text = "Version $currentVersion • Update available (${release.tagName})"

        val cleanedNotes = PluginUpdateChecker.formatReleaseNotes(release.notes, maxLines = 4)
        if (!cleanedNotes.isNullOrBlank()) {
            updateNotesView.visibility = View.VISIBLE
            updateNotesView.text = cleanedNotes
        } else {
            updateNotesView.visibility = View.GONE
        }

        updateDownloadButton.setOnClickListener { openExternalUrl(PluginUpdateChecker.PLUGIN_PAGE_URL) }
        updateReleaseButton.setOnClickListener { openExternalUrl(release.htmlUrl) }
    }

    private fun maybeShowUpdateDialog(
        currentVersion: String,
        release: PluginUpdateChecker.ReleaseInfo,
        force: Boolean,
    ) {
        if (!force && shownUpdateDialogTag == release.tagName) return
        shownUpdateDialogTag = release.tagName
        if (isFinishing || isDestroyed) return

        val notes = PluginUpdateChecker.formatReleaseNotes(release.notes, maxLines = 6)
        val message = buildString {
            append("Installed: v$currentVersion\n")
            append("Latest: ${release.tagName}")
            if (!notes.isNullOrBlank()) {
                append("\n\n")
                append(notes)
            }
        }

        AlertDialog.Builder(this)
            .setTitle("Update Available (${release.tagName})")
            .setMessage(message)
            .setPositiveButton(R.string.update_download) { _, _ ->
                openExternalUrl(PluginUpdateChecker.PLUGIN_PAGE_URL)
            }
            .setNeutralButton(R.string.update_view_release) { _, _ ->
                openExternalUrl(release.htmlUrl)
            }
            .setNegativeButton(R.string.update_later, null)
            .show()
    }

    private fun openExternalUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            Toast.makeText(this, "Could not open link: $url", Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val REQUEST_SPOTIFY_LOGIN = 1001
        private const val REQUEST_NOTIFICATIONS = 1002
        private const val UPDATE_CHECK_INTERVAL_MS = 30 * 60 * 1000L
    }
}
