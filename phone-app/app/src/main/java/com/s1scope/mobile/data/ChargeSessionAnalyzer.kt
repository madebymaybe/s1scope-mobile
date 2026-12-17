package com.s1scope.mobile.data

import com.s1scope.mobile.data.sync.SyncedSample

/**
 * One charging session derived from the synced telemetry stream.
 *
 * [energyWh] is the charger output integrated over the session
 * (`∫ V·I dt`, trapezoid between consecutive samples with both values and a
 * usable gap); it is null when no interval had both voltage and current.
 * [startBatteryPercent]/[endBatteryPercent] are the first/last reported SoC
 * (fields are delta-encoded, so either can be null).
 */
data class ChargeSession(
    val startedAtMs: Long,
    val endedAtMs: Long,
    val sampleCount: Int,
    val startBatteryPercent: Double?,
    val endBatteryPercent: Double?,
    val energyWh: Double?,
    val temperatureMinC: Double?,
    val temperatureMaxC: Double?,
) {
    val durationMs: Long get() = (endedAtMs - startedAtMs).coerceAtLeast(0L)

    /** Battery gained over the session, in percentage points. */
    val deltaSocPercent: Double?
        get() = if (startBatteryPercent != null && endBatteryPercent != null) {
            endBatteryPercent - startBatteryPercent
        } else {
            null
        }

    /** Pack temperature swing (max - min), in °C. */
    val temperatureSwingC: Double?
        get() = if (temperatureMinC != null && temperatureMaxC != null) {
            temperatureMaxC - temperatureMinC
        } else {
            null
        }
}

/**
 * Segments the synced record stream into charging sessions.
 *
 * A sample counts as charging when the charger output current is positive or,
 * failing that, the pack current is positive (the protocol's sign
 * convention: positive = charging). A run ends when charging has been absent
 * for [IDLE_END_MS] or when the next charging sample is more than
 * [MAX_SAMPLE_GAP_MS] later (the gap is not bridged: integrating across it
 * would invent energy). Runs shorter than [MIN_DURATION_MS] or with less than
 * [MIN_ENERGY_WH] integrated energy are dropped as noise.
 *
 * Pure JVM: deterministic, no Android types, unit-testable.
 */
object ChargeSessionAnalyzer {
    /** Larger gaps are not bridged when integrating or grouping. */
    const val MAX_SAMPLE_GAP_MS = 10 * 60_000L

    /** How long charging must be absent before a run is closed. */
    const val IDLE_END_MS = 5 * 60_000L

    /** Runs shorter than this are not sessions. */
    const val MIN_DURATION_MS = 60_000L

    /** Sessions integrating less energy than this are not sessions. */
    const val MIN_ENERGY_WH = 1.0

    fun analyze(samples: List<SyncedSample>): List<ChargeSession> {
        val ordered = samples.sortedWith(compareBy({ it.recordedAt }, { it.sequence }))
        val sessions = mutableListOf<ChargeSession>()
        val run = mutableListOf<SyncedSample>()
        var lastChargingAt = 0L

        fun flush() {
            if (run.isEmpty()) return
            summarize(run)?.let { sessions += it }
            run.clear()
        }

        for (sample in ordered) {
            if (isCharging(sample)) {
                if (run.isNotEmpty() && sample.recordedAt - lastChargingAt > MAX_SAMPLE_GAP_MS) {
                    flush()
                }
                run += sample
                lastChargingAt = sample.recordedAt
            } else if (run.isNotEmpty() && sample.recordedAt - lastChargingAt > IDLE_END_MS) {
                flush()
            }
        }
        flush()
        return sessions
    }

    /**
     * Charging according to the protocol's sign convention.
     *
     * Charger output current is unambiguous. Pack current alone is not:
     * regenerative braking also pushes current into the pack while riding,
     * which produced many tiny bogus "sessions" throughout the day. A
     * positive pack current therefore only counts while the scooter is
     * stationary (speed exactly 0.0), where it means the pack is being
     * charged without charger telemetry.
     */
    fun isCharging(sample: SyncedSample): Boolean {
        val chargerCurrent = sample.chargingCurrentA
        if (chargerCurrent != null && chargerCurrent > 0.0) return true
        val packCurrent = sample.batteryCurrentA
        return packCurrent != null && packCurrent > 0.0 && sample.speedKmh == 0.0
    }

    private fun summarize(run: List<SyncedSample>): ChargeSession? {
        val first = run.first()
        val last = run.last()
        if (last.recordedAt - first.recordedAt < MIN_DURATION_MS) return null

        var energyWh = 0.0
        var energyValid = false
        for (index in 1 until run.size) {
            val a = run[index - 1]
            val b = run[index]
            val dtMs = b.recordedAt - a.recordedAt
            if (dtMs <= 0L || dtMs > MAX_SAMPLE_GAP_MS) continue
            val va = a.chargingVoltageV ?: continue
            val vb = b.chargingVoltageV ?: continue
            val ia = a.chargingCurrentA ?: continue
            val ib = b.chargingCurrentA ?: continue
            val averagePowerW = ((va * ia) + (vb * ib)) / 2.0
            if (averagePowerW <= 0.0) continue
            energyWh += averagePowerW * (dtMs / 3_600_000.0)
            energyValid = true
        }
        val sessionEnergyWh = if (energyValid) energyWh else null
        if (sessionEnergyWh != null && sessionEnergyWh < MIN_ENERGY_WH) return null

        val temperatures = run.mapNotNull { it.packTemperatureC }
        return ChargeSession(
            startedAtMs = first.recordedAt,
            endedAtMs = last.recordedAt,
            sampleCount = run.size,
            startBatteryPercent = run.firstNotNullOfOrNull { it.batteryPercent },
            endBatteryPercent = run.lastOrNull { it.batteryPercent != null }?.batteryPercent,
            energyWh = sessionEnergyWh,
            temperatureMinC = temperatures.minOrNull(),
            temperatureMaxC = temperatures.maxOrNull(),
        )
    }
}
