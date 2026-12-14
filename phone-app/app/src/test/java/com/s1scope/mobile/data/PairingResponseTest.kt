package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingResponseTest {

    @Test
    fun `extracts the api key`() {
        assertEquals(
            "abc-123",
            PairingResponse.apiKey("""{"api_key":"abc-123"}"""),
        )
    }

    @Test
    fun `trims the api key`() {
        assertEquals(
            "abc-123",
            PairingResponse.apiKey("""{"api_key":"  abc-123  "}"""),
        )
    }

    @Test
    fun `returns null when the key is missing`() {
        assertNull(PairingResponse.apiKey("""{"detail":"invalid pairing code"}"""))
    }

    @Test
    fun `returns null for a blank key`() {
        assertNull(PairingResponse.apiKey("""{"api_key":"   "}"""))
    }

    @Test
    fun `returns null for invalid json`() {
        assertNull(PairingResponse.apiKey("not json"))
    }
}
