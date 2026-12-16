package com.s1scope.mobile.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure default-network-kind mapping: the Android monitor feeds transport
 * booleans into [DefaultNetworkKind.fromTransports], and endpoint policy /
 * auto-connect reason only about the resulting kind.
 */
class NetworkKindTest {

    @Test
    fun `single transports map to their kind`() {
        assertEquals(
            DefaultNetworkKind.WIFI,
            DefaultNetworkKind.fromTransports(setOf(NetworkTransport.WIFI)),
        )
        assertEquals(
            DefaultNetworkKind.ETHERNET,
            DefaultNetworkKind.fromTransports(setOf(NetworkTransport.ETHERNET)),
        )
        assertEquals(
            DefaultNetworkKind.CELLULAR,
            DefaultNetworkKind.fromTransports(setOf(NetworkTransport.CELLULAR)),
        )
        assertEquals(
            DefaultNetworkKind.VPN,
            DefaultNetworkKind.fromTransports(setOf(NetworkTransport.VPN)),
        )
    }

    @Test
    fun `wifi and ethernet outrank cellular and vpn`() {
        assertEquals(
            DefaultNetworkKind.WIFI,
            DefaultNetworkKind.fromTransports(
                setOf(NetworkTransport.WIFI, NetworkTransport.CELLULAR, NetworkTransport.VPN),
            ),
        )
        assertEquals(
            DefaultNetworkKind.ETHERNET,
            DefaultNetworkKind.fromTransports(
                setOf(NetworkTransport.ETHERNET, NetworkTransport.CELLULAR),
            ),
        )
    }

    @Test
    fun `vpn over cellular is vpn, not cellular-only`() {
        val kind = DefaultNetworkKind.fromTransports(
            setOf(NetworkTransport.CELLULAR, NetworkTransport.VPN),
        )
        assertEquals(DefaultNetworkKind.VPN, kind)
        assertFalse(kind.isCellularOnly())
    }

    @Test
    fun `cellular alone is cellular-only`() {
        val kind = DefaultNetworkKind.fromTransports(setOf(NetworkTransport.CELLULAR))
        assertTrue(kind.isCellularOnly())
    }

    @Test
    fun `no active network is none and unrecognised transports are unknown`() {
        assertEquals(
            DefaultNetworkKind.NONE,
            DefaultNetworkKind.fromTransports(
                hasActiveNetwork = false,
                transports = setOf(NetworkTransport.CELLULAR),
            ),
        )
        assertEquals(
            DefaultNetworkKind.UNKNOWN,
            DefaultNetworkKind.fromTransports(setOf(NetworkTransport.OTHER)),
        )
        assertEquals(
            DefaultNetworkKind.UNKNOWN,
            DefaultNetworkKind.fromTransports(hasActiveNetwork = true, transports = emptySet()),
        )
    }

    @Test
    fun `only cellular is flagged cellular-only`() {
        DefaultNetworkKind.entries.forEach { kind ->
            assertEquals("kind=$kind", kind == DefaultNetworkKind.CELLULAR, kind.isCellularOnly())
        }
    }

    @Test
    fun `only wifi ethernet and vpn are local-likely`() {
        // UNKNOWN is deliberately excluded: it proves nothing about LAN
        // reachability, so a network *return* must not dial on it.
        val local = setOf(
            DefaultNetworkKind.WIFI,
            DefaultNetworkKind.ETHERNET,
            DefaultNetworkKind.VPN,
        )
        DefaultNetworkKind.entries.forEach { kind ->
            assertEquals("kind=$kind", kind in local, kind.isLocalLikely())
        }
    }

    @Test
    fun `the none monitor reports unknown so historic local-first behaviour is preserved`() {
        assertEquals(DefaultNetworkKind.UNKNOWN, NetworkMonitor.None.currentKind())
    }
}
