package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingQrTest {

    @Test
    fun `parses the node pairing payload`() {
        val parsed = PairingQr.parse(
            "ola-scooter://pair?v=1&host=192.168.29.93&port=8765&code=123456"
        )
        assertEquals(PairingQrData("192.168.29.93", 8765, "123456"), parsed)
    }

    @Test
    fun `rejects another app scheme, version, host or code`() {
        assertNull(PairingQr.parse("https://example.com/pair?host=1.2.3.4&port=8765&code=123456"))
        assertNull(PairingQr.parse("ola-scooter://pair?v=2&host=1.2.3.4&port=8765&code=123456"))
        assertNull(PairingQr.parse("ola-scooter://pair?v=1&port=8765&code=123456"))
        assertNull(PairingQr.parse("ola-scooter://pair?v=1&host=1.2.3.4&port=99999&code=123456"))
        assertNull(PairingQr.parse("ola-scooter://pair?v=1&host=1.2.3.4&port=8765&code=12345"))
        assertNull(PairingQr.parse("ola-scooter://pair?v=1&host=bad host&port=8765&code=123456"))
        assertNull(PairingQr.parse("not a uri"))
    }
}
