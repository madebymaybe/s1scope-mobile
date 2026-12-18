package com.s1scope.mobile.data

import com.s1scope.mobile.data.sync.SyncedSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChargeSessionAnalyzerTest {

    private fun chargingSample(
        atMs: Long,
        sequence: Long = atMs,
        voltageV: Double = 100.0,
        currentA: Double = 10.0,
        batteryPercent: Double? = null,
        temperatureC: Double? = null,
    ) = SyncedSample(
        sequence = sequence,
        recordedAt = atMs,
        speedKmh = 0.0,
        batteryPercent = batteryPercent,
        batteryCurrentA = currentA,
        chargingCurrentA = currentA,
        chargingVoltageV = voltageV,
        packTemperatureC = temperatureC,
    )

    private fun idleSample(atMs: Long, sequence: Long = atMs) = SyncedSample(
        sequence = sequence,
        recordedAt = atMs,
        speedKmh = 0.0,
        batteryCurrentA = 0.0,
    )

    @Test
    fun noSamplesMeansNoSessions() {
        assertTrue(ChargeSessionAnalyzer.analyze(emptyList()).isEmpty())
    }

    @Test
    fun aRunShorterThanAMinuteIsNotASession() {
        val samples = (0 until 3).map { chargingSample(it * 10_000L) }
        assertTrue(ChargeSessionAnalyzer.analyze(samples).isEmpty())
    }

    @Test
    fun integratesChargerEnergyOverTheSession() {
        // 5 samples a minute apart at 100 V / 10 A = 1000 W for 240 s.
        val samples = (0 until 5).map {
            chargingSample(it * 60_000L, batteryPercent = 40.0 + it * 5, temperatureC = 20.0 + it)
        }
        val session = ChargeSessionAnalyzer.analyze(samples).single()
        assertEquals(0L, session.startedAtMs)
        assertEquals(240_000L, session.endedAtMs)
        assertEquals(240_000L, session.durationMs)
        assertEquals(5, session.sampleCount)
        assertEquals(40.0, session.startBatteryPercent!!, 1e-9)
        assertEquals(60.0, session.endBatteryPercent!!, 1e-9)
        assertEquals(20.0, session.deltaSocPercent!!, 1e-9)
        // 1000 W * 240 s / 3600 = 66.67 Wh.
        assertEquals(66.666, session.energyWh!!, 0.01)
        assertEquals(20.0, session.temperatureMinC!!, 1e-9)
        assertEquals(24.0, session.temperatureMaxC!!, 1e-9)
        assertEquals(4.0, session.temperatureSwingC!!, 1e-9)
    }

    @Test
    fun aLongIdleGapSplitsSessions() {
        val first = (0 until 3).map { chargingSample(it * 60_000L) }
        val idle = (0 until 6).map { idleSample(180_000L + it * 60_000L) }
        val second = (0 until 3).map { chargingSample(900_000L + it * 60_000L) }
        val sessions = ChargeSessionAnalyzer.analyze(first + idle + second)
        assertEquals(2, sessions.size)
        assertEquals(120_000L, sessions[0].endedAtMs)
        assertEquals(900_000L, sessions[1].startedAtMs)
    }

    @Test
    fun aBriefNonChargingBlipDoesNotSplitTheSession() {
        val samples = listOf(
            chargingSample(0L),
            chargingSample(60_000L),
            idleSample(90_000L),
            chargingSample(120_000L),
        )
        assertEquals(1, ChargeSessionAnalyzer.analyze(samples).size)
    }

    @Test
    fun aChargingGapLongerThanTheMaximumIsNotBridged() {
        val gap = ChargeSessionAnalyzer.MAX_SAMPLE_GAP_MS + 1
        val samples = listOf(
            chargingSample(0L),
            chargingSample(60_000L),
            // > 10 min later: a new run, not one bridged session.
            chargingSample(60_000L + gap, sequence = 3),
            chargingSample(120_000L + gap, sequence = 4),
        )
        val sessions = ChargeSessionAnalyzer.analyze(samples)
        assertEquals(2, sessions.size)
        assertEquals(60_000L, sessions[0].endedAtMs)
        assertEquals(60_000L + gap, sessions[1].startedAtMs)
    }

    @Test
    fun dischargingSamplesAreNotCharging() {
        val discharging = SyncedSample(sequence = 1, recordedAt = 0, batteryCurrentA = -8.0)
        assertTrue(!ChargeSessionAnalyzer.isCharging(discharging))
        assertTrue(ChargeSessionAnalyzer.isCharging(chargingSample(0L)))
    }

    @Test
    fun regenWhileRidingIsNotCharging() {
        // Positive pack current at speed is regenerative braking, not charging.
        val regen = SyncedSample(
            sequence = 1, recordedAt = 0, batteryCurrentA = 12.0,
            chargingCurrentA = 12.0, speedKmh = 25.0,
        )
        assertTrue(!ChargeSessionAnalyzer.isCharging(regen))
        // The same current while stationary means the pack is being charged.
        val stationary = SyncedSample(
            sequence = 2, recordedAt = 0, batteryCurrentA = 12.0, speedKmh = 0.0,
        )
        assertTrue(ChargeSessionAnalyzer.isCharging(stationary))
        // Unknown speed is not trusted either.
        val unknownSpeed = SyncedSample(sequence = 3, recordedAt = 0, batteryCurrentA = 12.0)
        assertTrue(!ChargeSessionAnalyzer.isCharging(unknownSpeed))
    }

    @Test
    fun aSessionWithoutEnergyInputsStillListsWithNullEnergy() {
        val samples = (0 until 3).map {
            SyncedSample(sequence = it.toLong(), recordedAt = it * 60_000L, batteryPercent = 50.0)
        }
        // No current/voltage -> not charging at all.
        assertTrue(ChargeSessionAnalyzer.analyze(samples).isEmpty())

        val chargingNoVoltage = (0 until 3).map {
            SyncedSample(
                sequence = it.toLong(),
                recordedAt = it * 60_000L,
                speedKmh = 0.0,
                batteryCurrentA = 5.0,
            )
        }
        val session = ChargeSessionAnalyzer.analyze(chargingNoVoltage).single()
        assertNull(session.energyWh)
        assertEquals(120_000L, session.durationMs)
    }

    @Test
    fun `sparse delta records forward-fill into one charging session`() {
        // Observed scooter pattern: a full charging reading every ~10 minutes
        // (with speed=0 and current/voltage/temperature), and intermediate
        // records that omit those fields entirely every ~5 seconds.
        val samples = mutableListOf<SyncedSample>()
        val fullRefreshEvery = 120
        var sequence = 0L
        var at = 0L
        var fullIndex = 0
        while (fullIndex < 7) {
            val isFull = sequence % fullRefreshEvery == 0L
            samples += SyncedSample(
                sequence = sequence,
                recordedAt = at,
                batteryPercent = if (isFull) 32.0 + fullIndex * 10.0 else null,
                speedKmh = if (isFull) 0.0 else null,
                batteryCurrentA = if (isFull) 11.0 else null,
                chargingCurrentA = if (isFull) 11.0 else null,
                chargingVoltageV = if (isFull) 52.0 else null,
                packTemperatureC = if (isFull) 28.0 + fullIndex else null,
            )
            if (isFull) fullIndex++
            sequence++
            at += 5_000L
        }

        val session = ChargeSessionAnalyzer.analyze(samples).single()
        assertEquals(0L, session.startedAtMs)
        assertEquals(6 * fullRefreshEvery * 5_000L, session.endedAtMs)
        assertEquals(32.0, session.startBatteryPercent!!, 1e-9)
        assertEquals(92.0, session.endBatteryPercent!!, 1e-9)
        assertTrue(session.energyWh!! > 100.0)
        assertEquals(28.0, session.temperatureMinC!!, 1e-9)
        assertEquals(34.0, session.temperatureMaxC!!, 1e-9)
    }
}
