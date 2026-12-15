package com.s1scope.mobile.data.sync

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.io.Closeable

/**
 * Source of default-network changes while relay sync runs.
 *
 * The flow registers the platform callback when collection starts and
 * unregisters it when the collection is cancelled, so the registration lives
 * exactly as long as the reconnect loop.
 */
interface NetworkMonitor : Closeable {

    /**
     * Emits once per default-network change (Wi-Fi <-> mobile data, or the
     * network going away). Conflated by the client: only the fact that
     * something changed matters, not how many callbacks fired.
     */
    fun changes(): Flow<Unit>

    override fun close() {}

    companion object {
        /** No connectivity source (unit tests, platforms without one). */
        val None: NetworkMonitor = object : NetworkMonitor {
            override fun changes(): Flow<Unit> = emptyFlow()
        }
    }
}
