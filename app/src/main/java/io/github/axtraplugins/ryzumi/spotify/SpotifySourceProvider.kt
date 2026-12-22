package io.github.axtraplugins.ryzumi.spotify

import frb.axtra.network.NetworkSource
import frb.axtra.network.NetworkSourceProvider
import io.github.axtraplugins.ryzumi.spotify.config.PrefsSpotifyConfig
import io.github.axtraplugins.ryzumi.spotify.update.PluginUpdateNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Exported ContentProvider discovered by Axtra MP via `frb.axtra.network.action.SOURCE`.
 */
class SpotifySourceProvider : NetworkSourceProvider() {
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun createSource(): NetworkSource {
        val appContext = requireNotNull(context).applicationContext
        backgroundScope.launch {
            runCatching { PluginUpdateNotifier.checkAndNotifyInBackground(appContext) }
        }
        val config = PrefsSpotifyConfig(appContext)
        return SpotifyNetworkSource(config, appContext = appContext)
    }
}
