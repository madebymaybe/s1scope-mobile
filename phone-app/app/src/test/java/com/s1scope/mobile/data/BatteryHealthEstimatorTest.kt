package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * Pure JVM tests of [BatteryHealthEstimator] over synthetic timed streams.
 * A plausible base date is used because implausible wall clocks are excluded
 * by design (see the estimator doc); "now" is pinned a month after the base.
 */
class BatteryHealthEstimatorTest {

    private val base = Instant.parse("2026-12-14T10:00:00Z").toEpochMilli()
    private val config = BatteryHealthEstimatorConfig(
        nowMs = base + 30L * 24 * 3_600_000,
    )

    private fun sessionSamples(
        count: Int,
        stepMs: Long = 30_000L,
        socFrom: Double,
        socTo: Double,
        startSequence: Long = 1L,
        startOffsetMs: Long = 0L,
        batteryCurrent: (Int) -> Double? = { null },
        chargingCurrent: (Int) -> Double? = { null },
        packVoltage: (Int) -> Double? = { 54.0 },
        chargingVoltage: (Int) -> Double? = { null },
        packTemperature: (Int) -> Double? = { null },
    ): List<BatteryHealthSampleInput> = (0 until count).map { index ->
        BatteryHealthSampleInput(
            sequence = startSequence + index,
            recordedAtMs = base + startOffsetMs + index * stepMs,
            batteryPercent = if (count == 1) {
                socFrom
            } else {
                socFrom + (socTo - socFrom) * index / (count - 1)
            },
            packVoltage = packVoltage(index),
            chargingVoltageV = chargingVoltage(index),
            batteryCurrentA = batteryCurrent(index),
            chargingCurrentA = chargingCurrent(index),
            packTemperatureC = packTemperature(index),
        )
    }

    private fun estimate(samples: List<BatteryHealthSampleInput>) =
        BatteryHealthEstimator.estimate("aabb", samples, config)

    // --- trapezoid maths ---------------------------------------------------

    @Test
    fun `constant charge integrates Ah and Wh by trapezoid and divides by delta SoC`() {
        // 61 samples × 30 s = 30 min at 5 A charger current, 58 V charger
        // voltage: 2.5 Ah and 145 Wh counted; SoC 20 → 80 (+60 %).
        val samples = sessionSamples(
            count = 61,
            socFrom = 20.0,
            socTo = 80.0,
            chargingCurrent = { 5.0 },
            batteryCurrent = { 4.8 },
            chargingVoltage = { 58.0 },
            packTemperature = { 28.0 },
        )

        val estimates = estimate(samples)

        assertEquals(1, estimates.size)
        val estimate = estimates.single()
        assertEquals(BatteryHealthSessionType.CHARGE, estimate.sessionType)
        assertEquals(BatteryHealthQuality.GOOD, estimate.quality)
        assertEquals(60.0, estimate.deltaSocPercent, 1e-9)
        assertEquals(2.5, estimate.throughputAh, 1e-9) // 5 A × 0.5 h
        assertEquals(145.0, estimate.throughputWh!!, 1e-9) // 2.5 Ah × 58 V
        assertEquals(2.5 / 0.6, estimate.estimatedCapacityAh, 1e-9)
        assertEquals(145.0 / 0.6, estimate.estimatedCapacityWh!!, 1e-9)
        assertEquals(28.0, estimate.averageTemperatureC!!, 1e-9)
        assertEquals(61, estimate.sampleCount)
        assertEquals(1.0, estimate.coverageRatio, 1e-9)
    }

    @Test
    fun `a linear current ramp integrates to its mean by trapezoid`() {
        // 21 samples × 60 s = 20 min; current ramps 2 A → 6 A (mean 4 A), so
        // Ah = 4 × 1/3 h. Pack voltage only (no charger voltage): the Wh
        // integral uses it. SoC 10 → 50 (+40 %).
        val samples = sessionSamples(
            count = 21,
            stepMs = 60_000L,
            socFrom = 10.0,
            socTo = 50.0,
            chargingCurrent = { index -> 2.0 + 4.0 * index / 20.0 },
            packVoltage = { 50.0 },
        )

        val estimate = estimate(samples).single()

        assertEquals(4.0 / 3.0, estimate.throughputAh, 1e-9)
        assertEquals(200.0 / 3.0, estimate.throughputWh!!, 1e-9)
        assertEquals(10.0 / 3.0, estimate.estimatedCapacityAh, 1e-9)
        assertEquals(500.0 / 3.0, estimate.estimatedCapacityWh!!, 1e-9)
    }

    @Test
    fun `charge falls back to positive battery current when charger current is absent`() {
        // Battery current +4 A (positive = charging), no charger fields:
        // 30 min × 4 A = 2 Ah at 50 V pack = 100 Wh; SoC +40 %.
        val samples = sessionSamples(
            count = 61,
            socFrom = 30.0,
            socTo = 70.0,
            batteryCurrent = { 4.0 },
            packVoltage = { 50.0 },
        )

        val estimate = estimate(samples).single()

        assertEquals(BatteryHealthSessionType.CHARGE, estimate.sessionType)
        assertEquals(2.0, estimate.throughputAh, 1e-9)
        assertEquals(100.0, estimate.throughputWh!!, 1e-9)
        assertEquals(5.0, estimate.estimatedCapacityAh, 1e-9)
        assertEquals(250.0, estimate.estimatedCapacityWh!!, 1e-9)
    }

    @Test
    fun `discharge integrates negative battery current as a positive magnitude`() {
        // 41 × 30 s = 20 min at −10 A (negative = discharging), 52 V pack:
        // 10/3 Ah and 520/3 Wh counted out; SoC 80 → 40 (−40 %).
        val samples = sessionSamples(
            count = 41,
            socFrom = 80.0,
            socTo = 40.0,
            batteryCurrent = { -10.0 },
            packVoltage = { 52.0 },
        )

        val estimate = estimate(samples).single()

        assertEquals(BatteryHealthSessionType.DISCHARGE, estimate.sessionType)
        assertEquals(-40.0, estimate.deltaSocPercent, 1e-9)
        assertEquals(10.0 / 3.0, estimate.throughputAh, 1e-9)
        assertEquals(520.0 / 3.0, estimate.throughputWh!!, 1e-9)
        assertEquals(25.0 / 3.0, estimate.estimatedCapacityAh, 1e-9)
        assertEquals(1300.0 / 3.0, estimate.estimatedCapacityWh!!, 1e-9)
    }

    @Test
    fun `without any voltage the Ah estimate stands but Wh is not reported`() {
        val samples = sessionSamples(
            count = 61,
            socFrom = 20.0,
            socTo = 80.0,
            chargingCurrent = { 5.0 },
            packVoltage = { null },
        )

        val estimate = estimate(samples).single()

        assertEquals(2.5 / 0.6, estimate.estimatedCapacityAh, 1e-9)
        assertNull(estimate.throughputWh)
        assertNull(estimate.estimatedCapacityWh)
    }

    // --- forward-fill ------------------------------------------------------

    @Test
    fun `delta records without current or voltage inherit the filled values`() {
        // Only every 10th record carries charger current/voltage, pack
        // voltage and temperature; the rest are delta records with SoC only.
        // Forward-fill must reconstruct exactly the constant-charge maths.
        val carried: (Int) -> Double? = { index -> if (index % 10 == 0) 5.0 else null }
        val samples = sessionSamples(
            count = 61,
            socFrom = 20.0,
            socTo = 80.0,
            chargingCurrent = carried,
            chargingVoltage = { if (it % 10 == 0) 58.0 else null },
            packVoltage = { if (it % 10 == 0) 54.0 else null },
            packTemperature = { if (it % 10 == 0) 28.0 else null },
        )

        val estimate = estimate(samples).single()

        assertEquals(2.5, estimate.throughputAh, 1e-9)
        assertEquals(145.0, estimate.throughputWh!!, 1e-9)
        assertEquals(28.0, estimate.averageTemperatureC!!, 1e-9)
        assertEquals(61, estimate.sampleCount)
    }

    // --- segmentation ------------------------------------------------------

    @Test
    fun `a sample gap over 60 seconds splits one run into two sessions`() {
        val first = sessionSamples(
            count = 31, socFrom = 20.0, socTo = 50.0,
            chargingCurrent = { 5.0 }, chargingVoltage = { 58.0 },
        )
        // Second run starts 120 s after the first run's last sample.
        val second = sessionSamples(
            count = 31, socFrom = 50.0, socTo = 80.0,
            startSequence = 32L, startOffsetMs = 30 * 30_000L + 120_000L,
            chargingCurrent = { 5.0 }, chargingVoltage = { 58.0 },
        )

        val estimates = estimate(first + second)

        assertEquals(2, estimates.size)
        assertEquals(30.0, estimates[0].deltaSocPercent, 1e-9)
        assertEquals(30.0, estimates[1].deltaSocPercent, 1e-9)
        assertTrue(estimates[0].endedAtMs < estimates[1].startedAtMs)
        // 5 A × 15 min = 1.25 Ah over ΔSoC 30 % in each half.
        assertEquals(1.25 / 0.3, estimates[0].estimatedCapacityAh, 1e-9)
        assertEquals(1.25 / 0.3, estimates[1].estimatedCapacityAh, 1e-9)
    }

    @Test
    fun `a brief idle dip stays inside the session and lowers the counted charge`() {
        // Two consecutive 0 A samples (indices 30–31) inside a 5 A charge:
        // below the sustained threshold, so the run continues and the
        // trapezoid honestly counts the dip.
        val samples = sessionSamples(
            count = 61,
            socFrom = 20.0,
            socTo = 80.0,
            chargingCurrent = { index -> if (index in 30..31) 0.0 else 5.0 },
            chargingVoltage = { 58.0 },
        )

        val estimate = estimate(samples).single()

        // Constant-charge 2.5 Ah minus the dip's trapezoid loss:
        // pairs lose (2.5 + 5 + 2.5) A × 30 s.
        val expectedAh = 2.5 - 10.0 / 120.0
        assertEquals(expectedAh, estimate.throughputAh, 1e-9)
        assertEquals(expectedAh / 0.6, estimate.estimatedCapacityAh, 1e-9)
    }

    @Test
    fun `sustained discharge current ends the charge and starts its own session`() {
        val charge = sessionSamples(
            count = 31, socFrom = 20.0, socTo = 50.0,
            chargingCurrent = { 5.0 }, chargingVoltage = { 58.0 },
        )
        val discharge = sessionSamples(
            count = 31, socFrom = 50.0, socTo = 20.0,
            startSequence = 32L, startOffsetMs = 31 * 30_000L,
            batteryCurrent = { -10.0 }, packVoltage = { 52.0 },
        )

        val estimates = estimate(charge + discharge)

        assertEquals(2, estimates.size)
        assertEquals(BatteryHealthSessionType.CHARGE, estimates[0].sessionType)
        assertEquals(BatteryHealthSessionType.DISCHARGE, estimates[1].sessionType)
        assertEquals(1.25 / 0.3, estimates[0].estimatedCapacityAh, 1e-9)
        assertEquals(2.5 / 0.3, estimates[1].estimatedCapacityAh, 1e-9)
        // The discharge session starts at its first held sample (sequence 32),
        // not after the sustained-mismatch threshold discarded it.
        assertEquals(32L, estimates[1].firstSequence)
    }

    // --- sign handling -----------------------------------------------------

    @Test
    fun `current against the SoC direction is rejected, not estimated`() {
        // Positive battery current classifies as charging (fallback), but
        // the SoC fell the whole way: sensor disagreement, no estimate.
        val fallingOnChargeCurrent = sessionSamples(
            count = 61, socFrom = 80.0, socTo = 40.0,
            chargingCurrent = { 5.0 },
        )
        assertTrue(estimate(fallingOnChargeCurrent).isEmpty())

        val fallingOnPositiveBatteryCurrent = sessionSamples(
            count = 61, socFrom = 80.0, socTo = 40.0,
            batteryCurrent = { 5.0 },
        )
        assertTrue(estimate(fallingOnPositiveBatteryCurrent).isEmpty())
    }

    // --- quality gates -----------------------------------------------------

    @Test
    fun `a swing under 20 percent is rejected`() {
        val samples = sessionSamples(
            count = 61, socFrom = 20.0, socTo = 30.0,
            chargingCurrent = { 5.0 },
        )
        assertTrue(estimate(samples).isEmpty())
    }

    @Test
    fun `a session under ten minutes is rejected`() {
        // 11 samples × 30 s = 5 min, even with a +50 % swing.
        val samples = sessionSamples(
            count = 11, socFrom = 20.0, socTo = 70.0,
            chargingCurrent = { 5.0 },
        )
        assertTrue(estimate(samples).isEmpty())
    }

    @Test
    fun `a session with too few samples is rejected`() {
        // Duration gate relaxed so only the sample-count gate can reject:
        // 5 samples at 60 s spacing with a +40 % swing.
        val relaxed = config.copy(minDurationMs = 0L)
        val samples = sessionSamples(
            count = 5, stepMs = 60_000L, socFrom = 20.0, socTo = 60.0,
            chargingCurrent = { 5.0 },
        )
        assertTrue(
            BatteryHealthEstimator.estimate("aabb", samples, relaxed).isEmpty(),
        )
    }

    @Test
    fun `poor integrated coverage is rejected`() {
        // Every 5th sample flips to −5 A for one sample: the dip is brief
        // enough to stay in the session, but its endpoints have no usable
        // charge current, so those trapezoid pairs are skipped and coverage
        // falls well under 80 %.
        val samples = sessionSamples(
            count = 41,
            socFrom = 20.0,
            socTo = 80.0,
            batteryCurrent = { index -> if (index % 5 == 4) -5.0 else 5.0 },
        )
        assertTrue(estimate(samples).isEmpty())
    }

    @Test
    fun `a passing but smaller swing is USABLE, not GOOD`() {
        // ΔSoC +30 % in 15 min: passes the minimum gates, misses GOOD's 40 %.
        val samples = sessionSamples(
            count = 31, socFrom = 20.0, socTo = 50.0,
            chargingCurrent = { 5.0 },
        )
        val estimate = estimate(samples).single()
        assertEquals(BatteryHealthQuality.USABLE, estimate.quality)
    }

    @Test
    fun `an idle stream produces no estimates`() {
        val samples = sessionSamples(
            count = 61, socFrom = 20.0, socTo = 80.0,
            batteryCurrent = { 0.0 },
            chargingCurrent = { 0.0 },
        )
        assertTrue(estimate(samples).isEmpty())
    }

    // --- determinism / input hygiene ----------------------------------------

    @Test
    fun `the same stream always yields the same estimates`() {
        val samples = sessionSamples(
            count = 61, socFrom = 20.0, socTo = 80.0,
            chargingCurrent = { 5.0 }, chargingVoltage = { 58.0 },
        )
        val first = estimate(samples)
        assertEquals(first, estimate(samples))
        // Input order is the caller's convenience, not the result's input:
        // a reversed stream sorts back to the same sessions.
        assertEquals(first, estimate(samples.reversed()))
    }

    @Test
    fun `records with an implausible wall clock never take part`() {
        val samples = sessionSamples(
            count = 61, socFrom = 20.0, socTo = 80.0,
            chargingCurrent = { 5.0 }, chargingVoltage = { 58.0 },
        )
        val bogus = BatteryHealthSampleInput(
            sequence = 0L,
            recordedAtMs = 1_000L, // 1970: scooter clock never set
            batteryPercent = 0.0,
            chargingCurrentA = 100.0,
        )

        assertEquals(estimate(samples), estimate(listOf(bogus) + samples))
    }
}
