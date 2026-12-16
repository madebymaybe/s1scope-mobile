package com.s1scope.mobile.ui

import com.s1scope.mobile.data.BatteryHealthEstimate
import com.s1scope.mobile.data.BatteryHealthQuality
import com.s1scope.mobile.data.BatteryHealthSessionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests of the estimated-battery-health card's selection rules. */
class BatteryHealthPresentationTest {

    private fun estimate(
        endedAtMs: Long,
        type: BatteryHealthSessionType = BatteryHealthSessionType.CHARGE,
        quality: BatteryHealthQuality = BatteryHealthQuality.USABLE,
        capacityWh: Double? = 900.0,
        capacityAh: Double = 18.0,
        deltaSoc: Double = 50.0,
        firstSequence: Long = endedAtMs,
    ) = BatteryHealthEstimate(
        scooterIdHex = "aabb",
        sessionType = type,
        quality = quality,
        startedAtMs = endedAtMs - 3_600_000L,
        endedAtMs = endedAtMs,
        firstSequence = firstSequence,
        lastSequence = firstSequence + 10,
        deltaSocPercent = deltaSoc,
        throughputAh = capacityAh / 2,
        throughputWh = capacityWh?.let { it / 2 },
        estimatedCapacityAh = capacityAh,
        estimatedCapacityWh = capacityWh,
        averageTemperatureC = 28.0,
        sampleCount = 40,
        coverageRatio = 0.95,
    )

    // --- latest selection ---------------------------------------------------

    @Test
    fun `the newest GOOD charge wins over newer weaker sessions`() {
        val goodCharge = estimate(
            endedAtMs = 1_000L,
            quality = BatteryHealthQuality.GOOD,
        )
        val newerGoodDischarge = estimate(
            endedAtMs = 2_000L,
            type = BatteryHealthSessionType.DISCHARGE,
            quality = BatteryHealthQuality.GOOD,
            deltaSoc = -50.0,
        )
        val newestUsableDischarge = estimate(
            endedAtMs = 3_000L,
            type = BatteryHealthSessionType.DISCHARGE,
            deltaSoc = -50.0,
        )

        assertEquals(
            goodCharge,
            selectLatestBatteryHealthEstimate(
                listOf(newestUsableDischarge, newerGoodDischarge, goodCharge),
            ),
        )
    }

    @Test
    fun `without a GOOD charge the newest GOOD discharge wins`() {
        val older = estimate(
            endedAtMs = 1_000L,
            type = BatteryHealthSessionType.DISCHARGE,
            quality = BatteryHealthQuality.GOOD,
            deltaSoc = -45.0,
        )
        val newer = estimate(
            endedAtMs = 2_000L,
            type = BatteryHealthSessionType.DISCHARGE,
            quality = BatteryHealthQuality.GOOD,
            deltaSoc = -45.0,
        )
        val usableCharge = estimate(endedAtMs = 3_000L)

        assertEquals(
            newer,
            selectLatestBatteryHealthEstimate(listOf(older, newer, usableCharge)),
        )
    }

    @Test
    fun `a USABLE charge beats a USABLE discharge, and the newest wins its tier`() {
        val usableCharge = estimate(endedAtMs = 1_000L)
        val usableDischarge = estimate(
            endedAtMs = 9_000L,
            type = BatteryHealthSessionType.DISCHARGE,
            deltaSoc = -30.0,
        )
        assertEquals(
            usableCharge,
            selectLatestBatteryHealthEstimate(listOf(usableDischarge, usableCharge)),
        )

        val newerCharge = estimate(endedAtMs = 5_000L)
        assertEquals(
            newerCharge,
            selectLatestBatteryHealthEstimate(listOf(usableCharge, newerCharge)),
        )
    }

    @Test
    fun `no estimates means no latest`() {
        assertNull(selectLatestBatteryHealthEstimate(emptyList()))
    }

    // --- SOH against the nominal pack ---------------------------------------

    @Test
    fun `SOH is the estimated capacity over the configured nominal`() {
        val estimate = estimate(endedAtMs = 1_000L, capacityWh = 900.0)
        assertEquals(90.0, batteryHealthSohPercent(estimate, 1_000.0)!!, 1e-9)
        assertEquals(75.0, batteryHealthSohPercent(estimate, 1_200.0)!!, 1e-9)
    }

    @Test
    fun `without a nominal capacity, or without a Wh estimate, there is no SOH`() {
        val estimate = estimate(endedAtMs = 1_000L, capacityWh = 900.0)
        assertNull(batteryHealthSohPercent(estimate, null))
        assertNull("zero nominal", batteryHealthSohPercent(estimate, 0.0))
        assertNull("negative nominal", batteryHealthSohPercent(estimate, -5.0))
        assertNull("non-finite nominal", batteryHealthSohPercent(estimate, Double.NaN))
        assertNull(
            "Ah-only estimate",
            batteryHealthSohPercent(
                estimate(endedAtMs = 1_000L, capacityWh = null),
                1_000.0,
            ),
        )
        assertNull("no estimate", batteryHealthSohPercent(null, 1_000.0))
    }

    // --- whole-card presentation --------------------------------------------

    @Test
    fun `presentation features the selected estimate with its SOH and recent rows`() {
        val featured = estimate(
            endedAtMs = 1_000L,
            quality = BatteryHealthQuality.GOOD,
            capacityWh = 900.0,
        )
        val others = listOf(
            estimate(endedAtMs = 4_000L, firstSequence = 41L),
            estimate(endedAtMs = 3_000L, firstSequence = 31L),
            estimate(endedAtMs = 2_000L, firstSequence = 21L),
        )

        val presentation = estimatedBatteryHealth(others + featured, 1_000.0)

        assertEquals(featured, presentation.latest)
        assertEquals(90.0, presentation.sohPercent!!, 1e-9)
        assertEquals(1_000.0, presentation.nominalPackCapacityWh!!, 0.0)
        // Recent rows are the other estimates, newest first, featured excluded.
        assertEquals(
            listOf(4_000L, 3_000L, 2_000L),
            presentation.recent.map { it.endedAtMs },
        )
    }

    @Test
    fun `presentation without a nominal capacity shows capacity only`() {
        val presentation = estimatedBatteryHealth(
            listOf(estimate(endedAtMs = 1_000L, capacityWh = 900.0)),
            nominalPackCapacityWh = null,
        )
        assertEquals(900.0, presentation.latest!!.estimatedCapacityWh!!, 0.0)
        assertNull(presentation.sohPercent)
        assertNull(presentation.nominalPackCapacityWh)
        assertTrue(presentation.recent.isEmpty())
    }

    @Test
    fun `empty presentation has no latest and no SOH`() {
        val presentation = estimatedBatteryHealth(emptyList(), 1_000.0)
        assertNull(presentation.latest)
        assertNull(presentation.sohPercent)
        assertTrue(presentation.recent.isEmpty())
    }
}
