package com.s1scope.mobile.data

/** One motion observation: when it was recorded plus the speed/odometer inputs. */
data class DistanceInput(
    val at: Long,
    val speedKmh: Double?,
    val odometerKm: Double?,
)

/** Outcome of accumulating distance, with enough detail to explain it in a log. */
data class DistanceResult(
    val distanceKm: Double,
    val acceptedSegments: Int,
    val rejectedJumps: Int,
    val odometerDropouts: Int,
)

/**
 * Robust distance from the read-only telemetry stream.
 *
 * The scooter can publish the odometer from more than one CAN source, so a
 * single sample-to-sample jump may be a source switch rather than travel
 * (that is how a parked session ended up showing "0.9 km, max 0 km/h").
 * Instead of `MAX(odometer) - MIN(odometer)` this accumulates each positive
 * delta only when it is:
 *
 * - plausible for the elapsed time (never faster than [MAX_PLAUSIBLE_SPEED_KMH]),
 * - observed while the scooter is moving (speed above [MIN_MOVING_SPEED_KMH]),
 *   unless speed is unknown, in which case the plausibility cap decides.
 *
 * Decreases (odometer reset) and parked jumps are dropped, never subtracted.
 */
object RideDistance {
    const val MIN_MOVING_SPEED_KMH: Double = 1.0
    const val MAX_PLAUSIBLE_SPEED_KMH: Double = 120.0
    const val ODOMETER_TOLERANCE_KM: Double = 0.02

    fun compute(inputs: List<DistanceInput>): DistanceResult {
        val accumulator = Accumulator()
        inputs.forEach(accumulator::add)
        return accumulator.result()
    }

    fun fromSamples(samples: List<RideSample>): DistanceResult =
        compute(samples.map { DistanceInput(it.recordedAt, it.speedKmh, it.odometerKm) })

    /** Stateful version so a recorder can update distance one sample at a time. */
    class Accumulator {
        private val odometerFilter = OdometerFilter()
        private var lastOdometer: Double? = null
        private var lastAt: Long? = null
        private var lastSpeed: Double? = null
        private var distance = 0.0
        private var accepted = 0
        private var rejected = 0
        private var dropouts = 0

        /**
         * @param moving overrides the speed-based motion decision when the
         * caller has a stronger signal (for example a confirmed odometer streak).
         */
        fun add(input: DistanceInput, moving: Boolean? = null): Boolean {
            // One consistent odometer per event: alternating precision from
            // two CAN sources must not look like travel (or hide it).
            val odometer = odometerFilter.filter(input.odometerKm)
            if (odometer == null) {
                dropouts++
                return false
            }
            val previousOdometer = lastOdometer
            val previousAt = lastAt
            val previousSpeed = lastSpeed
            var counted = false

            if (previousOdometer != null && previousAt != null && input.at > previousAt) {
                val delta = odometer - previousOdometer
                val elapsedHours = (input.at - previousAt) / MILLIS_PER_HOUR
                val plausibleMax =
                    MAX_PLAUSIBLE_SPEED_KMH * elapsedHours + ODOMETER_TOLERANCE_KM
                val speeds = listOfNotNull(previousSpeed, input.speedKmh)
                val isMoving = moving
                    ?: (speeds.isEmpty() || speeds.max() >= MIN_MOVING_SPEED_KMH)
                when {
                    delta <= 0.0 -> Unit // reset or noise: never subtract
                    delta > plausibleMax -> rejected++
                    !isMoving -> rejected++
                    else -> {
                        distance += delta
                        accepted++
                        counted = true
                    }
                }
            }

            lastOdometer = odometer
            lastAt = input.at
            lastSpeed = input.speedKmh
            return counted
        }

        fun result(): DistanceResult =
            DistanceResult(distance, accepted, rejected, dropouts)

        private companion object {
            const val MILLIS_PER_HOUR = 3_600_000.0
        }
    }
}
