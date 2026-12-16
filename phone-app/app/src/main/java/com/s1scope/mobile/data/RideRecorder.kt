package com.s1scope.mobile.data

/**
 * Tunables for deciding what counts as a ride.
 *
 * A ride only starts when the scooter is actually in use. Merely being
 * connected (polling every couple of seconds while parked) must never create
 * one, and a ride ends after [idleTimeoutMs] without motion.
 */
data class RideRecorderConfig(
    /** Speed that starts a ride. */
    val startSpeedKmh: Double = 3.0,
    /** Speed that keeps a ride alive / proves motion. */
    val movingSpeedKmh: Double = 1.0,
    /** No motion for this long ends the ride. */
    val idleTimeoutMs: Long = 120_000L,
    /** Consecutive odometer travel that starts a ride when speed is unavailable. */
    val startOdometerKm: Double = 0.05,
    /** Anything faster than this between two samples is a source switch, not travel. */
    val maxPlausibleSpeedKmh: Double = 120.0,
    /** Slack for odometer rounding between samples. */
    val odometerToleranceKm: Double = 0.02,
)

/**
 * One polled observation fed into the recorder.
 *
 * [latitudeDeg]/[longitudeDeg] are the scooter's reported fix at poll time,
 * already sanitised as a pair by [fromState] (both null when there is no
 * usable fix — see [RideTrail]). The recorder's motion decision deliberately
 * ignores them: a changing GPS position alone neither starts nor keeps alive
 * a ride (speed/odometer still decide that), so coordinates are carried on
 * the input purely so the caller can persist them with the sample it writes
 * for the recorder's Start/Append actions.
 */
data class RideInput(
    val at: Long,
    val speedKmh: Double?,
    val odometerKm: Double?,
    val latitudeDeg: Double? = null,
    val longitudeDeg: Double? = null,
) {
    companion object {
        /**
         * The recorder input for one poll of [state] at [at]: speed and
         * odometer as reported, coordinates only when [state] carries a
         * valid fix at this poll (finite, in range, not `(0, 0)`); otherwise
         * both coordinates are null and the sample stores "no location".
         */
        fun fromState(at: Long, state: ScooterState): RideInput {
            val point = RideTrail.validPoint(state.latitude, state.longitude)
            return RideInput(
                at = at,
                speedKmh = state.speedKmh,
                odometerKm = state.odometerKm,
                latitudeDeg = point?.latitude,
                longitudeDeg = point?.longitude,
            )
        }
    }
}

/** What the caller (and the database) should do with this sample. */
sealed interface RideAction {
    data class Start(val at: Long, val reason: String) : RideAction
    data class Append(val at: Long) : RideAction
    data class End(val at: Long, val reason: String) : RideAction
}

/** Summary of one ride, logged when it ends and shown in diagnostics. */
data class RideStats(
    val sampleCount: Int = 0,
    val startedAt: Long? = null,
    val firstSampleAt: Long? = null,
    val lastSampleAt: Long? = null,
    val maxSpeedKmh: Double = 0.0,
    val firstOdometerKm: Double? = null,
    val lastOdometerKm: Double? = null,
    val distanceKm: Double = 0.0,
    val acceptedOdometerSegments: Int = 0,
    val rejectedOdometerJumps: Int = 0,
)

/**
 * Pure ride state machine.
 *
 * - Start on the first sample moving faster than [RideRecorderConfig.startSpeedKmh],
 *   or after several consecutive plausible odometer increases (a speed signal
 *   can be missing while the wheel is clearly turning).
 * - Append every following sample.
 * - End after [RideRecorderConfig.idleTimeoutMs] without motion, or when the
 *   connection ends.
 *
 * A parked connection therefore produces no ride at all. The class performs no
 * I/O; the ViewModel translates the returned actions into database writes.
 */
class RideRecorder(private val config: RideRecorderConfig = RideRecorderConfig()) {

    private var distance = RideDistance.Accumulator()
    private val odometerFilter = OdometerFilter()
    private var active = false
    private var startedAt: Long? = null
    private var sampleCount = 0
    private var firstSampleAt: Long? = null
    private var lastSampleAt: Long? = null
    private var lastMovingAt: Long? = null
    private var maxSpeedKmh = 0.0
    private var firstOdometerKm: Double? = null
    private var lastOdometerKm: Double? = null

    // Consecutive plausible odometer travel. One isolated jump (source switch)
    // never counts as motion.
    private var streakPreviousOdometer: Double? = null
    private var streakPreviousAt: Long? = null
    private var streakKm = 0.0
    private var streakCount = 0

    private var lastEndedStats: RideStats? = null

    val isActive: Boolean get() = active

    fun onSample(input: RideInput): List<RideAction> {
        // One consistent odometer per event: the scooter can alternate between
        // two CAN sources with different precision. Both the motion streak and
        // the distance accumulator must see the same stable value.
        val sample = input.copy(odometerKm = odometerFilter.filter(input.odometerKm))
        val speedMoving = isSpeedMoving(sample.speedKmh, config.movingSpeedKmh)
        val speedStarting = isSpeedMoving(sample.speedKmh, config.startSpeedKmh)
        val odometerMoving = updateOdometerStreak(sample)
        val moving = speedMoving || odometerMoving

        if (!active) {
            val reason = when {
                speedStarting ->
                    "speed ${format(sample.speedKmh ?: 0.0)} km/h"
                odometerMoving && streakKm >= config.startOdometerKm ->
                    "odometer ${format(streakKm)} km over $streakCount samples"
                else -> null
            } ?: return emptyList()
            begin(sample)
            return listOf(RideAction.Start(sample.at, reason))
        }

        sampleCount++
        lastSampleAt = sample.at
        sample.speedKmh?.let { maxSpeedKmh = maxOf(maxSpeedKmh, it) }
        sample.odometerKm?.let { lastOdometerKm = it }
        if (firstOdometerKm == null) firstOdometerKm = sample.odometerKm

        distance.add(sample.toDistanceInput(), moving = moving)
        if (moving) lastMovingAt = sample.at

        val actions = mutableListOf<RideAction>(RideAction.Append(sample.at))
        idleEnd(sample.at)?.let(actions::add)
        return actions
    }

    /**
     * Called on poll ticks that produced no sample (network error) so a stalled
     * ride still ends after the idle timeout.
     */
    fun onTick(at: Long): RideAction.End? =
        if (active) idleEnd(at) else null

    /** Ends an open ride when polling stops or the connection is lost. */
    fun onDisconnected(at: Long): RideAction.End? =
        if (active) end(at, "disconnected") else {
            resetStreak()
            null
        }

    /** Ends an open ride for a caller-chosen reason (user stop, service stop). */
    fun onStop(at: Long, reason: String): RideAction.End? = if (active) end(at, reason) else null

    /**
     * Re-attaches to a ride row that survived a process death. The recorder
     * cannot know the samples before the restart, so it starts a fresh
     * accumulator seeded with the last known sample. The idle clock starts at
     * that sample, which is exactly what an interrupted session needs.
     */
    fun resume(
        at: Long,
        speedKmh: Double?,
        odometerKm: Double?,
        startedAt: Long = at,
    ) {
        active = true
        this.startedAt = startedAt
        sampleCount = 0
        firstSampleAt = at
        lastSampleAt = at
        lastMovingAt = at
        maxSpeedKmh = speedKmh ?: 0.0
        firstOdometerKm = odometerKm
        lastOdometerKm = odometerKm
        distance = RideDistance.Accumulator()
        odometerFilter.reset()
        lastEndedStats = null
        resetStreak()
        streakPreviousOdometer = odometerKm
        streakPreviousAt = at
    }

    /** Current ride stats while active, otherwise the stats of the last ended ride. */
    fun stats(): RideStats =
        if (active) currentStats() else lastEndedStats ?: RideStats()

    /** Drops all state, for example when switching to another scooter. */
    fun reset() {
        active = false
        startedAt = null
        sampleCount = 0
        firstSampleAt = null
        lastSampleAt = null
        lastMovingAt = null
        maxSpeedKmh = 0.0
        firstOdometerKm = null
        lastOdometerKm = null
        distance = RideDistance.Accumulator()
        odometerFilter.reset()
        lastEndedStats = null
        resetStreak()
    }

    private fun begin(input: RideInput) {
        active = true
        startedAt = input.at
        sampleCount = 1
        firstSampleAt = input.at
        lastSampleAt = input.at
        lastMovingAt = input.at
        maxSpeedKmh = input.speedKmh ?: 0.0
        firstOdometerKm = input.odometerKm
        lastOdometerKm = input.odometerKm
        distance = RideDistance.Accumulator()
        distance.add(input.toDistanceInput(), moving = true)
        lastEndedStats = null
        resetStreak()
        streakPreviousOdometer = input.odometerKm
        streakPreviousAt = input.at
    }

    private fun idleEnd(at: Long): RideAction.End? {
        val lastMoving = lastMovingAt ?: return null
        val idleFor = at - lastMoving
        return if (idleFor >= config.idleTimeoutMs) {
            end(at, "idle ${idleFor / 1000}s")
        } else {
            null
        }
    }

    private fun end(at: Long, reason: String): RideAction.End {
        lastEndedStats = currentStats()
        active = false
        resetStreak()
        return RideAction.End(at, reason)
    }

    private fun currentStats(): RideStats {
        val result = distance.result()
        return RideStats(
            sampleCount = sampleCount,
            startedAt = startedAt,
            firstSampleAt = firstSampleAt,
            lastSampleAt = lastSampleAt,
            maxSpeedKmh = maxSpeedKmh,
            firstOdometerKm = firstOdometerKm,
            lastOdometerKm = lastOdometerKm,
            distanceKm = result.distanceKm,
            acceptedOdometerSegments = result.acceptedSegments,
            rejectedOdometerJumps = result.rejectedJumps,
        )
    }

    private fun isSpeedMoving(speedKmh: Double?, threshold: Double): Boolean =
        speedKmh != null && speedKmh >= threshold

    private fun updateOdometerStreak(input: RideInput): Boolean {
        val odometer = input.odometerKm ?: return streakCount >= 2 && streakKm > 0.0
        val previous = streakPreviousOdometer
        val previousAt = streakPreviousAt
        streakPreviousOdometer = odometer
        streakPreviousAt = input.at

        if (previous == null || previousAt == null || input.at <= previousAt) {
            streakKm = 0.0
            streakCount = 0
            return false
        }
        val delta = odometer - previous
        val elapsedHours = (input.at - previousAt) / MILLIS_PER_HOUR
        val plausibleMax = config.maxPlausibleSpeedKmh * elapsedHours + config.odometerToleranceKm
        if (delta > 0.0 && delta <= plausibleMax) {
            streakKm += delta
            streakCount++
        } else {
            streakKm = 0.0
            streakCount = 0
        }
        return streakCount >= 2 && streakKm > 0.0
    }

    private fun resetStreak() {
        streakPreviousOdometer = null
        streakPreviousAt = null
        streakKm = 0.0
        streakCount = 0
    }

    private fun RideInput.toDistanceInput(): DistanceInput =
        DistanceInput(at, speedKmh, odometerKm)

    private fun format(value: Double): String = String.format(java.util.Locale.US, "%.1f", value)

    private companion object {
        const val MILLIS_PER_HOUR = 3_600_000.0
    }
}
