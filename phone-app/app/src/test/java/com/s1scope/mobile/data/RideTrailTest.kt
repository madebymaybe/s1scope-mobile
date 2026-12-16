package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests of coordinate validation, trail extraction and recorder mapping. */
class RideTrailTest {

    private fun rideSample(
        at: Long,
        latitude: Double? = null,
        longitude: Double? = null,
    ) = RideSample(
        recordedAt = at,
        speedKmh = null,
        batteryPercent = null,
        packVoltage = null,
        motorCurrent = null,
        odometerKm = null,
        charging = null,
        vehicleState = null,
        faultCount = 0,
        latitudeDeg = latitude,
        longitudeDeg = longitude,
    )

    private fun point(latitude: Double, longitude: Double) = TrailPoint(latitude, longitude)

    // ---- validation --------------------------------------------------------

    @Test
    fun `a valid pair is a point and sanitises to itself`() {
        assertEquals(point(16.991393, 73.308865), RideTrail.validPoint(16.991393, 73.308865))
        assertEquals(16.991393 to 73.308865, RideTrail.sanitizedPair(16.991393, 73.308865))
        // Range boundaries are real coordinates.
        assertEquals(point(90.0, 180.0), RideTrail.validPoint(90.0, 180.0))
        assertEquals(point(-90.0, -180.0), RideTrail.validPoint(-90.0, -180.0))
        // A single zero axis with a real other axis is a real position.
        assertEquals(point(0.0, 73.308865), RideTrail.validPoint(0.0, 73.308865))
        assertEquals(point(16.991393, 0.0), RideTrail.validPoint(16.991393, 0.0))
    }

    @Test
    fun `missing, partial, out-of-range, non-finite and zero pairs are no fix`() {
        val invalid = listOf(
            null to null,
            16.991393 to null,
            null to 73.308865,
            91.0 to 73.308865,
            -90.000001 to 73.308865,
            16.991393 to 180.5,
            16.991393 to -181.0,
            Double.NaN to 73.308865,
            16.991393 to Double.NaN,
            Double.POSITIVE_INFINITY to 73.308865,
            16.991393 to Double.NEGATIVE_INFINITY,
            0.0 to 0.0,
            -0.0 to -0.0,
        )
        for ((latitude, longitude) in invalid) {
            assertNull("lat=$latitude lon=$longitude", RideTrail.validPoint(latitude, longitude))
            // Sanitising never keeps half a pair.
            assertEquals("lat=$latitude lon=$longitude", null to null, RideTrail.sanitizedPair(latitude, longitude))
        }
    }

    // ---- extraction --------------------------------------------------------

    @Test
    fun `an empty or fix-less ride has an empty trail`() {
        assertTrue(RideTrail.fromRideSamples(emptyList()).isEmpty())
        assertTrue(
            RideTrail.fromRideSamples(
                listOf(
                    rideSample(1_000),
                    rideSample(2_000, latitude = 0.0, longitude = 0.0),
                    rideSample(3_000, latitude = 200.0, longitude = 73.0),
                ),
            ).isEmpty(),
        )
        assertTrue(RideTrail.extractCoordinates(emptyList()).isEmpty())
    }

    @Test
    fun `a single valid point is a single-point trail`() {
        val trail = RideTrail.fromRideSamples(
            listOf(
                rideSample(1_000),
                rideSample(2_000, latitude = 16.991393, longitude = 73.308865),
                rideSample(3_000),
            ),
        )
        assertEquals(listOf(point(16.991393, 73.308865)), trail)
    }

    @Test
    fun `order is preserved, invalid points dropped and consecutive duplicates collapsed`() {
        val trail = RideTrail.fromRideSamples(
            listOf(
                rideSample(0, latitude = 10.0, longitude = 20.0),
                rideSample(1, latitude = 10.0, longitude = 20.0), // consecutive duplicate
                rideSample(2), // no fix
                rideSample(3, latitude = 91.0, longitude = 20.0), // invalid
                rideSample(4, latitude = 11.0, longitude = 21.0),
                rideSample(5, latitude = 11.0, longitude = 21.0), // consecutive duplicate
                rideSample(6, latitude = 10.0, longitude = 20.0), // back at the start: kept
            ),
        )
        assertEquals(
            listOf(point(10.0, 20.0), point(11.0, 21.0), point(10.0, 20.0)),
            trail,
        )
    }

    @Test
    fun `a GPS jump is drawn as reported - no smoothing or jump filtering`() {
        // Documents the deliberate absence of filtering: an implausible
        // excursion between two real points stays in the trail as-is.
        val trail = RideTrail.extractCoordinates(
            listOf(10.0 to 20.0, 80.0 to 170.0, 10.001 to 20.001),
        )
        assertEquals(
            listOf(point(10.0, 20.0), point(80.0, 170.0), point(10.001, 20.001)),
            trail,
        )
    }

    // ---- recorder mapping ----------------------------------------------------

    @Test
    fun `a poll with a valid fix carries its coordinates onto the recorder input`() {
        val input = RideInput.fromState(
            at = 5_000,
            state = ScooterState(
                speedKmh = 21.5,
                odometerKm = 1234.5,
                latitude = 16.991393,
                longitude = 73.308865,
            ),
        )
        assertEquals(5_000L, input.at)
        assertEquals(21.5, input.speedKmh!!, 0.0)
        assertEquals(1234.5, input.odometerKm!!, 0.0)
        assertEquals(16.991393, input.latitudeDeg!!, 0.0)
        assertEquals(73.308865, input.longitudeDeg!!, 0.0)
    }

    @Test
    fun `a poll without a usable fix carries no coordinates`() {
        val states = listOf(
            ScooterState(),
            ScooterState(latitude = 16.991393),
            ScooterState(longitude = 73.308865),
            ScooterState(latitude = 91.0, longitude = 73.308865),
            ScooterState(latitude = Double.NaN, longitude = 73.308865),
            ScooterState(latitude = 0.0, longitude = 0.0),
        )
        for (state in states) {
            val input = RideInput.fromState(at = 1_000, state = state)
            assertNull("state=$state", input.latitudeDeg)
            assertNull("state=$state", input.longitudeDeg)
        }
    }

    @Test
    fun `coordinates do not start or keep alive a ride on their own`() {
        // Motion is still decided by speed/odometer only: a parked scooter
        // whose reported position changes must not become a ride.
        val recorder = RideRecorder()
        val parked = RideInput.fromState(
            at = 0,
            state = ScooterState(speedKmh = 0.0, odometerKm = 10.0, latitude = 11.0, longitude = 21.0),
        )
        assertTrue(recorder.onSample(parked).isEmpty())
        assertFalse(recorder.isActive)

        // And a moving sample starts exactly as it did before coordinates
        // were carried, fix or no fix.
        val moving = RideInput.fromState(
            at = 2_000,
            state = ScooterState(speedKmh = 6.0, odometerKm = 10.0, latitude = 11.001, longitude = 21.0),
        )
        assertTrue(recorder.onSample(moving).first() is RideAction.Start)
        val appended = RideInput.fromState(
            at = 4_000,
            state = ScooterState(speedKmh = 7.0, odometerKm = 10.02),
        )
        assertTrue(recorder.onSample(appended).first() is RideAction.Append)
    }

    // ---- bounds --------------------------------------------------------------

    @Test
    fun `bounds span every point and expand around the centre with clamping`() {
        assertNull(RideTrail.bounds(emptyList()))

        val bounds = RideTrail.bounds(
            listOf(point(10.0, 20.0), point(12.0, 24.0), point(11.0, 19.0)),
        )!!
        assertEquals(TrailBounds(10.0, 12.0, 19.0, 24.0), bounds)
        assertEquals(11.0, bounds.centerLatitude, 0.0)
        assertEquals(21.5, bounds.centerLongitude, 0.0)

        // 2 degrees of latitude grown by 1.25 around 11 -> 9.75..12.25.
        val expanded = bounds.expanded(scale = 1.25, minSpanDegrees = 0.01)
        assertEquals(9.75, expanded.minLatitude, 1e-9)
        assertEquals(12.25, expanded.maxLatitude, 1e-9)
        assertEquals(18.375, expanded.minLongitude, 1e-9)
        assertEquals(24.625, expanded.maxLongitude, 1e-9)

        // A degenerate trail still gets the minimum span, clamped to range.
        val single = RideTrail.bounds(listOf(point(90.0, 180.0)))!!.expanded()
        assertEquals(90.0, single.maxLatitude, 0.0)
        assertEquals(180.0, single.maxLongitude, 0.0)
        assertTrue(single.minLatitude < 90.0)
        assertTrue(single.minLongitude < 180.0)
        assertTrue(single.minLatitude >= -90.0)
        assertTrue(single.minLongitude >= -180.0)
    }
}
