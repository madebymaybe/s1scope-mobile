package com.s1scope.mobile.data

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateCrtKey
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Test

class AdbPubkeyTest {
    private val key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        .generateKeyPair().private as RSAPrivateCrtKey

    private fun pem(der: ByteArray) =
        ("-----BEGIN PRIVATE KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) +
            "\n-----END PRIVATE KEY-----\n").toByteArray()

    /** The modulus and exponent adbd will read back out of the line. */
    private fun decode(line: String): Pair<BigInteger, BigInteger> {
        val b = ByteBuffer.wrap(Base64.getDecoder().decode(line.substringBefore(' ')))
            .order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(64, b.int)
        b.int
        val n = ByteArray(256).also { b.get(it) }.reversedArray()
        b.position(b.position() + 256)
        return BigInteger(1, n) to BigInteger.valueOf(b.int.toLong())
    }

    @Test
    fun `a full PKCS 8 key gives its modulus and exponent`() {
        val line = AdbPubkey.line(pem(key.encoded), "s1scope-mobile")
        assertEquals(key.modulus to key.publicExponent, decode(line))
        assertEquals("s1scope-mobile", line.substringAfter(' '))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `an invalid key must be rejected`() {
        AdbPubkey.line("not a private key".toByteArray(), "s1scope-mobile")
    }
}
