package com.s1scope.mobile.data.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Known-answer vectors shared with the scooter implementation
 * (`BleAuthTest` in ola-ha-companion): secret = bytes 0x00..0x1F,
 * nonce = bytes 0x20..0x3F. These pin the phone side to the scooter side.
 */
class BleUnlockAuthTest {

    private val secret = ByteArray(32) { it.toByte() }
    private val nonce = ByteArray(32) { (0x20 + it).toByte() }

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    // --- known answers (identical to the scooter side) ---------------------

    @Test
    fun `unlock proof matches the scooter known-answer vector`() {
        assertEquals(
            "f71eaeb71328f047c87dc07b108a7c439e4bce809e49b1c785864e5f4d39dde1",
            hex(BleUnlockAuth.unlockProof(secret, nonce)),
        )
    }

    @Test
    fun `lock proof matches the scooter known-answer vector and differs from unlock`() {
        val lockProof = BleUnlockAuth.lockProof(secret, nonce)
        assertEquals(
            "b43726c1b573f89effbb69ec29963246ee50d3c9e1b52b6ab85bc15177e37082",
            hex(lockProof),
        )
        assertNotEquals(hex(BleUnlockAuth.unlockProof(secret, nonce)), hex(lockProof))
    }

    @Test
    fun `proximity token for counter 42 matches the scooter known-answer vector`() {
        assertEquals(
            "aa001407e9a36eb8ad5cb965",
            hex(BleUnlockAuth.proximityToken(secret, 42L)),
        )
    }

    @Test
    fun `proximity service data is BE counter followed by the 12-byte token`() {
        val data = BleUnlockAuth.proximityServiceData(secret, 42L)
        assertEquals(20, data.size)
        assertArrayEquals(BleUnlockAuth.counterBytes(42L), data.copyOfRange(0, 8))
        assertArrayEquals(
            BleUnlockAuth.proximityToken(secret, 42L),
            data.copyOfRange(8, 20),
        )
    }

    // --- counter endianness -------------------------------------------------

    @Test
    fun `counter is encoded big-endian`() {
        assertEquals(
            "000000000000002a",
            hex(BleUnlockAuth.counterBytes(42L)),
        )
        assertEquals(
            "0102030405060708",
            hex(BleUnlockAuth.counterBytes(0x0102030405060708L)),
        )
        assertEquals(
            "7f00000000000000",
            hex(BleUnlockAuth.counterBytes(0x7f00000000000000L)),
        )
    }

    @Test
    fun `different counters produce different tokens`() {
        val at42 = BleUnlockAuth.proximityToken(secret, 42L)
        assertNotEquals(hex(at42), hex(BleUnlockAuth.proximityToken(secret, 41L)))
        assertNotEquals(hex(at42), hex(BleUnlockAuth.proximityToken(secret, 43L)))
    }

    // --- tamper sensitivity ---------------------------------------------------

    @Test
    fun `proof changes when the secret is tampered with`() {
        val tampered = secret.copyOf().also { it[31] = (it[31] + 1).toByte() }
        assertNotEquals(
            hex(BleUnlockAuth.unlockProof(secret, nonce)),
            hex(BleUnlockAuth.unlockProof(tampered, nonce)),
        )
    }

    @Test
    fun `proof changes when the nonce is tampered with`() {
        val tampered = nonce.copyOf().also { it[0] = (it[0] + 1).toByte() }
        assertNotEquals(
            hex(BleUnlockAuth.unlockProof(secret, nonce)),
            hex(BleUnlockAuth.unlockProof(secret, tampered)),
        )
    }

    @Test
    fun `token changes when the secret is tampered with`() {
        val tampered = secret.copyOf().also { it[0] = ((it[0].toInt() xor 0x01).toByte()) }
        assertNotEquals(
            hex(BleUnlockAuth.proximityToken(secret, 42L)),
            hex(BleUnlockAuth.proximityToken(tampered, 42L)),
        )
    }

    // --- sizes ----------------------------------------------------------------

    @Test
    fun `proof and token have the protocol lengths`() {
        assertEquals(32, BleUnlockAuth.unlockProof(secret, nonce).size)
        assertEquals(12, BleUnlockAuth.proximityToken(secret, 1L).size)
    }

    @Test
    fun `wrong secret or nonce sizes are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            BleUnlockAuth.unlockProof(ByteArray(31), nonce)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BleUnlockAuth.unlockProof(secret, ByteArray(31))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BleUnlockAuth.proximityToken(ByteArray(16), 1L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BleUnlockAuth.proximityToken(secret, -1L)
        }
    }

    // --- secret hex parsing ---------------------------------------------------

    @Test
    fun `a valid 64-char hex secret parses, trimmed and case-insensitive`() {
        val lower = hex(secret)
        assertArrayEquals(secret, BleUnlockAuth.parseSecretHex(lower))
        assertArrayEquals(secret, BleUnlockAuth.parseSecretHex("  ${lower.uppercase()}  "))
        assertArrayEquals(secret, BleUnlockAuth.parseSecretHex(lower.uppercase()))
    }

    @Test
    fun `invalid secret hex returns null`() {
        val valid = hex(secret)
        val invalid = listOf(
            "",
            "   ",
            valid.dropLast(1),          // 63 chars
            valid + "0",                // 65 chars
            valid.dropLast(2),          // 31 bytes
            "g" + valid.drop(1),        // non-hex char
            valid.replaceFirst('a', 'z'),
            valid.substring(0, 32) + " " + valid.substring(33), // inner space, still 64 chars
            "0x" + valid.drop(2),       // 0x-prefixed is not accepted
        )
        for (raw in invalid) {
            assertNull("input '$raw' must be rejected", BleUnlockAuth.parseSecretHex(raw))
        }
    }

    @Test
    fun `format round-trips through parse and stays lowercase`() {
        val formatted = BleUnlockAuth.formatSecretHex(secret)
        assertEquals(hex(secret), formatted)
        assertEquals(formatted, formatted.lowercase())
        assertArrayEquals(secret, BleUnlockAuth.parseSecretHex(formatted))
        assertTrue(formatted.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun `formatting a wrong-sized secret is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            BleUnlockAuth.formatSecretHex(ByteArray(31))
        }
    }
}
