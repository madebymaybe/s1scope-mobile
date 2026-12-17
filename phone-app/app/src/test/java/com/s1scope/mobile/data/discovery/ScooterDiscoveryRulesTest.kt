package com.s1scope.mobile.data.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScooterDiscoveryRulesTest {

    @Test
    fun `host normalisation trims the mDNS trailing dot and rejects junk`() {
        assertEquals("scooter.local", ScooterDiscoveryRules.normalizeHost(" scooter.local. "))
        assertEquals("192.168.1.42", ScooterDiscoveryRules.normalizeHost("192.168.1.42"))
        assertNull(ScooterDiscoveryRules.normalizeHost(null))
        assertNull(ScooterDiscoveryRules.normalizeHost("   "))
        assertNull(ScooterDiscoveryRules.normalizeHost("."))
        assertNull("the host field rejects spaces", ScooterDiscoveryRules.normalizeHost("my scooter"))
    }

    @Test
    fun `only complete adverts become entries`() {
        assertEquals(
            DiscoveredScooter("S1-abc", "192.168.1.42", 8765),
            ScooterDiscoveryRules.toDiscovered("S1-abc", "192.168.1.42", 8765),
        )
        assertNull(ScooterDiscoveryRules.toDiscovered("S1-abc", null, 8765))
        assertNull(ScooterDiscoveryRules.toDiscovered("S1-abc", "  ", 8765))
        assertNull(ScooterDiscoveryRules.toDiscovered("  ", "192.168.1.42", 8765))
        assertNull(ScooterDiscoveryRules.toDiscovered("S1-abc", "192.168.1.42", 0))
        assertNull(ScooterDiscoveryRules.toDiscovered("S1-abc", "192.168.1.42", 65536))
    }

    @Test
    fun `upsert replaces the same service and keeps the list sorted`() {
        val first = DiscoveredScooter("b-scooter", "192.168.1.20", 8765)
        val second = DiscoveredScooter("a-scooter", "192.168.1.10", 8765)
        val list = ScooterDiscoveryRules.upsert(
            ScooterDiscoveryRules.upsert(emptyList(), first),
            second,
        )
        assertEquals(listOf("a-scooter", "b-scooter"), list.map { it.serviceName })

        // A re-advert with a new address must replace, not duplicate.
        val moved = first.copy(host = "192.168.1.21", port = 9000)
        val updated = ScooterDiscoveryRules.upsert(list, moved)
        assertEquals(2, updated.size)
        assertEquals(moved, updated.first { it.serviceName == "b-scooter" })
    }

    @Test
    fun `the same scooter found by mDNS and broadcast is listed once`() {
        val named = DiscoveredScooter("OlaHA Telemetry Service", "192.168.29.93", 8765)
        val generic = DiscoveredScooter(
            "S1 Scope", "192.168.29.93", 8765, viaBroadcast = true,
        )
        // Broadcast arrived first: the named mDNS entry replaces it.
        val broadcastFirst = ScooterDiscoveryRules.upsert(emptyList(), generic)
        assertEquals(listOf(named), ScooterDiscoveryRules.upsert(broadcastFirst, named))
        // mDNS arrived first: the generic broadcast entry is ignored.
        assertEquals(listOf(named), ScooterDiscoveryRules.upsert(listOf(named), generic))
    }

    @Test
    fun `remove drops a lost service and leaves the rest`() {
        val list = listOf(
            DiscoveredScooter("a", "192.168.1.10", 8765),
            DiscoveredScooter("b", "192.168.1.20", 8765),
        )
        assertEquals(listOf("b"), ScooterDiscoveryRules.remove(list, "a").map { it.serviceName })
        assertEquals(list, ScooterDiscoveryRules.remove(list, "missing"))
    }
}
