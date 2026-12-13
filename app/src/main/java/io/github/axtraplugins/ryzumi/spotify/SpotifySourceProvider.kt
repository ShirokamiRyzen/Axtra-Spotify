package io.github.axtraplugins.ryzumi.spotify

import frb.axtra.network.NetworkSource
import frb.axtra.network.NetworkSourceProvider
import io.github.axtraplugins.ryzumi.spotify.config.PrefsSpotifyConfig

/**
 * Exported ContentProvider discovered by Axtra MP via `frb.axtra.network.action.SOURCE`.
 */
class SpotifySourceProvider : NetworkSourceProvider() {
    override fun createSource(): NetworkSource {
        val appContext = requireNotNull(context).applicationContext
        val config = PrefsSpotifyConfig(appContext)
        return SpotifyNetworkSource(config, appContext = appContext)
    }
}
