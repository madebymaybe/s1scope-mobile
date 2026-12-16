package com.s1scope.mobile.data.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.map

/**
 * Default-network changes and kind from [ConnectivityManager].
 *
 * Registering the callback reports the current network immediately, so the
 * first observation only initialises the state; a real switch (Wi-Fi to
 * mobile data or back, or losing the network) emits afterwards. Capability
 * changes that move the default network between kinds (for example a VPN
 * coming up over cellular) also emit, so an active local session is closed
 * and endpoint selection re-runs with the new kind.
 *
 * [currentKind] asks the platform for the active network's capabilities on
 * demand (and falls back to the last kind the callback reported), so endpoint
 * inputs built between callbacks still see cellular-only as cellular-only.
 *
 * Both streams share one callback implementation: [kindChanges] emits the
 * new kind, and [changes] is exactly that stream mapped to [Unit] — the
 * emission points (a new default network, a kind-changing capability
 * update, losing the network) are unchanged, so the relay sync client's
 * reconnect-on-change behaviour is preserved. Each collector registers its
 * own platform callback, as before.
 */
class AndroidNetworkMonitor(context: Context) : NetworkMonitor {

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE)
            as ConnectivityManager

    @Volatile
    private var lastKind: DefaultNetworkKind = DefaultNetworkKind.UNKNOWN

    override fun currentKind(): DefaultNetworkKind {
        val kind = runCatching {
            val network = connectivityManager.activeNetwork
            if (network == null) {
                DefaultNetworkKind.NONE
            } else {
                kindOf(connectivityManager.getNetworkCapabilities(network))
            }
        }.getOrNull() ?: return lastKind
        lastKind = kind
        return kind
    }

    /** The historic unit stream: [kindChanges] with the kind dropped. */
    override fun changes(): Flow<Unit> = kindChanges().map { Unit }

    override fun kindChanges(): Flow<DefaultNetworkKind> = callbackFlow {
        var initialized = false
        var current: Network? = null
        var currentKind: DefaultNetworkKind = DefaultNetworkKind.UNKNOWN

        fun noteKind(network: Network, capabilities: NetworkCapabilities?) {
            if (network != current) return
            val kind = kindOf(capabilities)
            val changed = initialized && kind != currentKind && kind != DefaultNetworkKind.UNKNOWN
            currentKind = kind
            lastKind = kind
            if (changed) trySend(kind)
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val kind = runCatching {
                    kindOf(connectivityManager.getNetworkCapabilities(network))
                }.getOrDefault(DefaultNetworkKind.UNKNOWN)
                if (!initialized) {
                    // The registration snapshot, not a switch.
                    initialized = true
                    current = network
                    currentKind = kind
                    lastKind = kind
                    return
                }
                if (network == current) {
                    noteKind(network, runCatching {
                        connectivityManager.getNetworkCapabilities(network)
                    }.getOrNull())
                    return
                }
                current = network
                currentKind = kind
                lastKind = kind
                trySend(kind)
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                noteKind(network, networkCapabilities)
            }

            override fun onLost(network: Network) {
                if (!initialized || network != current) return
                current = null
                lastKind = DefaultNetworkKind.NONE
                trySend(DefaultNetworkKind.NONE)
            }
        }
        try {
            connectivityManager.registerDefaultNetworkCallback(callback)
        } catch (failure: RuntimeException) {
            close(failure)
            return@callbackFlow
        }
        awaitClose { runCatching { connectivityManager.unregisterNetworkCallback(callback) } }
    }

    private fun kindOf(capabilities: NetworkCapabilities?): DefaultNetworkKind {
        if (capabilities == null) return DefaultNetworkKind.UNKNOWN
        val transports = buildList {
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                add(NetworkTransport.WIFI)
            }
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                add(NetworkTransport.ETHERNET)
            }
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                add(NetworkTransport.CELLULAR)
            }
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                add(NetworkTransport.VPN)
            }
        }
        // An active network with no recognised transport (for example
        // bluetooth-only) maps to UNKNOWN, not NONE.
        return DefaultNetworkKind.fromTransports(hasActiveNetwork = true, transports = transports)
    }
}
