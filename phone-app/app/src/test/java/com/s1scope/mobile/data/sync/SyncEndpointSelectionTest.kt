package com.s1scope.mobile.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The endpoint selection matrix: local scooter preferred when a LAN host and
 * API key are saved, relay as the fallback, and neither when nothing is
 * configured. Also pins the sticky-until-disconnect and demotion rules the
 * reconnect loop drives through [SyncEndpointSelector].
 */
class SyncEndpointSelectionTest {

    private val relayConfig = RelaySyncConfig(
        host = "95.135.166.158",
        port = 50051,
        tls = true,
        enabled = true,
        phoneIdHex = "00112233445566778899aabbccddeeff",
    )

    private fun inputs(
        relay: RelaySyncConfig = relayConfig,
        discoveredHost: String? = null,
        savedLanHost: String? = null,
        savedApiKey: String? = null,
        localPort: Int = SyncEndpoint.LOCAL_SYNC_PORT,
        networkKind: DefaultNetworkKind = DefaultNetworkKind.UNKNOWN,
        hasLiveDiscovery: Boolean = false,
    ) = SyncEndpointInputs(
        relay = relay,
        discoveredLocalHost = discoveredHost,
        savedLanHost = savedLanHost,
        savedApiKey = savedApiKey,
        localPort = localPort,
        networkKind = networkKind,
        hasLiveDiscovery = hasLiveDiscovery,
    )

    @Test
    fun `discovered scooter is preferred over the relay and uses the local sync port`() {
        val candidates = SyncEndpointPolicy.candidates(
            inputs(
                discoveredHost = "192.168.29.93",
                savedLanHost = "192.168.1.9",
                savedApiKey = "secret-key",
            ),
        )

        assertEquals(2, candidates.size)
        val local = candidates[0]
        assertEquals(SyncTransportKind.LOCAL_SCOOTER, local.kind)
        assertEquals("the mDNS host wins over the saved host", "192.168.29.93", local.host)
        assertEquals(50052, local.port)
        assertEquals(false, local.tls)
        assertEquals("secret-key", local.apiKey)
        assertEquals("Local scooter · 192.168.29.93:50052", local.displayLabel())
        assertEquals(SyncTransportKind.RELAY, candidates[1].kind)
    }

    @Test
    fun `saved LAN host is used when discovery has not found the scooter`() {
        val candidates = SyncEndpointPolicy.candidates(
            inputs(savedLanHost = "192.168.29.93", savedApiKey = "secret-key"),
        )

        assertEquals("192.168.29.93", candidates.first().host)
    }

    @Test
    fun `endpoint text never contains the API key`() {
        val local = SyncEndpoint.local("192.168.29.93", null, "top-secret-key")!!

        assertFalse(local.displayLabel().contains("top-secret-key"))
        assertFalse(local.toString().contains("top-secret-key"))
        assertTrue(local.toString().contains("<redacted>"))
    }

    @Test
    fun `local endpoint needs both a host and a saved API key`() {
        assertEquals(
            listOf(SyncTransportKind.RELAY),
            SyncEndpointPolicy.candidates(
                inputs(savedLanHost = "192.168.29.93", savedApiKey = null),
            ).map { it.kind },
        )
        assertEquals(
            listOf(SyncTransportKind.RELAY),
            SyncEndpointPolicy.candidates(
                inputs(savedLanHost = "192.168.29.93", savedApiKey = "  "),
            ).map { it.kind },
        )
        assertEquals(
            listOf(SyncTransportKind.RELAY),
            SyncEndpointPolicy.candidates(
                inputs(savedLanHost = null, savedApiKey = "secret-key"),
            ).map { it.kind },
        )
    }

    @Test
    fun `prefer-local off ignores the scooter even when it is saved`() {
        val candidates = SyncEndpointPolicy.candidates(
            inputs(
                relay = relayConfig.copy(preferLocalSync = false),
                discoveredHost = "192.168.29.93",
                savedApiKey = "secret-key",
            ),
        )

        assertEquals(listOf(SyncTransportKind.RELAY), candidates.map { it.kind })
    }

    @Test
    fun `relay disabled but local available still syncs locally`() {
        val candidates = SyncEndpointPolicy.candidates(
            inputs(
                relay = relayConfig.copy(enabled = false),
                savedLanHost = "192.168.29.93",
                savedApiKey = "secret-key",
            ),
        )

        assertEquals(1, candidates.size)
        assertEquals(SyncTransportKind.LOCAL_SCOOTER, candidates.single().kind)
    }

    @Test
    fun `neither endpoint configured selects nothing`() {
        val noRelay = inputs(relay = RelaySyncConfig(phoneIdHex = relayConfig.phoneIdHex))

        assertTrue(SyncEndpointPolicy.candidates(noRelay).isEmpty())
        assertNull(SyncEndpointPolicy.select(noRelay, sticky = null, excluded = emptySet()))
        assertNull(SyncEndpointSelector().select(noRelay))
    }

    @Test
    fun `relay endpoint carries its settings and never the API key`() {
        val candidates = SyncEndpointPolicy.candidates(
            inputs(
                relay = relayConfig.copy(preferLocalSync = false),
                savedLanHost = "192.168.29.93",
                savedApiKey = "secret-key",
            ),
        )
        val relay = candidates.single()

        assertEquals("95.135.166.158", relay.host)
        assertEquals(50051, relay.port)
        assertEquals(true, relay.tls)
        assertNull("the relay must not receive the scooter API key", relay.apiKey)
        assertEquals("Relay · 95.135.166.158:50051", relay.displayLabel())
    }

    @Test
    fun `local port is configurable and invalid ports fall back to the default`() {
        val custom = inputs(
            savedLanHost = "192.168.29.93",
            savedApiKey = "secret-key",
            localPort = 50099,
        ).localCandidate()
        val invalid = inputs(
            savedLanHost = "192.168.29.93",
            savedApiKey = "secret-key",
            localPort = 0,
        ).localCandidate()

        assertEquals(50099, custom?.port)
        assertEquals(SyncEndpoint.LOCAL_SYNC_PORT, invalid?.port)
    }

    // --- network-aware eligibility ------------------------------------------

    @Test
    fun `cellular-only omits the saved local candidate and selects the relay`() {
        val away = inputs(
            savedLanHost = "192.168.29.93",
            savedApiKey = "secret-key",
            networkKind = DefaultNetworkKind.CELLULAR,
        )

        assertFalse(SyncEndpointPolicy.isLocalEligible(away))
        assertNull(away.localCandidate())
        assertEquals(
            listOf(SyncTransportKind.RELAY),
            SyncEndpointPolicy.candidates(away).map { it.kind },
        )
        assertEquals(
            SyncTransportKind.RELAY,
            SyncEndpointSelector().select(away)?.kind,
        )
    }

    @Test
    fun `cellular with only a local endpoint configured selects nothing`() {
        val away = inputs(
            relay = relayConfig.copy(enabled = false),
            savedLanHost = "192.168.29.93",
            savedApiKey = "secret-key",
            networkKind = DefaultNetworkKind.CELLULAR,
        )

        assertTrue(SyncEndpointPolicy.candidates(away).isEmpty())
        assertNull(SyncEndpointSelector().select(away))
    }

    @Test
    fun `live discovery on cellular keeps the local candidate`() {
        val discovered = inputs(
            discoveredHost = "192.168.29.93",
            savedApiKey = "secret-key",
            networkKind = DefaultNetworkKind.CELLULAR,
        )
        val flagged = inputs(
            savedLanHost = "192.168.29.93",
            savedApiKey = "secret-key",
            networkKind = DefaultNetworkKind.CELLULAR,
            hasLiveDiscovery = true,
        )

        assertEquals(
            SyncTransportKind.LOCAL_SCOOTER,
            SyncEndpointPolicy.candidates(discovered).first().kind,
        )
        assertEquals(
            SyncTransportKind.LOCAL_SCOOTER,
            SyncEndpointPolicy.candidates(flagged).first().kind,
        )
    }

    @Test
    fun `wifi ethernet vpn none and unknown all keep local-first`() {
        listOf(
            DefaultNetworkKind.WIFI,
            DefaultNetworkKind.ETHERNET,
            DefaultNetworkKind.VPN,
            DefaultNetworkKind.NONE,
            DefaultNetworkKind.UNKNOWN,
        ).forEach { kind ->
            val atHome = inputs(
                savedLanHost = "192.168.29.93",
                savedApiKey = "secret-key",
                networkKind = kind,
            )
            assertTrue("kind=$kind must keep local eligible", SyncEndpointPolicy.isLocalEligible(atHome))
            assertEquals(
                "kind=$kind must prefer local",
                SyncTransportKind.LOCAL_SCOOTER,
                SyncEndpointPolicy.candidates(atHome).first().kind,
            )
        }
    }

    @Test
    fun `a sticky local endpoint cannot resurrect an omitted cellular candidate`() {
        val local = SyncEndpoint.local("192.168.29.93", null, "secret-key")!!
        val away = inputs(
            savedLanHost = "192.168.29.93",
            savedApiKey = "secret-key",
            networkKind = DefaultNetworkKind.CELLULAR,
        )

        assertEquals(
            SyncTransportKind.RELAY,
            SyncEndpointPolicy.select(away, sticky = local, excluded = emptySet())?.kind,
        )
    }

    @Test
    fun `local endpoint budgets are shorter than the relay budgets`() {
        val local = SyncEndpoint.local("192.168.29.93", null, "secret-key")!!
        val relay = SyncEndpoint.relay(relayConfig)!!

        assertEquals(5_000L, local.preAuthTimeoutMs)
        assertEquals(30_000L, relay.preAuthTimeoutMs)
        assertTrue(local.preAuthTimeoutMs < relay.preAuthTimeoutMs)
        assertEquals(5_000L, local.connectTimeoutMs)
        assertEquals(10_000L, relay.connectTimeoutMs)
        assertTrue(local.connectTimeoutMs < relay.connectTimeoutMs)
    }

    // --- selector: fallback, stickiness, re-evaluation ---------------------

    @Test
    fun `pre-auth local failure falls back to the relay`() {
        val selector = SyncEndpointSelector()
        val both = inputs(
            discoveredHost = "192.168.29.93",
            savedApiKey = "wrong-key",
        )
        val local = selector.select(both)!!
        assertEquals(SyncTransportKind.LOCAL_SCOOTER, local.kind)

        // UNAUTHENTICATED from the scooter (bad key) or UNAVAILABLE (local
        // sync disabled): either way the loop demotes and retries the relay.
        selector.onPreAuthFailure(local)

        val fallback = selector.select(both)!!
        assertEquals(SyncTransportKind.RELAY, fallback.kind)
        assertTrue(local in selector.unavailableEndpoints())
    }

    @Test
    fun `all candidates demoted selects nothing until the round resets`() {
        val selector = SyncEndpointSelector()
        val both = inputs(savedLanHost = "192.168.29.93", savedApiKey = "secret-key")
        val local = selector.select(both)!!
        selector.onPreAuthFailure(local)
        val relay = selector.select(both)!!
        selector.onPreAuthFailure(relay)

        assertNull(selector.select(both))

        selector.resetUnavailable()
        assertEquals(local, selector.select(both))
    }

    @Test
    fun `authenticated endpoint sticks through discovery updates until it disconnects`() {
        val selector = SyncEndpointSelector()
        val both = inputs(savedLanHost = "192.168.29.93", savedApiKey = "secret-key")
        val local = selector.select(both)!!
        selector.onPreAuthFailure(local)
        val relay = selector.select(both)!!
        selector.onAuthenticated(relay)

        // A discovery update clears the local demotion, but the authenticated
        // relay session must not be interrupted or oscillated away from.
        selector.onReevaluation()
        assertTrue(selector.isSticky(relay))
        assertEquals("sticky relay wins over the fresh preference", relay, selector.select(both))

        selector.onDisconnected(relay)
        assertFalse(selector.isSticky(relay))
        assertEquals(
            "after disconnect the re-evaluated preference applies",
            local,
            selector.select(both),
        )
    }

    @Test
    fun `authenticated session that drops transiently is not demoted`() {
        val selector = SyncEndpointSelector()
        val both = inputs(savedLanHost = "192.168.29.93", savedApiKey = "secret-key")
        val local = selector.select(both)!!
        selector.onAuthenticated(local)

        selector.onDisconnected(local)

        assertTrue(selector.unavailableEndpoints().isEmpty())
        assertEquals(local, selector.select(both))
    }

    @Test
    fun `network or discovery re-evaluation restores the preferred endpoint`() {
        val selector = SyncEndpointSelector()
        val both = inputs(savedLanHost = "192.168.29.93", savedApiKey = "secret-key")
        val local = selector.select(both)!!
        selector.onPreAuthFailure(local)
        assertEquals(SyncTransportKind.RELAY, selector.select(both)?.kind)

        // The network changed (or discovery updated) before any session
        // authenticated: forget the demotion and prefer local again.
        selector.onReevaluation()

        assertEquals(local, selector.select(both))
    }
}
