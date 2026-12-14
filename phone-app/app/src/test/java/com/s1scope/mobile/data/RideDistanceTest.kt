package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RideDistanceTest {

    @Test
    fun `a parked source-switch jump contributes no distance`() {
        val result = RideDistance.compute(
            listOf(
                DistanceInput(at = 0, speedKmh = 0.0, odometerKm = 1234.0),
                DistanceInput(at = 2_000, speedKmh = 0.0, odometerKm = 1234.9),
            ),
        )

        assertEquals(0.0, result.distanceKm, 0.0)
        assertEquals(0, result.acceptedSegments)
        assertEquals(1, result.rejectedJumps)
    }

    @Test
    fun `a jump that is plausible in time but happened while parked is still rejected`() {
        // 0.9 km in two minutes is 27 km/h, so time alone would not reject it;
        // the zero speed must.
        val result = RideDistance.compute(
            listOf(
                DistanceInput(at = 0, speedKmh = 0.0, odometerKm = 1234.0),
                DistanceInput(at = 120_000, speedKmh = 0.0, odometerKm = 1234.9),
            ),
        )

        assertEquals(0.0, result.distanceKm, 0.0)
        assertEquals(1, result.rejectedJumps)
    }

    @Test
    fun `real travel is accumulated segment by segment`() {
        val result = RideDistance.compute(
            listOf(
                DistanceInput(at = 0, speedKmh = 20.0, odometerKm = 10.00),
                DistanceInput(at = 10_000, speedKmh = 20.0, odometerKm = 10.05),
                DistanceInput(at = 20_000, speedKmh = 18.0, odometerKm = 10.11),
            ),
        )

        assertEquals(0.11, result.distanceKm, 1e-9)
        assertEquals(2, result.acceptedSegments)
        assertEquals(0, result.rejectedJumps)
    }

    @Test
    fun `an odometer reset is ignored, never subtracted`() {
        val result = RideDistance.compute(
            listOf(
                DistanceInput(at = 0, speedKmh = 20.0, odometerKm = 10.5),
                DistanceInput(at = 10_000, speedKmh = 20.0, odometerKm = 0.1),
                DistanceInput(at = 20_000, speedKmh = 20.0, odometerKm = 0.2),
            ),
        )

        assertEquals(0.1, result.distanceKm, 1e-9)
        assertEquals(1, result.acceptedSegments)
    }

    @Test
    fun `an implausible jump while moving is rejected`() {
        val result = RideDistance.compute(
            listOf(
                DistanceInput(at = 0, speedKmh = 30.0, odometerKm = 10.0),
                DistanceInput(at = 2_000, speedKmh = 30.0, odometerKm = 20.0),
            ),
        )

        assertEquals(0.0, result.distanceKm, 0.0)
        assertEquals(1, result.rejectedJumps)
    }

    @Test
    fun `a null odometer sample is a dropout, not a reset`() {
        val result = RideDistance.compute(
            listOf(
                DistanceInput(at = 0, speedKmh = 20.0, odometerKm = 10.0),
                DistanceInput(at = 10_000, speedKmh = 20.0, odometerKm = null),
                DistanceInput(at = 20_000, speedKmh = 20.0, odometerKm = 10.1),
            ),
        )

        assertEquals(0.1, result.distanceKm, 1e-9)
        assertEquals(1, result.odometerDropouts)
    }

    @Test
    fun `a caller-supplied motion signal can accept an odometer segment`() {
        val accumulator = RideDistance.Accumulator()
        accumulator.add(DistanceInput(at = 0, speedKmh = 0.0, odometerKm = 10.0))
        val counted = accumulator.add(
            DistanceInput(at = 10_000, speedKmh = 0.0, odometerKm = 10.05),
            moving = true,
        )

        assertTrue(counted)
        assertEquals(0.05, accumulator.result().distanceKm, 1e-9)
    }

    @Test
    fun `alternating odometer precision while parked contributes no distance`() {
        // The two CAN sources of one odometer, as seen in app-20261215.log.
        val inputs = (0 until 12).map { index ->
            DistanceInput(
                at = index * 2_000L,
                speedKmh = 0.0,
                odometerKm = if (index % 2 == 0) 15_646.944 else 15_646.0,
            )
        }

        val result = RideDistance.compute(inputs)

        assertEquals(0.0, result.distanceKm, 0.0)
        assertEquals(0, result.acceptedSegments)
        assertEquals(0, result.rejectedJumps)
    }

    @Test
    fun `alternating odometer precision does not hide real movement`() {
        // The precise source is the true odometer; the coarse one lags by a
        // constant while both advance 0.01 km per poll (18 km/h).
        val inputs = (0 until 20).map { index ->
            val fine = 15_646.944 + 0.01 * index
            val coarse = 15_646.0 + 0.01 * index
            DistanceInput(
                at = index * 2_000L,
                speedKmh = 20.0,
                odometerKm = if (index % 2 == 0) fine else coarse,
            )
        }

        val result = RideDistance.compute(inputs)

        // 0.02 km accepted every two polls, from the precise source only.
        assertEquals(0.18, result.distanceKm, 0.021)
        assertEquals(0, result.rejectedJumps)
    }
}
