package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RideRecorderTest {

    private fun actions(recorder: RideRecorder, at: Long, speed: Double?, odo: Double?) =
        recorder.onSample(RideInput(at, speed, odo))

    @Test
    fun `a parked connection never becomes a ride`() {
        val recorder = RideRecorder()
        var at = 0L
        repeat(20) {
            assertTrue(actions(recorder, at, speed = 0.0, odo = 1234.0).isEmpty())
            at += 2_000
        }

        assertFalse(recorder.isActive)
        assertEquals(0, recorder.stats().sampleCount)
    }

    @Test
    fun `a ride starts on the first moving sample`() {
        val recorder = RideRecorder()
        val result = actions(recorder, at = 1_000, speed = 6.0, odo = 10.0)

        assertEquals(1, result.size)
        assertTrue(result.first() is RideAction.Start)
        assertTrue(recorder.isActive)
        assertEquals(1, recorder.stats().sampleCount)
    }

    @Test
    fun `samples are appended while the ride is active`() {
        val recorder = RideRecorder()
        actions(recorder, 0, 6.0, 10.0)
        val result = actions(recorder, 2_000, 7.0, 10.02)

        assertEquals(1, result.size)
        assertTrue(result.first() is RideAction.Append)
        assertEquals(2, recorder.stats().sampleCount)
    }

    @Test
    fun `a ride ends after the idle timeout without motion`() {
        val recorder = RideRecorder(RideRecorderConfig(idleTimeoutMs = 10_000))
        actions(recorder, 0, 6.0, 10.0)
        // Parked samples keep arriving: they must not keep the ride alive.
        actions(recorder, 2_000, 0.0, 10.0)
        actions(recorder, 8_000, 0.0, 10.0)
        val end = recorder.onTick(10_000)

        assertTrue(end != null)
        assertEquals("idle 10s", end!!.reason)
        assertFalse(recorder.isActive)
    }

    @Test
    fun `an idle end is emitted from a polled sample too`() {
        val recorder = RideRecorder(RideRecorderConfig(idleTimeoutMs = 5_000))
        actions(recorder, 0, 6.0, 10.0)
        actions(recorder, 2_000, 0.0, 10.0)
        val result = actions(recorder, 6_000, 0.0, 10.0)

        assertTrue(result.last() is RideAction.End)
        assertEquals("idle 6s", (result.last() as RideAction.End).reason)
    }

    @Test
    fun `disconnecting ends an open ride`() {
        val recorder = RideRecorder()
        actions(recorder, 0, 6.0, 10.0)
        val end = recorder.onDisconnected(5_000)

        assertEquals("disconnected", end!!.reason)
        assertFalse(recorder.isActive)
    }

    @Test
    fun `two consecutive plausible odometer increases start a ride without speed`() {
        val recorder = RideRecorder(
            RideRecorderConfig(startOdometerKm = 0.02, odometerToleranceKm = 0.001),
        )
        assertTrue(actions(recorder, 0, speed = 0.0, odo = 10.00).isEmpty())
        assertTrue(actions(recorder, 10_000, speed = 0.0, odo = 10.03).isEmpty())
        val result = actions(recorder, 20_000, speed = 0.0, odo = 10.06)

        assertEquals(1, result.size)
        assertTrue(result.first() is RideAction.Start)
    }

    @Test
    fun `one isolated odometer jump while parked does not start a ride`() {
        val recorder = RideRecorder()
        assertTrue(actions(recorder, 0, 0.0, 10.0).isEmpty())
        assertTrue(actions(recorder, 2_000, 0.0, 10.9).isEmpty())
        assertTrue(actions(recorder, 4_000, 0.0, 10.9).isEmpty())

        assertFalse(recorder.isActive)
    }

    @Test
    fun `stats keep the parked source-switch jump out of the distance`() {
        val recorder = RideRecorder(RideRecorderConfig(idleTimeoutMs = 60_000))
        actions(recorder, 0, 6.0, 10.0)
        actions(recorder, 2_000, 0.0, 10.9)
        recorder.onDisconnected(4_000)

        val stats = recorder.stats()
        assertEquals(0.0, stats.distanceKm, 0.0)
        assertEquals(1, stats.rejectedOdometerJumps)
        assertEquals(0, stats.acceptedOdometerSegments)
    }

    @Test
    fun `alternating odometer precision neither starts a parked ride nor adds distance`() {
        val recorder = RideRecorder(RideRecorderConfig(idleTimeoutMs = 60_000))
        var at = 0L
        repeat(10) { index ->
            assertTrue(
                actions(recorder, at, 0.0, if (index % 2 == 0) 15_646.944 else 15_646.0)
                    .isEmpty(),
            )
            at += 2_000
        }
        assertFalse(recorder.isActive)

        // A moving ride that then parks: the alternating readings are one
        // odometer, so they add no distance.
        actions(recorder, at, 6.0, 15_646.944)
        at += 2_000
        repeat(10) { index ->
            actions(recorder, at, 0.0, if (index % 2 == 0) 15_646.0 else 15_646.944)
            at += 2_000
        }
        recorder.onDisconnected(at)

        assertEquals(0.0, recorder.stats().distanceKm, 0.0)
    }

    @Test
    fun `alternating odometer precision keeps real distance in a moving ride`() {
        val recorder = RideRecorder(RideRecorderConfig(idleTimeoutMs = 60_000))
        actions(recorder, 0, 6.0, 15_646.944)
        var at = 2_000L
        repeat(20) { index ->
            val fine = 15_646.944 + 0.01 * (index + 1)
            val coarse = 15_646.0 + 0.01 * (index + 1)
            actions(recorder, at, 20.0, if (index % 2 == 0) coarse else fine)
            at += 2_000
        }
        recorder.onDisconnected(at)

        val stats = recorder.stats()
        assertTrue("distance was ${stats.distanceKm}", stats.distanceKm >= 0.15)
        assertTrue("distance was ${stats.distanceKm}", stats.distanceKm <= 0.25)
    }
}
