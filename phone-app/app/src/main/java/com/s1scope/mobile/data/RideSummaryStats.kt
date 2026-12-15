package com.s1scope.mobile.data

/**
 * What one recorded ride amounted to, derived from its stored samples.
 *
 * This is deliberately separate from [RideSummary] (the history-list row):
 * that type is a database projection, while this one is a pure computation
 * over [RideSample]s that the JVM tests and the UI can both use.
 *
 * Distance comes from [RideDistance] (segment accumulation), never
 * `MAX(odometer) - MIN(odometer)`. Every derived value is nullable: a missing
 * input yields `null` (rendered as "-"), never `Infinity` or `NaN`.
 *
 * @property durationMs span from the first to the last sample.
 * @property distanceKm accepted odometer travel, see [RideDistance].
 * @property averageSpeedKmh trip average: distance / elapsed time.
 * @property maxSpeedKmh highest reported speed, ignoring invalid values.
 * @property batteryStartPercent first valid battery reading.
 * @property batteryEndPercent last valid battery reading.
 * @property batteryDeltaPercent start minus end: positive means the pack was
 *   drained, negative means it charged during the ride.
 * @property sampleCount number of stored samples.
 * @property percentPerKm battery percent consumed per kilometre.
 * @property whPerKm watt-hours per kilometre; only when a pack capacity is
 *   configured, because the BMS does not report a reliable capacity.
 * @property packCapacityWh the capacity used for [whPerKm], or null when unset.
 */
data class RideSummaryStats(
    val durationMs: Long = 0L,
    val distanceKm: Double = 0.0,
    val averageSpeedKmh: Double? = null,
    val maxSpeedKmh: Double? = null,
    val batteryStartPercent: Double? = null,
    val batteryEndPercent: Double? = null,
    val batteryDeltaPercent: Double? = null,
    val sampleCount: Int = 0,
    val percentPerKm: Double? = null,
    val whPerKm: Double? = null,
    val packCapacityWh: Double? = null,
) {
    companion object {
        /** Accepts only a real state-of-charge reading. */
        fun validBatteryPercent(value: Double?): Double? =
            value?.takeIf { it.isFinite() && it in MIN_BATTERY_PERCENT..MAX_BATTERY_PERCENT }

        /** Accepts only a plausible pack capacity for the Wh/km conversion. */
        fun validPackCapacityWh(value: Double?): Double? =
            value?.takeIf { it.isFinite() && it > 0.0 }

        fun compute(samples: List<RideSample>, packCapacityWh: Double? = null): RideSummaryStats {
            val accumulator = RideSummaryAccumulator(packCapacityWh)
            samples.sortedBy { it.recordedAt }.forEach(accumulator::add)
            return accumulator.result()
        }

        const val MIN_BATTERY_PERCENT = 0.0
        const val MAX_BATTERY_PERCENT = 100.0
        const val MILLIS_PER_HOUR = 3_600_000.0
    }
}

/**
 * One-pass builder shared by [RideSummaryStats.compute] and the database
 * cursor, so the history list and the detail screen can never disagree.
 *
 * Samples should be fed in recorded order; the distance accumulator relies
 * on it. Out-of-order timestamps only affect the duration span, which is
 * computed from the min/max timestamps.
 */
class RideSummaryAccumulator(packCapacityWh: Double? = null) {
    private val distance = RideDistance.Accumulator()
    private val packCapacityWh = RideSummaryStats.validPackCapacityWh(packCapacityWh)

    private var sampleCount = 0
    private var firstAt: Long? = null
    private var lastAt: Long? = null
    private var maxSpeed: Double? = null
    private var batteryStart: Double? = null
    private var batteryEnd: Double? = null

    fun add(sample: RideSample) =
        add(sample.recordedAt, sample.speedKmh, sample.batteryPercent, sample.odometerKm)

    fun add(
        recordedAt: Long,
        speedKmh: Double?,
        batteryPercent: Double?,
        odometerKm: Double?,
    ) {
        sampleCount++
        firstAt = minOf(firstAt ?: recordedAt, recordedAt)
        lastAt = maxOf(lastAt ?: recordedAt, recordedAt)

        val speed = speedKmh?.takeIf { it.isFinite() && it >= 0.0 }
        if (speed != null) maxSpeed = maxOf(maxSpeed ?: speed, speed)

        val battery = RideSummaryStats.validBatteryPercent(batteryPercent)
        if (battery != null) {
            if (batteryStart == null) batteryStart = battery
            batteryEnd = battery
        }

        distance.add(DistanceInput(recordedAt, speedKmh, odometerKm))
    }

    fun result(): RideSummaryStats {
        val distanceKm = distance.result().distanceKm
        val durationMs = if (firstAt != null && lastAt != null) {
            (lastAt!! - firstAt!!).coerceAtLeast(0L)
        } else {
            0L
        }
        val averageSpeedKmh = if (distanceKm > 0.0 && durationMs > 0L) {
            distanceKm / (durationMs / RideSummaryStats.MILLIS_PER_HOUR)
        } else {
            null
        }

        val start = batteryStart
        val end = batteryEnd
        val delta = if (start != null && end != null) start - end else null
        // Only real consumption over real travel yields an efficiency figure.
        // A zero distance, an unchanged reading or a charge during the ride
        // leaves it null instead of dividing into Infinity.
        val percentPerKm = if (distanceKm > 0.0 && delta != null && delta > 0.0) {
            delta / distanceKm
        } else {
            null
        }
        val whPerKm = if (percentPerKm != null && packCapacityWh != null) {
            percentPerKm * packCapacityWh / 100.0
        } else {
            null
        }

        return RideSummaryStats(
            durationMs = durationMs,
            distanceKm = distanceKm,
            averageSpeedKmh = averageSpeedKmh,
            maxSpeedKmh = maxSpeed,
            batteryStartPercent = start,
            batteryEndPercent = end,
            batteryDeltaPercent = delta,
            sampleCount = sampleCount,
            percentPerKm = percentPerKm,
            whPerKm = whPerKm,
            packCapacityWh = packCapacityWh,
        )
    }
}
