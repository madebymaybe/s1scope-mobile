package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionSettingsRulesTest {

    @Test
    fun `default port matches the scooter service`() {
        assertEquals(8765, ConnectionSettingsRules.DEFAULT_PORT)
        assertEquals(8765, ConnectionSettings().port)
    }

    @Test
    fun `normalizeHost trims and strips scheme and path`() {
        assertEquals("192.168.1.42", ConnectionSettingsRules.normalizeHost(" 192.168.1.42 "))
        assertEquals("192.168.1.42", ConnectionSettingsRules.normalizeHost("http://192.168.1.42/"))
        assertEquals("scooter.local", ConnectionSettingsRules.normalizeHost("https://scooter.local/api"))
        assertEquals("", ConnectionSettingsRules.normalizeHost("   "))
    }

    @Test
    fun `parsePort accepts only a valid port range`() {
        assertEquals(8765, ConnectionSettingsRules.parsePort("8765"))
        assertEquals(80, ConnectionSettingsRules.parsePort(" 80 "))
        assertNull(ConnectionSettingsRules.parsePort("0"))
        assertNull(ConnectionSettingsRules.parsePort("65536"))
        assertNull(ConnectionSettingsRules.parsePort("-1"))
        assertNull(ConnectionSettingsRules.parsePort("abc"))
        assertNull(ConnectionSettingsRules.parsePort(""))
    }

    @Test
    fun `pairing code must be exactly six digits`() {
        assertTrue(ConnectionSettingsRules.isValidPairingCode("123456"))
        assertTrue(ConnectionSettingsRules.isValidPairingCode(" 123456 "))
        assertFalse(ConnectionSettingsRules.isValidPairingCode("12345"))
        assertFalse(ConnectionSettingsRules.isValidPairingCode("1234567"))
        assertFalse(ConnectionSettingsRules.isValidPairingCode("12345a"))
        assertFalse(ConnectionSettingsRules.isValidPairingCode(""))
    }

    @Test
    fun `validate accepts complete settings`() {
        assertEquals(
            ValidationResult.Valid,
            ConnectionSettingsRules.validate("192.168.1.42", "8765", "secret-key"),
        )
    }

    @Test
    fun `validate rejects a missing host`() {
        val result = ConnectionSettingsRules.validate("  ", "8765", "secret-key")
        assertTrue(result is ValidationResult.Invalid)
    }

    @Test
    fun `validate rejects host containing a port`() {
        val result = ConnectionSettingsRules.validate("192.168.1.42:8765", "8765", "secret-key")
        assertTrue(result is ValidationResult.Invalid)
        assertEquals(
            "Enter the host without a port; use the port field.",
            (result as ValidationResult.Invalid).message,
        )
    }

    @Test
    fun `validate rejects an invalid port`() {
        assertTrue(
            ConnectionSettingsRules.validate("192.168.1.42", "70000", "secret-key")
                is ValidationResult.Invalid
        )
    }

    @Test
    fun `validate rejects a blank api key`() {
        assertTrue(
            ConnectionSettingsRules.validate("192.168.1.42", "8765", "  ")
                is ValidationResult.Invalid
        )
    }

    @Test
    fun `validatePairing accepts a six digit code`() {
        assertEquals(
            ValidationResult.Valid,
            ConnectionSettingsRules.validatePairing("scooter.local", "8765", "123456"),
        )
    }

    @Test
    fun `validatePairing rejects a short code`() {
        assertTrue(
            ConnectionSettingsRules.validatePairing("scooter.local", "8765", "12345")
                is ValidationResult.Invalid
        )
    }

    @Test
    fun `normalizeApiKey trims whitespace`() {
        assertEquals("secret-key", ConnectionSettingsRules.normalizeApiKey("  secret-key  "))
        assertEquals("", ConnectionSettingsRules.normalizeApiKey("   "))
    }
}
