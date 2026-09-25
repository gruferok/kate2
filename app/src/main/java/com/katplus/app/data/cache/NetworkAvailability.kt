package com.katplus.app.data.cache

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reactive view of "is the device online enough to download an MP3 right now?".
 * Listens for any validated network with INTERNET capability — Wi-Fi, cellular,
 * or ethernet all count. Used by [DownloadManager] to:
 *   1. Skip retry-count increments when failures are clearly due to no network.
 *   2. Auto-resume the queue once the device comes back online.
 */
@Singleton
class NetworkAvailability @Inject constructor(
    @ApplicationContext context: Context
) {
    private val cm: ConnectivityManager? =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val _online = MutableStateFlow(currentlyOnline())
    val online: StateFlow<Boolean> = _online.asStateFlow()

    fun isOnline(): Boolean = _online.value

    init {
        cm?.registerNetworkCallback(
            NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build(),
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    _online.value = currentlyOnline()
                }
                override fun onLost(network: Network) {
                    _online.value = currentlyOnline()
                }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    _online.value = currentlyOnline()
                }
            }
        )
    }

    private fun currentlyOnline(): Boolean {
        val mgr = cm ?: return false
        val active = mgr.activeNetwork ?: return false
        val caps = mgr.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
}
