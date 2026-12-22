package io.github.axtraplugins.ryzumi.spotify.update

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import io.github.axtraplugins.ryzumi.spotify.config.PrefsSpotifyConfig

/**
 * Checks GitHub Releases in the background when Axtra MP connects to the plugin
 * and posts a notification linking to the Axtra plugin page when a new version is available.
 */
object PluginUpdateNotifier {
    private const val CHANNEL_ID = "spotify_plugin_updates"
    private const val CHANNEL_NAME = "Plugin Updates"
    private const val NOTIFICATION_ID = 7002
    private const val BACKGROUND_CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

    @Suppress("DEPRECATION")
    fun checkAndNotifyInBackground(context: Context) {
        val appContext = context.applicationContext
        val config = PrefsSpotifyConfig(appContext)
        val now = System.currentTimeMillis()
        if (now - config.lastUpdateCheckMs < BACKGROUND_CHECK_INTERVAL_MS) return

        val currentVersion = runCatching {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return

        val release = runCatching { PluginUpdateChecker.fetchLatestRelease() }.getOrNull() ?: return
        config.lastUpdateCheckMs = now
        config.latestReleaseTag = release.tagName
        config.latestReleaseUrl = release.htmlUrl
        config.latestApkUrl = release.apkDownloadUrl
        config.latestReleaseNotes = release.notes

        if (PluginUpdateChecker.isNewerVersion(currentVersion, release.tagName) &&
            config.lastNotifiedReleaseTag != release.tagName
        ) {
            showUpdateNotification(appContext, currentVersion, release)
            config.lastNotifiedReleaseTag = release.tagName
        }
    }

    fun showUpdateNotification(
        context: Context,
        currentVersion: String,
        release: PluginUpdateChecker.ReleaseInfo,
    ) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Notifies when a new Spotify plugin update is available"
        }
        manager.createNotificationChannel(channel)

        val openIntent = Intent(Intent.ACTION_VIEW, Uri.parse(PluginUpdateChecker.PLUGIN_PAGE_URL)).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Spotify Plugin Update (${release.tagName})")
            .setContentText("New version available (v$currentVersion → ${release.tagName}). Tap to update.")
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        manager.notify(NOTIFICATION_ID, notification)
    }
}
