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
 * The scooter's sampler is delta-encoded with periodic full refreshes: most
 * records omit current/voltage/speed/temperature and only one full record every
 * ~10 minutes carries them. Within each timed run those fields are therefore
 * forward-filled from the last fresh reading (reset across a gap/clock
 * boundary), exactly like [BatteryHealthEstimator]. A sample counts as
 * charging when its effective pack current is positive and its effective
 * speed is stationary (0.0); raw positive current while riding is regen, not
 * charging. A run ends after [IDLE_END_MS] without charging; gaps larger than
 * [MAX_SAMPLE_GAP_MS] are not bridged. Runs shorter than [MIN_DURATION_MS] or
 * with less than [MIN_ENERGY_WH] integrated energy are dropped as noise.
 *
 * Pure JVM: deterministic, no Android types, unit-testable.
 */
object ChargeSessionAnalyzer {
    /** Larger gaps are not bridged when integrating or grouping. */
    const val MAX_SAMPLE_GAP_MS = 15 * 60_000L

    /** How long charging must be absent before a run is closed. */
    const val IDLE_END_MS = 5 * 60_000L

    /** Runs shorter than this are not sessions. */
    const val MIN_DURATION_MS = 60_000L

    /** Sessions integrating less energy than this are not sessions. */
    const val MIN_ENERGY_WH = 1.0

    private data class EffectiveSample(
        val input: SyncedSample,
        val batteryCurrentA: Double?,
        val chargingCurrentA: Double?,
        val chargingVoltageV: Double?,
        val packTemperatureC: Double?,
        val speedKmh: Double?,
    )

    fun analyze(samples: List<SyncedSample>): List<ChargeSession> {
        val ordered = samples
            .sortedWith(compareBy({ it.recordedAt }, { it.sequence }))
            .distinctBy { it.sequence }
        if (ordered.isEmpty()) return emptyList()

        val effective = forwardFill(ordered)
        val sessions = mutableListOf<ChargeSession>()
        val run = mutableListOf<EffectiveSample>()
        var lastChargingAt = 0L

        fun flush() {
            if (run.isEmpty()) return
            summarize(run)?.let { sessions += it }
            run.clear()
        }

        for (sample in effective) {
            if (isChargingEffective(sample)) {
                if (run.isNotEmpty() &&
                    sample.input.recordedAt - lastChargingAt > MAX_SAMPLE_GAP_MS
                ) {
                    flush()
                }
                run += sample
                lastChargingAt = sample.input.recordedAt
            } else if (run.isNotEmpty() &&
                sample.input.recordedAt - lastChargingAt > IDLE_END_MS
            ) {
                flush()
            }
        }
        flush()
        return sessions
    }

    /**
     * Forward-fills the delta-encoded telemetry fields across intermediate
     * records. A fresh reading always wins; a gap or clock step resets the
     * fill so stale values never leak across a hole.
     */
    private fun forwardFill(ordered: List<SyncedSample>): List<EffectiveSample> {
        var batteryCurrent: Double? = null
        var chargingCurrent: Double? = null
        var chargingVoltage: Double? = null
        var packTemperature: Double? = null
        var speed: Double? = null
        var previous: SyncedSample? = null

        return ordered.map { sample ->
            val prev = previous
            val dtMs = prev?.let { sample.recordedAt - it.recordedAt }
            if (prev != null && (dtMs == null || dtMs <= 0L || dtMs > MAX_SAMPLE_GAP_MS)) {
                batteryCurrent = null
                chargingCurrent = null
                chargingVoltage = null
                packTemperature = null
                speed = null
            }
            sample.batteryCurrentA?.takeIf { it.isFinite() }?.let { batteryCurrent = it }
            sample.chargingCurrentA?.takeIf { it.isFinite() }?.let { chargingCurrent = it }
            sample.chargingVoltageV?.takeIf { it.isFinite() && it > 0.0 }
                ?.let { chargingVoltage = it }
            sample.packTemperatureC?.takeIf { it.isFinite() }?.let { packTemperature = it }
            sample.speedKmh?.takeIf { it.isFinite() }?.let { speed = it }
            previous = sample
            EffectiveSample(
                input = sample,
                batteryCurrentA = batteryCurrent,
                chargingCurrentA = chargingCurrent,
                chargingVoltageV = chargingVoltage,
                packTemperatureC = packTemperature,
                speedKmh = speed,
            )
        }
    }

    private fun isChargingEffective(sample: EffectiveSample): Boolean {
        val packCurrent = sample.batteryCurrentA
        return packCurrent != null && packCurrent > 0.0 && sample.speedKmh == 0.0
    }

    /**
     * Raw single-sample check used by tests/callers that have a full record:
     * positive pack current while stationary.
     */
    fun isCharging(sample: SyncedSample): Boolean {
        val packCurrent = sample.batteryCurrentA
        return packCurrent != null && packCurrent > 0.0 && sample.speedKmh == 0.0
    }

    private fun summarize(run: List<EffectiveSample>): ChargeSession? {
        val first = run.first().input
        val last = run.last().input
        if (last.recordedAt - first.recordedAt < MIN_DURATION_MS) return null

        var energyWh = 0.0
        var energyValid = false
        for (index in 1 until run.size) {
            val a = run[index - 1]
            val b = run[index]
            val dtMs = b.input.recordedAt - a.input.recordedAt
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
            startBatteryPercent = run.firstNotNullOfOrNull { it.input.batteryPercent },
            endBatteryPercent = run.lastOrNull { it.input.batteryPercent != null }
                ?.input?.batteryPercent,
            energyWh = sessionEnergyWh,
            temperatureMinC = temperatures.minOrNull(),
            temperatureMaxC = temperatures.maxOrNull(),
        )
    }
}
