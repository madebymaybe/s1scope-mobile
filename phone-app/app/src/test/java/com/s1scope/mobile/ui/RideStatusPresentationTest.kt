package com.s1scope.mobile.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RideStatusPresentationTest {

    @Test
    fun `idle shows no ride card at all`() {
        // Stale counters from a finished ride must not resurrect the card:
        // rides driven while away arrive via scooter cache + sync instead.
        assertNull(
            rideStatusPresentation(
                rideActive = false,
                sampleCount = 0,
                distanceKm = 0.0,
            ),
        )
        assertNull(
            rideStatusPresentation(
                rideActive = false,
                sampleCount = 123,
                distanceKm = 4.56,
            ),
        )
    }

    @Test
    fun `active ride shows compact samples and distance`() {
        val presentation = rideStatusPresentation(
            rideActive = true,
            sampleCount = 42,
            distanceKm = 1.234,
        )
        assertEquals(
            RideStatusPresentation(
                title = "Recording ride",
                detail = "42 samples · 1.23 km",
                sampleCount = 42,
                distanceKm = 1.234,
            ),
            presentation,
        )
    }

    @Test
    fun `freshly started ride formats zero distance`() {
        val presentation = rideStatusPresentation(
            rideActive = true,
            sampleCount = 1,
            distanceKm = 0.0,
        )
        assertEquals("1 samples · 0.00 km", presentation?.detail)
    }
}
