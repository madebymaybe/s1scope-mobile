package com.s1scope.mobile.data.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class BundledRelayKeyTest {

    private val customPin = "cd".repeat(32)

    @Test
    fun `unset stored pin resolves to the bundled key`() {
        assertEquals(
            BundledRelayKey.PUBLIC_KEY_HEX to BundledRelayKey.EPOCH,
            BundledRelayKey.effective("", 0),
        )
    }

    @Test
    fun `older stored epoch is upgraded to the bundled key`() {
        // An app-update rotation (bundled epoch ahead of the stored one)
        // replaces even a valid previously stored pin.
        assertEquals(
            BundledRelayKey.PUBLIC_KEY_HEX to BundledRelayKey.EPOCH,
            BundledRelayKey.effective(customPin, BundledRelayKey.EPOCH - 1),
        )
    }

    @Test
    fun `valid manual override at the bundled epoch is kept`() {
        assertEquals(
            customPin to BundledRelayKey.EPOCH,
            BundledRelayKey.effective(customPin, BundledRelayKey.EPOCH),
        )
    }

    @Test
    fun `valid manual override ahead of the bundled epoch is kept`() {
        assertEquals(
            customPin to (BundledRelayKey.EPOCH + 5),
            BundledRelayKey.effective(customPin, BundledRelayKey.EPOCH + 5),
        )
    }

    @Test
    fun `invalid stored pin falls back to the bundled key`() {
        assertEquals(
            BundledRelayKey.PUBLIC_KEY_HEX to BundledRelayKey.EPOCH,
            BundledRelayKey.effective("not-hex", BundledRelayKey.EPOCH),
        )
    }

    @Test
    fun `bundled pin is 64 lowercase hex`() {
        assertEquals(64, BundledRelayKey.PUBLIC_KEY_HEX.length)
        assertEquals(
            32,
            Hex.decode(BundledRelayKey.PUBLIC_KEY_HEX)?.size,
        )
    }
}
