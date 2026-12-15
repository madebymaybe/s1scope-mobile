package com.s1scope.mobile.data.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * Default-network changes from [ConnectivityManager].
 *
 * Registering the callback reports the current network immediately, so the
 * first observation only initialises the state; a real switch (Wi-Fi to
 * mobile data or back, or losing the network) emits afterwards. Only the
 * default network's identity is tracked, not every capability update.
 */
class AndroidNetworkMonitor(context: Context) : NetworkMonitor {

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE)
            as ConnectivityManager

    override fun changes(): Flow<Unit> = callbackFlow {
        var initialized = false
        var current: Network? = null
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!initialized) {
                    // The registration snapshot, not a switch.
                    initialized = true
                    current = network
                    return
                }
                if (network == current) return
                current = network
                trySend(Unit)
            }

            override fun onLost(network: Network) {
                if (!initialized || network != current) return
                current = null
                trySend(Unit)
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
}
