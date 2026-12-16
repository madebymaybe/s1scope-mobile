package com.s1scope.mobile.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RideServiceLifecycleTest {

    // --- rideServiceDecision ---------------------------------------------

    @Test
    fun `active ride without a service starts promotion`() {
        assertEquals(
            RideServiceDecision.START,
            rideServiceDecision(recording = true, serviceRunning = false),
        )
    }

    @Test
    fun `active ride with a running service keeps it`() {
        assertEquals(
            RideServiceDecision.KEEP,
            rideServiceDecision(recording = true, serviceRunning = true),
        )
    }

    @Test
    fun `idle with a running service stops it - no waiting-for-motion service`() {
        assertEquals(
            RideServiceDecision.STOP,
            rideServiceDecision(recording = false, serviceRunning = true),
        )
    }

    @Test
    fun `idle without a service does nothing`() {
        assertEquals(
            RideServiceDecision.NONE,
            rideServiceDecision(recording = false, serviceRunning = false),
        )
    }

    // --- shouldKeepPolling -------------------------------------------------

    @Test
    fun `polling runs while foreground and while recording`() {
        assertTrue(
            shouldKeepPolling(connected = true, recording = false, appForeground = true),
        )
        assertTrue(
            shouldKeepPolling(connected = true, recording = true, appForeground = true),
        )
        assertTrue(
            shouldKeepPolling(connected = true, recording = true, appForeground = false),
        )
    }

    @Test
    fun `polling pauses when backgrounded and idle`() {
        // The scooter cache + local/relay sync carry rides driven meanwhile;
        // polling resumes on the next foreground.
        assertFalse(
            shouldKeepPolling(connected = true, recording = false, appForeground = false),
        )
    }

    @Test
    fun `polling flag tracks start pause and disconnect, independently of connected`() {
        // Never connected: no poll loop.
        var state = RideSessionState()
        assertFalse(state.polling)

        // startSession: connected and polling.
        state = state.copy(connected = true, polling = true)
        assertTrue(state.polling)

        // Backgrounded idle: the controller pauses the job (polling=false)
        // but the session stays connected/configured — the distinction the
        // network-return resume relies on.
        assertFalse(
            shouldKeepPolling(
                connected = state.connected,
                recording = false,
                appForeground = false,
            ),
        )
        state = state.copy(polling = false)
        assertTrue(state.connected)
        assertFalse(state.polling)

        // Foregrounded again: polling resumes for the same connected session.
        assertTrue(
            shouldKeepPolling(
                connected = state.connected,
                recording = false,
                appForeground = true,
            ),
        )
        state = state.copy(polling = true)
        assertTrue(state.polling)

        // Disconnect: both flags clear, so nothing can resurrect the loop.
        state = state.copy(connected = false, polling = false)
        assertFalse(state.connected)
        assertFalse(state.polling)
    }

    @Test
    fun `explicit disconnect suppresses polling in every state`() {
        // disconnect() clears `connected`, and that alone must be enough:
        // no foreground/recording combination may resurrect the poll loop.
        for (recording in listOf(false, true)) {
            for (foreground in listOf(false, true)) {
                assertFalse(
                    "recording=$recording foreground=$foreground",
                    shouldKeepPolling(
                        connected = false,
                        recording = recording,
                        appForeground = foreground,
                    ),
                )
            }
        }
    }

    // --- rideNotificationPresentation --------------------------------------

    @Test
    fun `active ride notification carries speed distance samples and both actions`() {
        val presentation = rideNotificationPresentation(
            recording = true,
            speedKmh = 31.6,
            distanceKm = 2.5,
            sampleCount = 77,
            host = "192.168.1.42",
            port = 8765,
        )
        assertEquals(
            RideNotificationPresentation(
                title = "Recording ride",
                text = "32 km/h · 2.50 km · 77 samples",
                subText = "192.168.1.42:8765",
                showStopRideAction = true,
                showDisconnectAction = true,
            ),
            presentation,
        )
    }

    @Test
    fun `idle yields no notification presentation whatever the counters say`() {
        // Connected-but-idle used to render "Waiting for motion"; now there
        // is no presentation, so the service stops instead of showing one.
        assertNull(
            rideNotificationPresentation(
                recording = false,
                speedKmh = 0.0,
                distanceKm = 9.99,
                sampleCount = 500,
                host = "192.168.1.42",
                port = 8765,
            ),
        )
        assertNull(
            rideNotificationPresentation(
                recording = false,
                speedKmh = null,
                distanceKm = 0.0,
                sampleCount = 0,
                host = "",
                port = 0,
            ),
        )
    }

    @Test
    fun `recording without a known speed or endpoint still presents`() {
        val presentation = rideNotificationPresentation(
            recording = true,
            speedKmh = null,
            distanceKm = 0.0,
            sampleCount = 3,
            host = "",
            port = 0,
        )
        assertEquals("– km/h · 0.00 km · 3 samples", presentation?.text)
        assertNull(presentation?.subText)
        assertTrue(presentation?.showStopRideAction == true)
        assertTrue(presentation?.showDisconnectAction == true)
    }
}
