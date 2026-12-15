package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests of the ride summary and efficiency computation. */
class RideSummaryStatsTest {

    private fun sample(
        at: Long,
        speed: Double? = null,
        battery: Double? = null,
        odo: Double? = null,
    ) = RideSample(
        recordedAt = at,
        speedKmh = speed,
        batteryPercent = battery,
        packVoltage = null,
        motorCurrent = null,
        odometerKm = odo,
        charging = null,
        vehicleState = null,
        faultCount = 0,
    )

    /**
     * Ten samples, one per minute: 18 km/h, 0.3 km per poll (2.7 km total),
     * battery 90% down to 81%, one 20 km/h peak.
     */
    private fun normalRide(): List<RideSample> = (0..9).map { index ->
        sample(
            at = index * 60_000L,
            speed = if (index == 4) 20.0 else 18.0,
            battery = 90.0 - index,
            odo = 10.0 + 0.3 * index,
        )
    }

    @Test
    fun `normal ride summarises duration, distance, speeds and battery`() {
        val stats = RideSummaryStats.compute(normalRide())

        assertEquals(540_000L, stats.durationMs)
        assertEquals(2.7, stats.distanceKm, 1e-9)
        assertEquals(18.0, stats.averageSpeedKmh!!, 1e-9)
        assertEquals(20.0, stats.maxSpeedKmh!!, 1e-9)
        assertEquals(90.0, stats.batteryStartPercent!!, 0.0)
        assertEquals(81.0, stats.batteryEndPercent!!, 0.0)
        assertEquals(9.0, stats.batteryDeltaPercent!!, 0.0)
        assertEquals(10, stats.sampleCount)
    }

    @Test
    fun `percent per km is consumed battery over accumulated distance`() {
        val stats = RideSummaryStats.compute(normalRide())

        // 9% over 2.7 km.
        assertEquals(9.0 / 2.7, stats.percentPerKm!!, 1e-9)
    }

    @Test
    fun `zero distance yields no average speed and no efficiency`() {
        val parked = (0..4).map { index ->
            sample(at = index * 60_000L, speed = 0.0, battery = 90.0 - index, odo = 10.0)
        }

        val stats = RideSummaryStats.compute(parked)

        assertEquals(0.0, stats.distanceKm, 0.0)
        assertNull(stats.averageSpeedKmh)
        assertNull(stats.percentPerKm)
        assertNull(stats.whPerKm)
        assertEquals(5, stats.sampleCount)
    }

    @Test
    fun `missing battery values leave battery and efficiency empty`() {
        val stats = RideSummaryStats.compute(
            (0..3).map { index ->
                sample(at = index * 60_000L, speed = 18.0, battery = null, odo = 10.0 + 0.3 * index)
            },
        )

        assertTrue(stats.distanceKm > 0.0)
        assertNull(stats.batteryStartPercent)
        assertNull(stats.batteryEndPercent)
        assertNull(stats.batteryDeltaPercent)
        assertNull(stats.percentPerKm)
        assertNull(stats.whPerKm)
    }

    @Test
    fun `a single sample is a zero-length ride, never NaN`() {
        val stats = RideSummaryStats.compute(listOf(sample(1_000, speed = 12.0, battery = 80.0, odo = 5.0)))

        assertEquals(0L, stats.durationMs)
        assertEquals(0.0, stats.distanceKm, 0.0)
        assertNull(stats.averageSpeedKmh)
        assertEquals(12.0, stats.maxSpeedKmh!!, 0.0)
        assertEquals(80.0, stats.batteryStartPercent!!, 0.0)
        assertEquals(80.0, stats.batteryEndPercent!!, 0.0)
        assertEquals(0.0, stats.batteryDeltaPercent!!, 0.0)
        assertNull(stats.percentPerKm)
        assertNull(stats.whPerKm)
        assertEquals(1, stats.sampleCount)
    }

    @Test
    fun `an empty ride has only defaults`() {
        val stats = RideSummaryStats.compute(emptyList())

        assertEquals(RideSummaryStats(), stats)
    }

    @Test
    fun `a charge during the ride is a negative delta and no consumption efficiency`() {
        val stats = RideSummaryStats.compute(
            listOf(
                sample(0, speed = 10.0, battery = 70.0, odo = 10.0),
                sample(60_000, speed = 10.0, battery = 80.0, odo = 10.2),
            ),
        )

        assertEquals(-10.0, stats.batteryDeltaPercent!!, 0.0)
        assertNull(stats.percentPerKm)
        assertNull(stats.whPerKm)
    }

    @Test
    fun `an unchanged battery reading is not a zero-cost efficiency`() {
        val stats = RideSummaryStats.compute(
            listOf(
                sample(0, speed = 10.0, battery = 80.0, odo = 10.0),
                sample(60_000, speed = 10.0, battery = 80.0, odo = 10.2),
            ),
        )

        assertEquals(0.0, stats.batteryDeltaPercent!!, 0.0)
        assertNull(stats.percentPerKm)
    }

    @Test
    fun `out of range and non-finite battery values are ignored`() {
        val stats = RideSummaryStats.compute(
            listOf(
                sample(0, speed = 10.0, battery = 150.0, odo = 10.0),
                sample(60_000, speed = 10.0, battery = 80.0, odo = 10.2),
                sample(120_000, speed = 10.0, battery = Double.NaN, odo = 10.4),
                sample(180_000, speed = 10.0, battery = 70.0, odo = 10.6),
                sample(240_000, speed = 10.0, battery = -5.0, odo = 10.8),
            ),
        )

        assertEquals(80.0, stats.batteryStartPercent!!, 0.0)
        assertEquals(70.0, stats.batteryEndPercent!!, 0.0)
        assertEquals(10.0, stats.batteryDeltaPercent!!, 0.0)
        assertTrue(stats.percentPerKm!!.isFinite())
    }

    @Test
    fun `wh per km needs a configured capacity while percent per km does not`() {
        val unconfigured = RideSummaryStats.compute(normalRide())
        assertNull(unconfigured.packCapacityWh)
        assertNull(unconfigured.whPerKm)
        assertNotNull(unconfigured.percentPerKm)

        val configured = RideSummaryStats.compute(normalRide(), packCapacityWh = 1_000.0)
        assertEquals(1_000.0, configured.packCapacityWh!!, 0.0)
        // 9% of 1000 Wh over 2.7 km.
        assertEquals(90.0 / 2.7, configured.whPerKm!!, 1e-9)
    }

    @Test
    fun `an invalid capacity is treated as unset`() {
        for (capacity in listOf(0.0, -500.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            val stats = RideSummaryStats.compute(normalRide(), packCapacityWh = capacity)

            assertNull("capacity $capacity", stats.packCapacityWh)
            assertNull("capacity $capacity", stats.whPerKm)
        }
    }
}
