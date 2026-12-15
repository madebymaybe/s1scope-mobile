package com.s1scope.mobile.data.sync

import com.s1scope.mobile.data.RideRecorderConfig
import com.s1scope.mobile.data.RideSample
import com.s1scope.mobile.data.RideSummaryAccumulator
import com.s1scope.mobile.data.RideSummaryStats

/**
 * One stored relay record as the history detail shows it.
 *
 * The ledger keeps the flattened speed/battery/voltage/odometer next to the
 * canonical payload. [recordedAt] is the record's wall clock and may be 0 or
 * absurd for records written before the scooter clock was set; see
 * [SyncedTimestamps] for the rule that decides whether it is usable.
 */
data class SyncedSample(
    val sequence: Long,
    val recordedAt: Long,
    val speedKmh: Double? = null,
    val batteryPercent: Double? = null,
    val packVoltage: Double? = null,
    val odometerKm: Double? = null,
) {
    /**
     * The shape [RideSummaryAccumulator] consumes. Motor current and vehicle
     * state are not stored for relay records; the odometer is, when the node
     * sampled it into the payload.
     */
    fun toRideSample(): RideSample = RideSample(
        recordedAt = recordedAt,
        speedKmh = speedKmh,
        batteryPercent = batteryPercent,
        packVoltage = packVoltage,
        motorCurrent = null,
        odometerKm = odometerKm,
        charging = null,
        vehicleState = null,
        faultCount = 0,
    )
}

/**
 * Which wall-clock timestamps may be used for duration and grouping.
 *
 * A record's `wall_ms` is written by the node. Before the scooter clock has
 * been set it is `0` (or a tiny uptime-based value), and a wrongly set clock
 * can put it far in the future. Using such a value to span a ride is what made
 * a synced duration read as decades.
 *
 * The rule: a timestamp is usable only when
 *
 * - it is at or after [MIN_PLAUSIBLE_WALL_MS] (2020-01-01T00:00:00Z), so a
 *   never-set clock and pre-GPS epoch values are rejected, and
 * - it is not more than [MAX_CLOCK_SKEW_MS] in the future of the phone's
 *   clock, so a garbage far-future value cannot stretch a duration either.
 *
 * An unusable timestamp is not thrown away: the record still counts as a
 * sample and its speed, battery, voltage and odometer are kept. It simply
 * never extends a duration, never starts an idle split, and never feeds the
 * distance accumulation (which needs a plausible elapsed time).
 */
object SyncedTimestamps {
    /** 2020-01-01T00:00:00Z: safely after any unset-clock value. */
    val MIN_PLAUSIBLE_WALL_MS: Long = 1_577_836_800_000L

    /** Tolerated lead of the scooter clock over the phone clock. */
    const val MAX_CLOCK_SKEW_MS: Long = 86_400_000L

    fun isPlausible(wallMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean =
        wallMs >= MIN_PLAUSIBLE_WALL_MS && wallMs <= nowMs + MAX_CLOCK_SKEW_MS
}

/**
 * Tunables for splitting the synced stream into ride-like groups.
 *
 * The defaults deliberately reuse the local recorder's constants instead of
 * inventing new magic numbers: a synced group ends on the same idle window
 * that ends a locally recorded ride, and motion is judged with the same
 * moving-speed threshold.
 */
data class SyncedSegmentationConfig(
    /** Same idle window that ends a locally recorded ride. */
    val idleTimeoutMs: Long = RideRecorderConfig().idleTimeoutMs,
    /** Same speed that proves motion in the local recorder. */
    val movingSpeedKmh: Double = RideRecorderConfig().movingSpeedKmh,
    /** Samples kept per group for the collapsible list; the rest are summarised. */
    val maxPreviewSamples: Int = DEFAULT_MAX_PREVIEW_SAMPLES,
    /**
     * The phone's clock when the stream is read, used to reject far-future
     * timestamps. Tests pass a fixed value so the rule is deterministic.
     */
    val nowMs: Long = System.currentTimeMillis(),
) {
    companion object {
        /**
         * Bounds the memory a backlog can cost: a group keeps at most this
         * many samples for its expandable list, while [RideSummaryStats]
         * still covers every record.
         */
        const val DEFAULT_MAX_PREVIEW_SAMPLES = 200
    }
}

/**
 * One ride-like group of contiguous synced records.
 *
 * [stats] is computed by the same [RideSummaryAccumulator] the local ride
 * detail uses, over every record in the group. [previewSamples] is capped by
 * [SyncedSegmentationConfig.maxPreviewSamples] so a long group does not keep
 * its whole stream in memory.
 *
 * [startedAt]/[endedAt] are the earliest/latest *usable* wall timestamps
 * ([SyncedTimestamps]); both are null when no record of the group had one, and
 * the UI then says the time was not recorded instead of showing 1970.
 * [untimedSampleCount] is how many records were kept despite an unusable
 * timestamp, so the summary can be honest about what it could not time.
 */
data class SyncedRideGroup(
    val index: Int,
    val firstSequence: Long,
    val lastSequence: Long,
    val startedAt: Long?,
    val endedAt: Long?,
    val sampleCount: Int,
    val movingSampleCount: Int,
    val stats: RideSummaryStats,
    val previewSamples: List<SyncedSample>,
    val previewTruncated: Boolean,
    /** Advisory relay gaps crossed just before this group. */
    val precedingGaps: List<SyncGap> = emptyList(),
    /** Records whose wall clock was unusable for duration and grouping. */
    val untimedSampleCount: Int = 0,
)

/** Everything a finished segmentation produced. */
data class SyncedSegments(
    val groups: List<SyncedRideGroup> = emptyList(),
    /** Gaps at or after the last record; there is no group to attach them to. */
    val trailingGaps: List<SyncGap> = emptyList(),
)

/**
 * Splits the relay stream of one scooter into ride-like groups.
 *
 * The stream is offered in ascending sequence order (the ledger's order). A new
 * group starts before a record when any of these hold:
 *
 * - an advisory relay [SyncGap] lies between the previous and this sequence
 *   (the gap is shown as a marker on the new group),
 * - the sequence is not contiguous (`prev + 1`), even without a gap notice,
 * - the wall-clock distance from the previous usable timestamp is longer than
 *   [SyncedSegmentationConfig.idleTimeoutMs] in either direction (a gap, or a
 *   clock that was set/corrected mid-stream: a backwards jump must not turn
 *   into a multi-year span),
 * - motion resumes after at least [SyncedSegmentationConfig.idleTimeoutMs]
 *   without motion. This mirrors the local recorder: a ride lives while the
 *   scooter moves and ends after the same idle window.
 *
 * Only timestamps accepted by [SyncedTimestamps] take part in the time rules
 * and in [SyncedRideGroup.startedAt]/[SyncedRideGroup.endedAt]: a record with an
 * unset clock still counts as a sample but can neither open an idle split nor
 * stretch a duration. Sequence holes are independent of the clock, so they
 * always split.
 *
 * Memory is bounded: only the current group's accumulator and a capped sample
 * preview are retained, never the whole backlog.
 */
class SyncedRideSegmenter(
    private val config: SyncedSegmentationConfig = SyncedSegmentationConfig(),
    private val packCapacityWh: Double? = null,
    gaps: List<SyncGap> = emptyList(),
) {
    private val gaps = gaps.sortedWith(compareBy({ it.firstSequence }, { it.lastSequence }))
    private val consumedGaps = HashSet<Int>()
    private val pendingGaps = mutableListOf<SyncGap>()
    private val groups = mutableListOf<SyncedRideGroup>()

    private var accumulator: RideSummaryAccumulator? = null
    private var preview = mutableListOf<SyncedSample>()
    private var firstSequence = 0L
    private var lastSequence = 0L
    private var startedAt: Long? = null
    private var endedAt: Long? = null
    private var sampleCount = 0
    private var movingCount = 0
    private var untimedCount = 0
    private var lastTimedAt: Long? = null
    private var lastMovingAt: Long? = null

    /** Feeds one record; records out of sequence order are the caller's bug. */
    fun offer(sample: SyncedSample) {
        if (accumulator == null) {
            collectGapsBefore(sample.sequence)
        } else {
            val crossed = crossedGaps(sample.sequence)
            val at = timedAt(sample)
            // A record without a usable clock cannot say how long the stream
            // was idle, so it neither creates nor hides a time split. The next
            // timed record compares against the last timed one.
            val timeGap = if (at != null && lastTimedAt != null) at - lastTimedAt!! else null
            // Either direction: a forward gap is an idle period, a backwards
            // one is a clock correction (the span would otherwise be huge).
            val clockJump = timeGap != null &&
                (timeGap > config.idleTimeoutMs || timeGap < -config.idleTimeoutMs)
            val motionRestart = at != null && isMoving(sample) &&
                lastMovingAt?.let { at - it >= config.idleTimeoutMs } == true
            val sequenceHole = sample.sequence > lastSequence + 1
            if (crossed.isNotEmpty() ||
                sequenceHole ||
                clockJump ||
                motionRestart
            ) {
                flush()
                pendingGaps += crossed
            }
        }
        if (accumulator == null) start(sample) else append(sample)
    }

    fun finish(): SyncedSegments {
        flush()
        val trailing = pendingGaps.toList() + gaps.filterIndexed { index, _ ->
            index !in consumedGaps
        }
        pendingGaps.clear()
        consumedGaps += gaps.indices
        return SyncedSegments(groups.toList(), trailing)
    }

    private fun start(sample: SyncedSample) {
        accumulator = RideSummaryAccumulator(packCapacityWh)
        preview = mutableListOf()
        firstSequence = sample.sequence
        lastSequence = sample.sequence
        startedAt = null
        endedAt = null
        sampleCount = 0
        movingCount = 0
        untimedCount = 0
        lastTimedAt = null
        lastMovingAt = null
        append(sample)
    }

    private fun append(sample: SyncedSample) {
        val target = accumulator ?: return
        val at = timedAt(sample)
        target.add(
            recordedAt = sample.recordedAt,
            speedKmh = sample.speedKmh,
            batteryPercent = sample.batteryPercent,
            odometerKm = sample.odometerKm,
            packVoltage = sample.packVoltage,
            timed = at != null,
        )
        sampleCount++
        lastSequence = sample.sequence
        if (at == null) {
            untimedCount++
        } else {
            startedAt = minOf(startedAt ?: at, at)
            endedAt = maxOf(endedAt ?: at, at)
            lastTimedAt = maxOf(lastTimedAt ?: at, at)
            if (isMoving(sample)) lastMovingAt = maxOf(lastMovingAt ?: at, at)
        }
        if (isMoving(sample)) movingCount++
        if (preview.size < config.maxPreviewSamples) preview += sample
    }

    private fun flush() {
        val target = accumulator ?: return
        groups += SyncedRideGroup(
            index = groups.size,
            firstSequence = firstSequence,
            lastSequence = lastSequence,
            startedAt = startedAt,
            endedAt = endedAt,
            sampleCount = sampleCount,
            movingSampleCount = movingCount,
            stats = target.result(),
            previewSamples = preview.toList(),
            previewTruncated = sampleCount > preview.size,
            precedingGaps = pendingGaps.toList(),
            untimedSampleCount = untimedCount,
        )
        pendingGaps.clear()
        accumulator = null
        preview = mutableListOf()
    }

    /** Gaps that start before [sequence] and have not been attached yet. */
    private fun collectGapsBefore(sequence: Long) {
        gaps.forEachIndexed { index, gap ->
            if (index !in consumedGaps && gap.firstSequence <= sequence) {
                consumedGaps += index
                pendingGaps += gap
            }
        }
    }

    /** Gaps strictly between the previous sequence and [sequence]. */
    private fun crossedGaps(sequence: Long): List<SyncGap> =
        gaps.mapIndexedNotNull { index, gap ->
            val crossed = index !in consumedGaps &&
                gap.lastSequence > lastSequence &&
                gap.firstSequence < sequence
            if (crossed) {
                consumedGaps += index
                gap
            } else {
                null
            }
        }

    private fun isMoving(sample: SyncedSample): Boolean =
        sample.speedKmh != null && sample.speedKmh >= config.movingSpeedKmh

    /** The record's wall clock when it is usable, else null (see [SyncedTimestamps]). */
    private fun timedAt(sample: SyncedSample): Long? =
        sample.recordedAt.takeIf { SyncedTimestamps.isPlausible(it, config.nowMs) }
}

/**
 * Bounds for reading a synced backlog. The query is cursor based (ascending
 * sequence), so a huge history is streamed page by page instead of being
 * materialised as one list.
 */
object SyncedHistoryPaging {
    const val PAGE_SIZE = 500

    /** Hard ceiling for one detail view; the UI says when it was reached. */
    const val MAX_RECORDS = 100_000

    /** Whether another page should be read after [received] rows ([loaded] so far). */
    fun hasMore(received: Int, loaded: Int): Boolean = received >= PAGE_SIZE && loaded < MAX_RECORDS

    /** Cursor for the next ascending page, or null for an empty one. */
    fun nextAfter(page: List<SyncedSample>): Long? = page.lastOrNull()?.sequence
}
