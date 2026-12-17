package com.s1scope.mobile.data.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.Inet4Address
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * NsdManager-backed discovery of `_ola-telemetry._tcp` scooters.
 *
 * NsdManager serialises resolves, so adverts are queued and resolved one at
 * a time. A multicast lock is held while searching because many Wi-Fi stacks
 * filter mDNS traffic without one. Callers use [start]/[stop] from the
 * screen lifecycle; all state transitions are published through [state].
 */
class AndroidScooterDiscovery(context: Context) : ScooterDiscovery {

    private val nsdManager =
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    private val _state = MutableStateFlow(DiscoveryState())
    override val state: StateFlow<DiscoveryState> = _state.asStateFlow()

    private var listener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    // Broadcast fallback: mDNS multicast is not delivered to every scooter
    // head unit, so a UDP-broadcast probe runs alongside the NSD search and
    // its results are merged into the same list.
    private val broadcastDiscovery = BroadcastScooterDiscovery(
        onFound = { scooter ->
            _state.update { it.copy(scooters = ScooterDiscoveryRules.upsert(it.scooters, scooter)) }
        }
    )

    // NsdManager callbacks run on its own thread; the queue is shared with
    // start/stop on the main thread.
    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()

    // Guarded by NsdManager's single active resolve; callbacks clear it.
    @Volatile
    private var resolving = false

    @Volatile
    private var running = false

    override fun start() {
        if (running) return
        running = true
        acquireMulticastLock()
        broadcastDiscovery.start()
        _state.update { it.copy(searching = true, error = null) }

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                if (!isCurrent(this)) return
                _state.update { it.copy(searching = true, error = null) }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!isCurrent(this)) return
                resolveQueue.add(serviceInfo)
                resolveNext()
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                if (!isCurrent(this)) return
                _state.update {
                    it.copy(
                        scooters = ScooterDiscoveryRules.remove(
                            it.scooters,
                            serviceInfo.serviceName,
                        ),
                    )
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                // A late callback from an earlier session must not clear the
                // searching flag of the current one.
                if (listener !== this) return
                _state.update { it.copy(searching = false) }
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                if (listener !== this) return
                running = false
                releaseMulticastLock()
                _state.update {
                    it.copy(
                        searching = false,
                        error = "Could not search this network (NSD error $errorCode). " +
                            "Enter the host and port manually.",
                    )
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                if (listener !== this) return
                _state.update {
                    it.copy(error = "Could not stop the network search (NSD error $errorCode).")
                }
            }
        }

        listener = discoveryListener
        try {
            nsdManager.discoverServices(
                ScooterDiscoveryRules.SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                discoveryListener,
            )
        } catch (failure: RuntimeException) {
            running = false
            listener = null
            releaseMulticastLock()
            _state.update {
                it.copy(
                    searching = false,
                    error = "Network search is unavailable: " +
                        (failure.message ?: "unknown error") + ". Enter the host and port manually.",
                )
            }
        }
    }

    override fun stop() {
        running = false
        broadcastDiscovery.stop()
        val active = listener
        listener = null
        resolveQueue.clear()
        if (active != null) {
            runCatching { nsdManager.stopServiceDiscovery(active) }
        }
        releaseMulticastLock()
        _state.update { it.copy(searching = false) }
    }

    @Suppress("DEPRECATION") // resolveService works on every supported API level.
    private fun resolveNext() {
        if (!running || resolving) return
        val info = resolveQueue.poll() ?: return
        resolving = true
        try {
            nsdManager.resolveService(
                info,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        // One unreachable advert must not break the whole search.
                        resolving = false
                        resolveNext()
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        resolving = false
                        if (!running) return
                        val scooter = ScooterDiscoveryRules.toDiscovered(
                            serviceName = serviceInfo.serviceName,
                            host = hostAddress(serviceInfo),
                            port = serviceInfo.port,
                        )
                        if (scooter != null) {
                            _state.update {
                                it.copy(
                                    scooters = ScooterDiscoveryRules.upsert(
                                        it.scooters,
                                        scooter,
                                    ),
                                )
                            }
                        }
                        resolveNext()
                    }
                },
            )
        } catch (failure: RuntimeException) {
            // The manager refuses resolves while stopping; retry on the next find.
            resolving = false
        }
    }

    /** Prefers IPv4: the connection form does not accept IPv6 literals. */
    private fun hostAddress(info: NsdServiceInfo): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val addresses = info.hostAddresses
            (addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull())?.hostAddress
        } else {
            @Suppress("DEPRECATION")
            info.host?.hostAddress
        }

    /** True while [discoveryListener] is the session that is still active. */
    private fun isCurrent(discoveryListener: NsdManager.DiscoveryListener): Boolean =
        running && listener === discoveryListener

    private fun acquireMulticastLock() {
        if (multicastLock != null) return
        val lock = wifiManager
            .createMulticastLock("s1scope-mdns")
            .apply { setReferenceCounted(false) }
        runCatching { lock.acquire() }
        multicastLock = lock
    }

    private fun releaseMulticastLock() {
        multicastLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        multicastLock = null
    }
}
