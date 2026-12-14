package com.s1scope.mobile.data.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class BackoffTest {

    @Test
    fun `full jitter stays under the exponential ceiling`() {
        val half = Backoff(baseMillis = 1_000, capMillis = 30_000) { 0.5 }
        assertEquals(500, half.delayMillis(0))
        assertEquals(1_000, half.delayMillis(1))
        assertEquals(4_000, half.delayMillis(3))
        assertEquals(15_000, half.delayMillis(10))
        assertEquals("capped", 15_000, half.delayMillis(1_000))
    }

    @Test
    fun `random extremes are clamped`() {
        assertEquals(0, Backoff(1_000, 8_000) { -1.0 }.delayMillis(2))
        assertEquals(4_000, Backoff(1_000, 8_000) { 10.0 }.delayMillis(2))
        assertEquals(8_000, Backoff(1_000, 8_000) { 10.0 }.delayMillis(3))
    }

    @Test
    fun `client applies the reconnect floor`() {
        val floored = RelaySyncClient(
            store = InMemorySyncStore(),
            config = { RelaySyncConfig() },
            backoff = Backoff(1_000, 30_000) { 0.0 },
        )
        assertEquals(1_000, floored.retryDelayMillis(0))
        assertEquals(1_000, floored.retryDelayMillis(3))

        val grown = RelaySyncClient(
            store = InMemorySyncStore(),
            config = { RelaySyncConfig() },
            backoff = Backoff(1_000, 30_000) { 1.0 },
        )
        assertEquals(8_000, grown.retryDelayMillis(3))
    }
}
