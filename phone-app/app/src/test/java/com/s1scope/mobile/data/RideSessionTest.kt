package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RideSessionTest {

    private fun session(idleTimeoutMs: Long = 120_000) =
        RideSession(RideRecorder(RideRecorderConfig(idleTimeoutMs = idleTimeoutMs)))

    private fun startRide(session: RideSession, id: Long, at: Long = 0) {
        val actions = session.onSample(RideInput(at, speedKmh = 6.0, odometerKm = 10.0))
        assertTrue(actions.single() is RideSessionAction.Start)
        session.onRideStarted(id)
    }

    @Test
    fun `start creates a ride and later samples append to its row`() {
        val session = session()
        startRide(session, id = 42, at = 1_000)
        assertEquals(42L, session.rideId)
        assertTrue(session.isRecording)

        val actions = session.onSample(RideInput(3_000, 7.0, 10.02))

        assertEquals(listOf(RideSessionAction.Append(42, 3_000)), actions)
    }

    @Test
    fun `append is dropped while no ride row is known`() {
        val session = session()
        session.onSample(RideInput(0, 6.0, 10.0)) // Start, but the DB id is not set
        val actions = session.onSample(RideInput(2_000, 6.0, 10.02))

        assertTrue(actions.isEmpty())
    }

    @Test
    fun `a ride ends on the idle timeout even without the UI`() {
        val session = session(idleTimeoutMs = 10_000)
        startRide(session, id = 1, at = 0)
        session.onSample(RideInput(2_000, 0.0, 10.0))

        val end = session.onTick(12_000)

        assertEquals(RideSessionAction.End(1, 12_000, "idle 12s"), end)
        assertNull(session.rideId)
        assertFalse(session.isRecording)
    }

    @Test
    fun `disconnecting ends the open ride`() {
        val session = session()
        startRide(session, id = 7)

        val end = session.onDisconnected(5_000)

        assertEquals(RideSessionAction.End(7, 5_000, "disconnected"), end)
        assertNull(session.rideId)
    }

    @Test
    fun `an explicit stop keeps the reason`() {
        val session = session()
        startRide(session, id = 7)

        val end = session.onStop(6_000, "stopped")

        assertEquals(RideSessionAction.End(7, 6_000, "stopped"), end)
    }

    @Test
    fun `a ride left open past the idle window is closed as interrupted`() {
        val session = session(idleTimeoutMs = 120_000)
        val open = OpenRide(
            id = 3,
            host = "192.168.1.42",
            startedAt = 10_000,
            lastActivityAt = 70_000,
            lastSpeedKmh = 0.0,
            lastOdometerKm = 5.0,
        )

        val decision = session.recoveryFor(open, now = 500_000)

        assertEquals(RideRecovery.Close(3, 190_000, "interrupted"), decision)
    }

    @Test
    fun `a recent open ride is adopted and keeps its row id`() {
        val session = session(idleTimeoutMs = 120_000)
        val open = OpenRide(
            id = 3,
            host = "192.168.1.42",
            startedAt = 10_000,
            lastActivityAt = 190_000,
            lastSpeedKmh = 0.0,
            lastOdometerKm = 5.0,
        )

        val decision = session.recoveryFor(open, now = 200_000)
        assertTrue(decision is RideRecovery.Resume)
        assertTrue(session.resume(open))

        assertEquals(3L, session.rideId)
        val actions = session.onSample(RideInput(202_000, 6.0, 5.02))
        assertEquals(listOf(RideSessionAction.Append(3, 202_000)), actions)
    }

    @Test
    fun `an adopted ride still ends when the idle window expires`() {
        val session = session(idleTimeoutMs = 120_000)
        val open = OpenRide(
            id = 9,
            host = "h",
            startedAt = 0,
            lastActivityAt = 100_000,
            lastSpeedKmh = 0.0,
            lastOdometerKm = 5.0,
        )
        session.resume(open)

        val end = session.onTick(220_000)

        assertEquals(RideSessionAction.End(9, 220_000, "idle 120s"), end)
    }

    @Test
    fun `resume refuses to replace an active ride`() {
        val session = session()
        startRide(session, id = 1)
        val open = OpenRide(2, "h", 0, 1_000, 0.0, 5.0)

        assertFalse(session.resume(open))
        assertEquals(1L, session.rideId)
    }

    @Test
    fun `a parked session never opens a ride`() {
        val session = session()
        var at = 0L
        repeat(20) {
            assertTrue(session.onSample(RideInput(at, 0.0, 1234.0)).isEmpty())
            at += 2_000
        }

        assertNull(session.rideId)
        assertNull(session.onTick(at))
    }
}
