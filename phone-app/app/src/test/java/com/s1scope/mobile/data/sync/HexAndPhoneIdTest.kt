package com.s1scope.mobile.data.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class HexAndPhoneIdTest {

    @Test
    fun `hex round trips and rejects bad input`() {
        val bytes = byteArrayOf(0x00, 0x7f, 0x80.toByte(), 0xff.toByte(), 0x0a)
        val hex = Hex.encode(bytes)
        assertEquals("007f80ff0a", hex)
        assertArrayEquals(bytes, Hex.decode(hex))
        assertNull(Hex.decode("abc"))
        assertNull(Hex.decode("zz"))
    }

    @Test
    fun `phone id is 16 random bytes and stable when parsed back`() {
        val first = PhoneId.newRandomHex()
        val second = PhoneId.newRandomHex()
        assertEquals(PhoneId.LENGTH, PhoneId.fromHex(first)!!.size)
        assertEquals(first, Hex.encode(PhoneId.fromHex(first)!!))
        // Two draws from SecureRandom must not collide in practice.
        assertNotNull(second)
        org.junit.Assert.assertNotEquals(first, second)
        assertNull(PhoneId.fromHex("00"))
    }
}
