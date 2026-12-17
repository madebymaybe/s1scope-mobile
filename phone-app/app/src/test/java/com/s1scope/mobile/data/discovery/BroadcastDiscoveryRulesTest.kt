package com.s1scope.mobile.data.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BroadcastDiscoveryRulesTest {

    private fun reply(text: String) = text.toByteArray(Charsets.US_ASCII)

    private fun parse(text: String, host: String = "192.168.29.93"): DiscoveredScooter? {
        val bytes = reply(text)
        return BroadcastDiscoveryRules.parseReply(bytes, 0, bytes.size, host)
    }

    @Test
    fun parsesAWellFormedReply() {
        val found = parse("S1SCOPE_SCOOTER_V1 8765")
        assertEquals("192.168.29.93", found?.host)
        assertEquals(8765, found?.port)
        assertEquals(BroadcastDiscoveryRules.SERVICE_NAME, found?.serviceName)
        // Marked generic so an mDNS-named entry for the same address wins.
        assertEquals(true, found?.viaBroadcast)
    }

    @Test
    fun toleratesWhitespace() {
        assertEquals(8765, parse("  S1SCOPE_SCOOTER_V1   8765  \r\n")?.port)
    }

    @Test
    fun rejectsForeignOrMalformedReplies() {
        assertNull(parse("hello"))
        assertNull(parse("S1SCOPE_SCOOTER_V1")) // no port
        assertNull(parse("S1SCOPE_SCOOTER_V1 notaport"))
        assertNull(parse("S1SCOPE_SCOOTER_V1 0"))
        assertNull(parse("S1SCOPE_SCOOTER_V1 70000"))
        assertNull(
            BroadcastDiscoveryRules.parseReply(ByteArray(0), 0, 0, "1.2.3.4")
        )
    }

    @Test
    fun honoursOffsetAndLength() {
        val text = "xxS1SCOPE_SCOOTER_V1 8765yy"
        val bytes = text.toByteArray(Charsets.US_ASCII)
        val found = BroadcastDiscoveryRules.parseReply(bytes, 2, bytes.size - 4, "10.0.0.5")
        assertEquals(8765, found?.port)
        assertEquals("10.0.0.5", found?.host)
    }

    @Test
    fun broadcastTargetsAreDeduplicatedAndIncludeTheLimitedBroadcast() {
        assertEquals(
            listOf("192.168.29.255", "255.255.255.255"),
            BroadcastDiscoveryRules.broadcastAddresses(
                listOf("192.168.29.255", " 192.168.29.255 ", "")
            )
        )
    }
}
