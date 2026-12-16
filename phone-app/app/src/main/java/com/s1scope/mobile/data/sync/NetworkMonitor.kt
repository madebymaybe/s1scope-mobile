package com.s1scope.mobile.data.sync

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import java.io.Closeable

/**
 * Transport kinds of the default network, as reported by Android's
 * `NetworkCapabilities` (see `AndroidNetworkMonitor`). Kept Android-free so
 * endpoint selection and auto-connect decisions are JVM-testable: the Android
 * implementation maps platform transports onto these values, everything else
 * reasons only about this enum.
 */
enum class NetworkTransport { WIFI, ETHERNET, CELLULAR, VPN, OTHER }

/**
 * Kind of the current default network. [CELLULAR] means cellular-only: no
 * Wi-Fi/Ethernet/VPN transport is present, so a private LAN address (the
 * scooter's home address) cannot be reachable. [VPN] is reported when a VPN
 * rides over cellular/the detected transport, because such a network may
 * legitimately reach the scooter LAN. [NONE] is a known absence of a default
 * network; [UNKNOWN] means the platform could not be asked (tests, no
 * monitor, unrecognised transports) and callers preserve the historic
 * local-first behaviour for it.
 */
enum class DefaultNetworkKind {
    WIFI,
    ETHERNET,
    CELLULAR,
    VPN,
    NONE,
    UNKNOWN,
    ;

    /** True when a saved private-LAN host cannot be reached on this network. */
    fun isCellularOnly(): Boolean = this == CELLULAR

    /**
     * True when this kind proves a local network the scooter LAN may be
     * reachable on: Wi-Fi/Ethernet are local by definition, and a VPN may
     * route to the scooter LAN. Deliberately excludes [UNKNOWN]: an
     * unrecognised transport proves nothing about reachability, so a network
     * *return* to a local network is only acted on once the kind is proven.
     * ([UNKNOWN] keeps the historic local-first behaviour at cold start,
     * where the startup decision is taken once instead.)
     */
    fun isLocalLikely(): Boolean =
        this == WIFI || this == ETHERNET || this == VPN

    companion object {
        /**
         * Maps the transports of the default network onto a kind.
         *
         * Priority is deliberate: Wi-Fi and Ethernet prove a local network,
         * and a VPN (even over cellular) may route to the scooter LAN, so all
         * three outrank bare cellular. An active network whose transports are
         * all unrecognised is [UNKNOWN]; [hasActiveNetwork] false is [NONE].
         */
        fun fromTransports(
            hasActiveNetwork: Boolean,
            transports: Collection<NetworkTransport>,
        ): DefaultNetworkKind {
            if (!hasActiveNetwork) return NONE
            val present = transports.toSet()
            return when {
                NetworkTransport.WIFI in present -> WIFI
                NetworkTransport.ETHERNET in present -> ETHERNET
                NetworkTransport.VPN in present -> VPN
                NetworkTransport.CELLULAR in present -> CELLULAR
                else -> UNKNOWN
            }
        }

        /** Convenience for a known-active network: [fromTransports] with `hasActiveNetwork = true`. */
        fun fromTransports(transports: Collection<NetworkTransport>): DefaultNetworkKind =
            fromTransports(hasActiveNetwork = true, transports = transports)
    }
}

/**
 * Source of default-network changes while relay sync runs, plus the kind of
 * the current default network.
 *
 * The flow registers the platform callback when collection starts and
 * unregisters it when the collection is cancelled, so the registration lives
 * exactly as long as the reconnect loop. [currentKind] is a cheap synchronous
 * read used when (re)building endpoint inputs for each attempt; the default
 * implementation reports [DefaultNetworkKind.UNKNOWN] (historic behaviour:
 * local-first). [kindChanges] carries the new kind itself for consumers that
 * react to a return to a local network, without disturbing [changes] (the
 * relay sync client consumes that one).
 */
interface NetworkMonitor : Closeable {

    /**
     * Emits once per default-network change (Wi-Fi <-> mobile data, or the
     * network going away). Conflated by the client: only the fact that
     * something changed matters, not how many callbacks fired.
     */
    fun changes(): Flow<Unit>

    /**
     * Emits the kind of the default network once per change, for consumers
     * that must tell *where* the network went (cellular -> Wi-Fi is a LAN
     * regain; Wi-Fi -> cellular is not) rather than merely that it changed.
     * The default derives the kind from [currentKind] at each [changes]
     * emission, keeping existing monitors working; implementations that are
     * handed the kind by the platform callback (Android) override this with
     * the callback's own value. Emissions may repeat a kind; consumers that
     * need transitions dedupe themselves (see `NetworkReturnResumeGate`).
     */
    fun kindChanges(): Flow<DefaultNetworkKind> = changes().map { currentKind() }

    /** Kind of the default network right now, or [DefaultNetworkKind.UNKNOWN] when it cannot be known. */
    fun currentKind(): DefaultNetworkKind = DefaultNetworkKind.UNKNOWN

    override fun close() {}

    companion object {
        /** No connectivity source (unit tests, platforms without one). */
        val None: NetworkMonitor = object : NetworkMonitor {
            override fun changes(): Flow<Unit> = emptyFlow()
            override fun currentKind(): DefaultNetworkKind = DefaultNetworkKind.UNKNOWN
        }
    }
}
