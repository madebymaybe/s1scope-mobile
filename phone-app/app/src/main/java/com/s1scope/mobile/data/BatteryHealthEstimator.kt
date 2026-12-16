package com.s1scope.mobile.data

import com.s1scope.mobile.data.sync.SyncedSample
import com.s1scope.mobile.data.sync.SyncedTimestamps
import kotlin.math.abs

/**
 * Coulomb-counting battery capacity / state-of-health estimator.
 *
 * The BMS battery-health percentage is unreliable or absent on some models
 * (see [BatteryHealth]), so this estimates the pack capacity from the synced
 * record stream instead: over one uninterrupted charge or discharge session,
 *
 *     capacity = (charge counted through the session) / (|ΔSoC| / 100)
 *
 * where the counted charge is the trapezoidal integral of current over time
 * (Ah) and, with voltage, of V·I over time (Wh). A session whose SoC swing is
 * small divides by a small, noisy ΔSoC, which is why most of this file is
 * quality gates rather than arithmetic. Only sessions that pass every gate
 * produce an [BatteryHealthEstimate]; everything else is silently dropped —
 * an honest "not enough data" beats a confident wrong capacity.
 *
 * ## Sign conventions (verified against the protocol, not assumed)
 *
 * `SampleFieldId` in the shared protocol module defines, and the scooter
 * node's state JSON confirms in the live parser ([StateParser]):
 *
 * - `BATTERY_CURRENT` (9): pack current in amperes, **positive while
 *   charging, negative while discharging** (sign comes from the BMS frame).
 *   Field evidence agrees: a riding state reports `battery_current: -5.2`.
 * - `CHARGING_CURRENT_A` (27): charger output current, **>= 0 while
 *   charging**.
 * - `CHARGING_VOLTAGE_V` (30): charger output voltage, alongside the current.
 * - `PACK_VOLTAGE` (8): pack voltage, always present on a full refresh.
 * - `PACK_TEMPERATURE_C` (19): pack temperature in °C.
 *
 * ## Sessions
 *
 * A *charge* session is a run of samples whose (forward-filled) charging
 * current is >= [BatteryHealthEstimatorConfig.chargeCurrentThresholdA], or —
 * when no charging current is known — whose battery current is above the same
 * threshold (positive = charging, above). A *discharge* session is a run
 * whose battery current is <= −threshold.
 *
 * A session ends when any of these happens:
 *
 * - a sample gap greater than [BatteryHealthEstimatorConfig.maxSampleGapMs]
 *   (60 s), a non-positive step (clock correction), or a sequence hole
 *   (`sequence != previous + 1`) — counted charge across a hole would be
 *   invented, so the run is cut there and any forward-fill resets;
 * - *sustained* opposite/idle current: the run tolerates up to
 *   [BatteryHealthEstimatorConfig.sustainedMismatchSamples] − 1 consecutive
 *   non-matching samples (one glitchy reading must not halve a charge), but
 *   the third consecutive mismatch closes the run *before* those samples.
 *   Tolerated mismatch samples stay inside the session, so a real current
 *   dip still lowers the counted charge honestly.
 *
 * Records whose wall clock fails [SyncedTimestamps] never take part: without
 * a usable timestamp there is no `dt` to integrate over, and a garbage clock
 * would stretch a session by years.
 *
 * ## Forward-fill
 *
 * The sampler is delta-encoded with periodic full refreshes, so most records
 * do not carry current/voltage/temperature. Within the timed stream each
 * such field is forward-filled from its last known value; the fill resets at
 * a gap/sequence boundary so stale values never leak across a hole. A record
 * that carries a fresh current is classified by that reading; a record with
 * no current at all inherits the classification of the filled values. See
 * [classify] for the exact precedence.
 *
 * ## Integration and gates
 *
 * Between consecutive in-session samples with a valid `dt` (0 < dt <= gap
 * limit), Ah and Wh accumulate trapezoids: `((I₁+I₂)/2)·dt` and
 * `(((V₁·I₁)+(V₂·I₂))/2)·dt`, using magnitudes (charge current is positive by
 * convention, discharge is counted positive). For a charge the current is
 * the charger current when known, else the battery current, and the voltage
 * is the charger voltage when known, else the pack voltage; for a discharge
 * it is battery current × pack voltage. A pair with no usable current
 * contributes nothing; a pair with current but no voltage contributes Ah
 * only, and Wh is only reported when voltage covers at least
 * [BatteryHealthEstimatorConfig.minVoltageCoverageRatio] of the integrated
 * time — a partial Wh integral must not be divided by the full ΔSoC.
 *
 * ΔSoC is last-valid minus first-valid `battery_percent` (0–100) inside the
 * session. Gates (all must pass): |ΔSoC| >= 20 % with the sign matching the
 * session type, duration >= 10 min, >= 10 samples, integrated-time coverage
 * >= 80 % of the wall span. Passing sessions are [BatteryHealthQuality.GOOD]
 * when |ΔSoC| >= 40 %, samples >= 20, coverage >= 90 % and duration >= 15 min,
 * else [BatteryHealthQuality.USABLE]. Everything here is a named config
 * field with the reason in its doc; there is no other magic.
 *
 * The estimator is pure and deterministic: same input list, same estimates,
 * in session order. It reads only [BatteryHealthSampleInput]s — the synced
 * stream ([SyncedSample]) mapped across — and never the local ride samples,
 * so a ride recorded on this phone is never double-counted with its synced
 * twin.
 */
object BatteryHealthEstimator {

    /**
     * Estimates every usable charge/discharge session in [samples] for one
     * scooter. Input order does not matter (samples are sorted by sequence,
     * duplicates dropped); the result is in session order.
     */
    fun estimate(
        scooterIdHex: String,
        samples: List<BatteryHealthSampleInput>,
        config: BatteryHealthEstimatorConfig = BatteryHealthEstimatorConfig(),
    ): List<BatteryHealthEstimate> {
        val timed = samples
            .sortedBy { it.sequence }
            .distinctBy { it.sequence }
            .filter { SyncedTimestamps.isPlausible(it.recordedAtMs, config.nowMs) }
        if (timed.isEmpty()) return emptyList()

        val effective = buildEffectiveSamples(timed, config)
        val sessions = segmentSessions(effective, config)
        return sessions.mapNotNull { (type, run) ->
            estimateSession(scooterIdHex, type, run, config)
        }
    }

    /** One timed sample with forward-filled fields and a session classification. */
    private data class EffectiveSample(
        val input: BatteryHealthSampleInput,
        val classification: SessionClass,
        /** True when a gap / sequence hole / clock step precedes this sample. */
        val boundaryBefore: Boolean,
        val batteryCurrentA: Double?,
        val chargingCurrentA: Double?,
        val packVoltage: Double?,
        val chargingVoltageV: Double?,
        val packTemperatureC: Double?,
    )

    private enum class SessionClass { CHARGE, DISCHARGE, IDLE }

    private fun buildEffectiveSamples(
        timed: List<BatteryHealthSampleInput>,
        config: BatteryHealthEstimatorConfig,
    ): List<EffectiveSample> {
        var filledBatteryCurrent: Double? = null
        var filledChargingCurrent: Double? = null
        var filledPackVoltage: Double? = null
        var filledChargingVoltage: Double? = null
        var filledTemperature: Double? = null
        var previous: BatteryHealthSampleInput? = null

        return timed.map { sample ->
            val prev = previous
            val dtMs = prev?.let { sample.recordedAtMs - it.recordedAtMs }
            // A hole in sequence, a >60s silence, or a clock that jumped
            // backwards: counted charge would be invented across any of
            // these, and stale forward-fill must not leak across either.
            val boundary = prev != null && (
                sample.sequence != prev.sequence + 1 ||
                    dtMs == null || dtMs <= 0L || dtMs > config.maxSampleGapMs
                )
            if (boundary) {
                filledBatteryCurrent = null
                filledChargingCurrent = null
                filledPackVoltage = null
                filledChargingVoltage = null
                filledTemperature = null
            }

            val rawBatteryCurrent = sample.batteryCurrentA?.takeIf { it.isFinite() }
            val rawChargingCurrent = sample.chargingCurrentA?.takeIf { it.isFinite() }
            filledBatteryCurrent = rawBatteryCurrent ?: filledBatteryCurrent
            filledChargingCurrent = rawChargingCurrent ?: filledChargingCurrent
            filledPackVoltage = sample.packVoltage
                ?.takeIf { it.isFinite() && it > 0.0 } ?: filledPackVoltage
            filledChargingVoltage = sample.chargingVoltageV
                ?.takeIf { it.isFinite() && it > 0.0 } ?: filledChargingVoltage
            filledTemperature = sample.packTemperatureC
                ?.takeIf { it.isFinite() } ?: filledTemperature

            val effective = EffectiveSample(
                input = sample,
                classification = classify(
                    rawBatteryCurrent = rawBatteryCurrent,
                    rawChargingCurrent = rawChargingCurrent,
                    filledBatteryCurrent = filledBatteryCurrent,
                    filledChargingCurrent = filledChargingCurrent,
                    config = config,
                ),
                boundaryBefore = boundary,
                batteryCurrentA = filledBatteryCurrent,
                chargingCurrentA = filledChargingCurrent,
                packVoltage = filledPackVoltage,
                chargingVoltageV = filledChargingVoltage,
                packTemperatureC = filledTemperature,
            )
            previous = sample
            effective
        }
    }

    /**
     * Classifies one sample. A fresh reading on this record always wins over
     * forward-fill, because a delta record that *does* carry current is
     * telling us the current changed:
     *
     * 1. charging current >= threshold → CHARGE (charger knows best);
     * 2. battery current <= −threshold → DISCHARGE (a discharging pack is not
     *    charging, whatever a stale charger value says);
     * 3. no charging current known and battery current > threshold → CHARGE
     *    (the documented fallback: battery current is + while charging);
     * 4. any other fresh current → IDLE (charger taper, parked, trickle);
     * 5. no current on this record at all → classify by the filled values.
     */
    private fun classify(
        rawBatteryCurrent: Double?,
        rawChargingCurrent: Double?,
        filledBatteryCurrent: Double?,
        filledChargingCurrent: Double?,
        config: BatteryHealthEstimatorConfig,
    ): SessionClass {
        val chargeThreshold = config.chargeCurrentThresholdA
        val dischargeThreshold = config.dischargeCurrentThresholdA
        if (rawChargingCurrent != null && rawChargingCurrent >= chargeThreshold) {
            return SessionClass.CHARGE
        }
        if (rawBatteryCurrent != null && rawBatteryCurrent <= -dischargeThreshold) {
            return SessionClass.DISCHARGE
        }
        if (rawChargingCurrent == null && rawBatteryCurrent == null) {
            if (filledChargingCurrent != null && filledChargingCurrent >= chargeThreshold) {
                return SessionClass.CHARGE
            }
            if (filledBatteryCurrent != null && filledBatteryCurrent <= -dischargeThreshold) {
                return SessionClass.DISCHARGE
            }
            if (filledBatteryCurrent != null && filledBatteryCurrent > chargeThreshold) {
                return SessionClass.CHARGE
            }
            return SessionClass.IDLE
        }
        if (rawChargingCurrent == null && rawBatteryCurrent != null &&
            rawBatteryCurrent > chargeThreshold
        ) {
            return SessionClass.CHARGE
        }
        return SessionClass.IDLE
    }

    /**
     * Cuts the effective stream into charge/discharge runs. Mismatch samples
     * (idle or the opposite kind) are held in a pending tail: if matching
     * current resumes before the sustained threshold, they join the run as
     * interior samples; at the threshold the run closes *before* them and
     * they are replayed, so a genuine charge→discharge transition starts the
     * new session at its first sample instead of discarding it.
     */
    private fun segmentSessions(
        effective: List<EffectiveSample>,
        config: BatteryHealthEstimatorConfig,
    ): List<Pair<BatteryHealthSessionType, List<EffectiveSample>>> {
        val sessions = mutableListOf<Pair<BatteryHealthSessionType, List<EffectiveSample>>>()
        var currentType: BatteryHealthSessionType? = null
        var current = mutableListOf<EffectiveSample>()
        var pending = mutableListOf<EffectiveSample>()

        fun flush() {
            val type = currentType
            if (type != null && current.isNotEmpty()) sessions += type to current.toList()
            current = mutableListOf()
            currentType = null
            pending = mutableListOf()
        }

        fun offer(sample: EffectiveSample) {
            val cls = sample.classification
            val type = currentType
            if (sample.boundaryBefore && type != null) {
                // Gap / hole / clock step: close here, pending tail and all,
                // then judge this sample as the start of something new.
                flush()
            }
            val open = currentType
            if (open == null) {
                when (cls) {
                    SessionClass.CHARGE -> {
                        currentType = BatteryHealthSessionType.CHARGE
                        current = mutableListOf(sample)
                    }
                    SessionClass.DISCHARGE -> {
                        currentType = BatteryHealthSessionType.DISCHARGE
                        current = mutableListOf(sample)
                    }
                    SessionClass.IDLE -> Unit // parked/idle: no session
                }
                return
            }
            val matches = (open == BatteryHealthSessionType.CHARGE &&
                cls == SessionClass.CHARGE) ||
                (open == BatteryHealthSessionType.DISCHARGE &&
                    cls == SessionClass.DISCHARGE)
            if (matches) {
                // The held samples were a brief dip inside this session.
                current.addAll(pending)
                pending = mutableListOf()
                current.add(sample)
                return
            }
            pending.add(sample)
            if (pending.size >= config.sustainedMismatchSamples) {
                val held = pending.toList()
                flush()
                // Replay the held samples against no open session: idle ones
                // vanish, the opposite kind starts its own session at its
                // first sample, and trailing mismatches become its pending
                // tail (committed only if that kind continues).
                held.forEach(::offer)
            }
        }

        effective.forEach(::offer)
        flush() // a still-pending tail was trailing idle: excluded by design
        return sessions
    }

    /** Integrates one run and applies the quality gates; null when rejected. */
    private fun estimateSession(
        scooterIdHex: String,
        type: BatteryHealthSessionType,
        run: List<EffectiveSample>,
        config: BatteryHealthEstimatorConfig,
    ): BatteryHealthEstimate? {
        if (run.size < config.minSamples) return null
        val startedAt = run.first().input.recordedAtMs
        val endedAt = run.last().input.recordedAtMs
        val wallSpanMs = endedAt - startedAt
        if (wallSpanMs < config.minDurationMs) return null

        // ΔSoC from the first/last valid readings inside the session.
        val socReadings = run.mapNotNull { it.input.batteryPercent }
            .filter { it.isFinite() && it in 0.0..100.0 }
        if (socReadings.isEmpty()) return null
        val deltaSoc = socReadings.last() - socReadings.first()
        val absDeltaSoc = abs(deltaSoc)
        if (absDeltaSoc < config.minAbsDeltaSocPercent) return null
        // The SoC must move the way the current says it did; a charge whose
        // battery level fell is a sensor/SoC disagreement, not a capacity.
        if (type == BatteryHealthSessionType.CHARGE && deltaSoc < 0.0) return null
        if (type == BatteryHealthSessionType.DISCHARGE && deltaSoc > 0.0) return null

        var integratedMs = 0L
        var voltageIntegratedMs = 0L
        var throughputAh = 0.0
        var throughputWh = 0.0
        for (index in 0 until run.size - 1) {
            val a = run[index]
            val b = run[index + 1]
            val dtMs = b.input.recordedAtMs - a.input.recordedAtMs
            if (dtMs <= 0L || dtMs > config.maxSampleGapMs) continue
            val currentA = effectiveCurrentMagnitude(a, type) ?: continue
            val currentB = effectiveCurrentMagnitude(b, type) ?: continue
            val dtHours = dtMs / 3_600_000.0
            throughputAh += (currentA + currentB) / 2.0 * dtHours
            integratedMs += dtMs
            val voltageA = effectiveVoltage(a, type)
            val voltageB = effectiveVoltage(b, type)
            if (voltageA != null && voltageB != null) {
                throughputWh += ((voltageA * currentA) + (voltageB * currentB)) / 2.0 * dtHours
                voltageIntegratedMs += dtMs
            }
        }
        if (integratedMs <= 0L || throughputAh <= 0.0) return null
        val coverage = integratedMs.toDouble() / wallSpanMs.toDouble()
        if (coverage < config.minCoverageRatio) return null

        val socFraction = absDeltaSoc / 100.0
        val capacityAh = throughputAh / socFraction
        if (!capacityAh.isFinite() || capacityAh <= 0.0) return null

        // Wh only when voltage covered (almost) all of the integrated time;
        // a partial Wh integral divided by the full ΔSoC would lie.
        val voltageCoverage = voltageIntegratedMs.toDouble() / integratedMs.toDouble()
        val whTrusted = voltageCoverage >= config.minVoltageCoverageRatio && throughputWh > 0.0
        val capacityWh = if (whTrusted) throughputWh / socFraction else null
        if (whTrusted && (capacityWh == null || !capacityWh.isFinite() || capacityWh <= 0.0)) {
            return null
        }

        val temperatures = run.mapNotNull { it.packTemperatureC }
        val averageTemperature = if (temperatures.isEmpty()) {
            null
        } else {
            temperatures.average()
        }

        val quality = if (
            absDeltaSoc >= config.goodMinAbsDeltaSocPercent &&
            run.size >= config.goodMinSamples &&
            coverage >= config.goodMinCoverageRatio &&
            wallSpanMs >= config.goodMinDurationMs
        ) {
            BatteryHealthQuality.GOOD
        } else {
            BatteryHealthQuality.USABLE
        }

        return BatteryHealthEstimate(
            scooterIdHex = scooterIdHex,
            sessionType = type,
            quality = quality,
            startedAtMs = startedAt,
            endedAtMs = endedAt,
            firstSequence = run.first().input.sequence,
            lastSequence = run.last().input.sequence,
            deltaSocPercent = deltaSoc,
            throughputAh = throughputAh,
            throughputWh = if (whTrusted) throughputWh else null,
            estimatedCapacityAh = capacityAh,
            estimatedCapacityWh = capacityWh,
            averageTemperatureC = averageTemperature,
            sampleCount = run.size,
            coverageRatio = coverage,
        )
    }

    /**
     * The current (magnitude, >= 0) a session sample contributes. Charge:
     * charger current when known, else battery current (both + by convention,
     * so a stray negative reading contributes nothing rather than negative
     * charge). Discharge: |battery current|.
     */
    private fun effectiveCurrentMagnitude(
        sample: EffectiveSample,
        type: BatteryHealthSessionType,
    ): Double? = when (type) {
        BatteryHealthSessionType.CHARGE ->
            (sample.chargingCurrentA ?: sample.batteryCurrentA)
                ?.takeIf { it.isFinite() && it >= 0.0 }
        BatteryHealthSessionType.DISCHARGE ->
            sample.batteryCurrentA?.takeIf { it.isFinite() }?.let { abs(it) }
    }

    /** Charge: charger voltage when known, else pack. Discharge: pack. */
    private fun effectiveVoltage(
        sample: EffectiveSample,
        type: BatteryHealthSessionType,
    ): Double? = when (type) {
        BatteryHealthSessionType.CHARGE -> sample.chargingVoltageV ?: sample.packVoltage
        BatteryHealthSessionType.DISCHARGE -> sample.packVoltage
    }
}

/**
 * Tunables of [BatteryHealthEstimator]. The defaults are the gates described
 * there; tests override [nowMs] (and occasionally thresholds) so synthetic
 * sessions are deterministic without sleeping.
 */
data class BatteryHealthEstimatorConfig(
    /** Phone clock for [SyncedTimestamps]; tests pass a fixed value. */
    val nowMs: Long = System.currentTimeMillis(),
    /** Charging current at/above this starts/continues a charge session. */
    val chargeCurrentThresholdA: Double = 0.5,
    /** Battery current at/below −this starts/continues a discharge session. */
    val dischargeCurrentThresholdA: Double = 0.5,
    /** A silence longer than this (or a sequence hole) cuts a session. */
    val maxSampleGapMs: Long = 60_000L,
    /** Consecutive non-matching samples that close a session before them. */
    val sustainedMismatchSamples: Int = 3,
    /** Minimum |ΔSoC| for a usable estimate, in percent. */
    val minAbsDeltaSocPercent: Double = 20.0,
    /** Minimum session wall duration for a usable estimate. */
    val minDurationMs: Long = 10 * 60_000L,
    /** Minimum in-session samples for a usable estimate. */
    val minSamples: Int = 10,
    /** Minimum integrated-time / wall-span coverage for a usable estimate. */
    val minCoverageRatio: Double = 0.80,
    /** Voltage must cover this share of integrated time for Wh to be reported. */
    val minVoltageCoverageRatio: Double = 0.80,
    /** GOOD tier: minimum |ΔSoC|. */
    val goodMinAbsDeltaSocPercent: Double = 40.0,
    /** GOOD tier: minimum samples. */
    val goodMinSamples: Int = 20,
    /** GOOD tier: minimum coverage. */
    val goodMinCoverageRatio: Double = 0.90,
    /** GOOD tier: minimum duration. */
    val goodMinDurationMs: Long = 15 * 60_000L,
)

/** Whether a session counted charge in or out of the pack. */
enum class BatteryHealthSessionType { CHARGE, DISCHARGE }

/** How much to trust one session's estimate (rejected sessions never reach here). */
enum class BatteryHealthQuality { GOOD, USABLE }

/**
 * One usable coulomb-counting estimate over one charge/discharge session.
 * Throughputs and capacities are magnitudes (positive); the direction lives
 * in [sessionType] and the sign of [deltaSocPercent]. [throughputWh] /
 * [estimatedCapacityWh] are null when voltage coverage was too poor to trust
 * (see the estimator doc) — the Ah estimate still stands.
 */
data class BatteryHealthEstimate(
    val scooterIdHex: String,
    val sessionType: BatteryHealthSessionType,
    val quality: BatteryHealthQuality,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val firstSequence: Long,
    val lastSequence: Long,
    /** Signed SoC change over the session (+ charge, − discharge), in %. */
    val deltaSocPercent: Double,
    /** Counted charge through the session, in Ah (magnitude). */
    val throughputAh: Double,
    /** Counted energy through the session, in Wh (magnitude), or null. */
    val throughputWh: Double?,
    val estimatedCapacityAh: Double,
    val estimatedCapacityWh: Double?,
    /** Mean forward-filled pack temperature over the session samples. */
    val averageTemperatureC: Double?,
    val sampleCount: Int,
    /** Integrated time / wall span of the session, 0..1. */
    val coverageRatio: Double,
)

/**
 * One synced-stream sample as the estimator consumes it. Decoupled from
 * [SyncedSample] so the estimator stays testable without the sync ledger's
 * ride-history shape; every field except sequence/time is nullable because a
 * delta-encoded record legitimately lacks most of them.
 */
data class BatteryHealthSampleInput(
    val sequence: Long,
    val recordedAtMs: Long,
    val batteryPercent: Double? = null,
    val packVoltage: Double? = null,
    val chargingVoltageV: Double? = null,
    val batteryCurrentA: Double? = null,
    val chargingCurrentA: Double? = null,
    val packTemperatureC: Double? = null,
) {
    companion object {
        /** The estimator's view of one synced record. */
        fun fromSynced(sample: SyncedSample): BatteryHealthSampleInput =
            BatteryHealthSampleInput(
                sequence = sample.sequence,
                recordedAtMs = sample.recordedAt,
                batteryPercent = sample.batteryPercent,
                packVoltage = sample.packVoltage,
                chargingVoltageV = sample.chargingVoltageV,
                batteryCurrentA = sample.batteryCurrentA,
                chargingCurrentA = sample.chargingCurrentA,
                packTemperatureC = sample.packTemperatureC,
            )
    }
}
