package com.s1scope.mobile.data

/**
 * One ride row that has no `ended_at` yet, with what its last sample said.
 * Produced by [RideDatabase.queryOpenRides] and consumed by
 * [RideSession.recoveryFor].
 */
data class OpenRide(
    val id: Long,
    val host: String,
    val startedAt: Long,
    /** Time of the newest sample, or the start time for an empty ride. */
    val lastActivityAt: Long,
    val lastSpeedKmh: Double?,
    val lastOdometerKm: Double?,
)

/** What the session wants the caller (and the database) to do next. */
sealed interface RideSessionAction {
    data class Start(val at: Long, val reason: String) : RideSessionAction
    data class Append(val rideId: Long, val at: Long) : RideSessionAction
    data class End(val rideId: Long, val at: Long, val reason: String) : RideSessionAction
}

/** What to do with a ride row left open by a previous process. */
sealed interface RideRecovery {
    data class Close(val rideId: Long, val at: Long, val reason: String) : RideRecovery

    data class Resume(
        val rideId: Long,
        val lastActivityAt: Long,
        val lastSpeedKmh: Double?,
        val lastOdometerKm: Double?,
    ) : RideRecovery
}

/**
 * The ride state machine between [RideRecorder] and the database.
 *
 * [RideRecorder] decides when a ride starts and ends; this class keeps the
 * database row id next to that state and translates recorder events into
 * persistence actions. It performs no I/O, so the whole start/append/end and
 * crash-recovery policy is exercised by JVM tests.
 */
class RideSession(
    private val recorder: RideRecorder = RideRecorder(),
    private val idleTimeoutMs: Long = RideRecorderConfig().idleTimeoutMs,
) {
    /** Row id of the ride being recorded, or null when no ride is open. */
    var rideId: Long? = null
        private set

    val isRecording: Boolean get() = recorder.isActive

    val stats: RideStats get() = recorder.stats()

    /** Records the row id created from the last [RideSessionAction.Start]. */
    fun onRideStarted(id: Long) {
        rideId = id
    }

    fun onSample(input: RideInput): List<RideSessionAction> = translate(recorder.onSample(input))

    fun onTick(at: Long): RideSessionAction.End? =
        recorder.onTick(at)?.let(::endAction)

    fun onDisconnected(at: Long): RideSessionAction.End? =
        recorder.onDisconnected(at)?.let(::endAction)

    fun onStop(at: Long, reason: String): RideSessionAction.End? =
        recorder.onStop(at, reason)?.let(::endAction)

    /**
     * Decides what to do with a row left open by a dead process. A ride whose
     * newest sample is older than the idle window is certainly over and is
     * closed as `interrupted`; a newer one is adopted so recording continues.
     */
    fun recoveryFor(ride: OpenRide, now: Long): RideRecovery =
        if (now - ride.lastActivityAt >= idleTimeoutMs) {
            val at = (ride.lastActivityAt + idleTimeoutMs).coerceAtMost(now)
            RideRecovery.Close(ride.id, at, "interrupted")
        } else {
            RideRecovery.Resume(
                rideId = ride.id,
                lastActivityAt = ride.lastActivityAt,
                lastSpeedKmh = ride.lastSpeedKmh,
                lastOdometerKm = ride.lastOdometerKm,
            )
        }

    /** Adopts an open ride so following samples append to the same row. */
    fun resume(ride: OpenRide): Boolean {
        if (recorder.isActive) return false
        rideId = ride.id
        recorder.resume(
            at = ride.lastActivityAt,
            speedKmh = ride.lastSpeedKmh,
            odometerKm = ride.lastOdometerKm,
            startedAt = ride.startedAt,
        )
        return true
    }

    /** Drops all state, for example when switching to another scooter. */
    fun reset() {
        rideId = null
        recorder.reset()
    }

    private fun translate(actions: List<RideAction>): List<RideSessionAction> = buildList {
        for (action in actions) {
            when (action) {
                is RideAction.Start -> add(RideSessionAction.Start(action.at, action.reason))
                is RideAction.Append -> rideId?.let { add(RideSessionAction.Append(it, action.at)) }
                is RideAction.End -> endAction(action)?.let(::add)
            }
        }
    }

    private fun endAction(action: RideAction.End): RideSessionAction.End? {
        val id = rideId ?: return null
        rideId = null
        return RideSessionAction.End(id, action.at, action.reason)
    }
}
