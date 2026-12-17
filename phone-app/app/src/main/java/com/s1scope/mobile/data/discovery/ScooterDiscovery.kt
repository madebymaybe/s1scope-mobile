package com.s1scope.mobile.data.discovery

import kotlinx.coroutines.flow.StateFlow

/** mDNS service type advertised by the scooter head unit on the LAN. */
const val SCOOTER_SERVICE_TYPE = "_ola-telemetry._tcp"

/**
 * One scooter found on the LAN, already resolved to an address.
 *
 * [viaBroadcast] marks the generic fallback entry (mDNS was not delivered, so
 * the scooter answered a UDP broadcast probe); it has no real service name.
 * The same scooter can be found both ways, so [ScooterDiscoveryRules.upsert]
 * keeps one entry per address and prefers the mDNS-named one.
 */
data class DiscoveredScooter(
    val serviceName: String,
    val host: String,
    val port: Int,
    val viaBroadcast: Boolean = false,
)

/**
 * State of the LAN search shown on the connection screen.
 *
 * [scooters] survives start/stop so a returning screen can show the last
 * results while a fresh search runs. [error] is set only for failures of the
 * search itself; a single service that fails to resolve is simply skipped.
 */
data class DiscoveryState(
    val searching: Boolean = false,
    val scooters: List<DiscoveredScooter> = emptyList(),
    val error: String? = null,
)

/**
 * Thin boundary around Android's [android.net.nsd.NsdManager].
 *
 * Implementations only talk to the platform; every decision that can be made
 * from data (host normalisation, merging, ordering) lives in
 * [ScooterDiscoveryRules] so it is unit-testable on the JVM.
 */
interface ScooterDiscovery {
    val state: StateFlow<DiscoveryState>

    /** Starts searching; safe to call repeatedly while already searching. */
    fun start()

    /** Stops searching and releases the multicast lock. */
    fun stop()
}

/** Pure, Android-free rules used by the discovery implementation and UI. */
object ScooterDiscoveryRules {
    /**
     * Service type passed to NsdManager, which expects the trailing dot.
     * [SCOOTER_SERVICE_TYPE] is the display form without it.
     */
    const val SERVICE_TYPE = "$SCOOTER_SERVICE_TYPE."

    /**
     * mDNS host names arrive with a trailing dot (`scooter.local.`) while
     * resolved addresses are bare IPs; both become the same clean host.
     * Returns null for blank input or anything the host field would reject.
     */
    fun normalizeHost(raw: String?): String? {
        val host = raw?.trim()?.trimEnd('.') ?: return null
        return host.takeIf { it.isNotEmpty() && it.none(Char::isWhitespace) }
    }

    /** Builds an entry, or null when the advert is unusable (no host, bad port). */
    fun toDiscovered(serviceName: String, host: String?, port: Int): DiscoveredScooter? {
        val name = serviceName.trim().takeIf { it.isNotEmpty() } ?: return null
        val normalized = normalizeHost(host) ?: return null
        if (port !in 1..65535) return null
        return DiscoveredScooter(name, normalized, port)
    }

    /**
     * Replaces an entry with the same service name (a re-advert may change the
     * address or port) and keeps the list stable and sorted for the UI.
     *
     * One physical scooter can be found twice - by mDNS (real name) and by the
     * UDP-broadcast fallback (generic name) - so entries are also deduplicated
     * by address, preferring the mDNS-named one in either arrival order.
     */
    fun upsert(
        existing: List<DiscoveredScooter>,
        scooter: DiscoveredScooter,
    ): List<DiscoveredScooter> {
        val sameAddress = existing.filter { it.host == scooter.host && it.port == scooter.port }
        // A generic broadcast entry never replaces a named mDNS entry.
        if (scooter.viaBroadcast && sameAddress.any { !it.viaBroadcast }) return existing
        return (existing - sameAddress.toSet())
            .filterNot { it.serviceName == scooter.serviceName }
            .plus(scooter)
            .sortedWith(compareBy({ it.serviceName }, { it.host }, { it.port }))
    }

    /** Drops a service the network reported as gone. */
    fun remove(existing: List<DiscoveredScooter>, serviceName: String): List<DiscoveredScooter> =
        existing.filterNot { it.serviceName == serviceName }
}
