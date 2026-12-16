package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Flicker evidence (2026-12-16): raw health alternated
 * `battery_health_percent=100 -> ok` and `=0 -> not reported` on consecutive
 * polls. The resolver must hold the last valid value against that sentinel
 * flicker for a bounded window, then fall back; disagreeing valid sources
 * must still resolve to unknown immediately.
 */
class BatteryHealthHysteresisTest {

    private var now = 0L
    private val resolver = BatteryHealthResolver(clock = { now })

    private fun health(vararg candidates: Pair<String, Any?>) =
        resolver.resolve(candidates.toList())

    @Test
    fun `valid then sentinel flicker holds the last valid value`() {
        val ok = health("battery_health_percent" to 100)
        assertEquals(100.0, ok.percent!!, 0.0)
        assertFalse(ok.held)

        // The exact field pattern: 100, 0, 100, 0, … on consecutive polls.
        now += 2_000L
        val flicker = health("battery_health_percent" to 0)
        assertEquals(100.0, flicker.percent!!, 0.0)
        assertTrue(flicker.held)
        assertNull(flicker.directPercent)
        assertEquals(listOf("battery_health_percent=0"), flicker.rawValues)

        now += 2_000L
        val okAgain = health("battery_health_percent" to 100)
        assertEquals(100.0, okAgain.percent!!, 0.0)
        assertFalse(okAgain.held)
    }

    @Test
    fun `absent readings are held the same way`() {
        health("battery_health_percent" to 97.5)
        now += 2_000L

        val absent = health("battery_health_percent" to null)
        assertEquals(97.5, absent.percent!!, 0.0)
        assertTrue(absent.held)
    }

    @Test
    fun `sustained invalid beyond the hold window falls back to not reported`() {
        health("battery_health_percent" to 91.0)

        // Just inside the window: still held.
        now = BatteryHealthResolver.DEFAULT_HOLD_DURATION_MS
        val atBoundary = health("battery_health_percent" to 0)
        assertEquals(91.0, atBoundary.percent!!, 0.0)
        assertTrue(atBoundary.held)

        // One millisecond past it: not reported, with the direct reason kept.
        now = BatteryHealthResolver.DEFAULT_HOLD_DURATION_MS + 1L
        val expired = health("battery_health_percent" to 0)
        assertNull(expired.percent)
        assertFalse(expired.held)
        assertEquals("invalid", expired.reason)
    }

    @Test
    fun `a new valid reading refreshes the hold window`() {
        health("battery_health_percent" to 90.0)
        now = 50_000L
        // Valid again just before expiry resets the clock…
        val refreshed = health("battery_health_percent" to 89.0)
        assertEquals(89.0, refreshed.percent!!, 0.0)

        // …so 50s later the (new) value is still held, 100s after the first.
        now = 100_000L
        val held = health("battery_health_percent" to 0)
        assertEquals(89.0, held.percent!!, 0.0)
        assertTrue(held.held)
    }

    @Test
    fun `disagreeing valid sources resolve to unknown immediately and clear the hold`() {
        health("battery_health_percent" to 91.0)
        now += 2_000L

        val disagree = health(
            "battery_health_percent" to 60.0,
            "soc_last_values.BMS_Health" to 90.0,
        )
        assertNull(disagree.percent)
        assertEquals("sources disagree", disagree.reason)
        assertFalse(disagree.held)

        // The pre-disagreement value must not be resurrected by a later
        // invalid poll.
        now += 2_000L
        val after = health("battery_health_percent" to 0)
        assertNull(after.percent)
        assertFalse(after.held)
    }

    @Test
    fun `invalid before any valid reading stays not reported`() {
        val reading = health("battery_health_percent" to 0)
        assertNull(reading.percent)
        assertFalse(reading.held)
        assertEquals("invalid", reading.reason)
    }

    @Test
    fun `reset forgets the held value`() {
        health("battery_health_percent" to 88.0)
        resolver.reset()
        now += 1_000L

        val afterReset = health("battery_health_percent" to 0)
        assertNull(afterReset.percent)
    }

    @Test
    fun `stateless resolution is unchanged`() {
        // The one-poll resolver keeps its historic reasons/values; hysteresis
        // lives only in BatteryHealthResolver.
        assertEquals(
            "invalid",
            BatteryHealth.resolve(listOf("battery_health_percent" to 0)).reason,
        )
        assertEquals(
            97.5,
            BatteryHealth.resolve(listOf("battery_health_percent" to 97.5)).percent!!,
            0.0,
        )
    }
}
