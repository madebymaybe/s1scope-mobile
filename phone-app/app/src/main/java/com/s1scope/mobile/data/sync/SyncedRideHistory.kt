package com.s1scope.mobile.data.sync

import com.s1scope.mobile.data.RideRecorderConfig
import com.s1scope.mobile.data.RideSample
import com.s1scope.mobile.data.RideSummaryAccumulator
import com.s1scope.mobile.data.RideSummaryStats

/**
 * One stored relay record as the history detail shows it.
 *
 * The ledger keeps the flattened speed/battery/voltage next to the canonical
 * payload; there is no odometer column, which is why a synced summary can
 * never claim a distance.
 */
data class SyncedSample(
    val sequence: Long,
    val recordedAt: Long,
    val speedKmh: Double? = null,
    val batteryPercent: Double? = null,
    val packVoltage: Double? = null,
) {
    /**
     * The shape [RideSummaryAccumulator] consumes. Odometer and motor current
     * are not stored for relay records, so they stay null: distance and
     * efficiency are then honestly unavailable instead of a fake zero.
     */
    fun toRideSample(): RideSample = RideSample(
        recordedAt = recordedAt,
        speedKmh = speedKmh,
        batteryPercent = batteryPercent,
        packVoltage = packVoltage,
        motorCurrent = null,
        odometerKm = null,
        charging = null,
        vehicleState = null,
        faultCount = 0,
    )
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
 */
data class SyncedRideGroup(
    val index: Int,
    val firstSequence: Long,
    val lastSequence: Long,
    val startedAt: Long,
    val endedAt: Long,
    val sampleCount: Int,
    val movingSampleCount: Int,
    val stats: RideSummaryStats,
    val previewSamples: List<SyncedSample>,
    val previewTruncated: Boolean,
    /** Advisory relay gaps crossed just before this group. */
    val precedingGaps: List<SyncGap> = emptyList(),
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
 * - the wall-clock distance is longer than [SyncedSegmentationConfig.idleTimeoutMs],
 * - motion resumes after at least [SyncedSegmentationConfig.idleTimeoutMs]
 *   without motion. This mirrors the local recorder: a ride lives while the
 *   scooter moves and ends after the same idle window.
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
    private var startedAt = 0L
    private var endedAt = 0L
    private var sampleCount = 0
    private var movingCount = 0
    private var lastRecordedAt = 0L
    private var lastMovingAt: Long? = null

    /** Feeds one record; records out of sequence order are the caller's bug. */
    fun offer(sample: SyncedSample) {
        if (accumulator == null) {
            collectGapsBefore(sample.sequence)
        } else {
            val crossed = crossedGaps(sample.sequence)
            val timeGap = sample.recordedAt - lastRecordedAt
            val motionRestart = isMoving(sample) &&
                lastMovingAt?.let { sample.recordedAt - it >= config.idleTimeoutMs } == true
            val sequenceHole = sample.sequence > lastSequence + 1
            if (crossed.isNotEmpty() ||
                sequenceHole ||
                timeGap > config.idleTimeoutMs ||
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
        startedAt = sample.recordedAt
        endedAt = sample.recordedAt
        sampleCount = 0
        movingCount = 0
        lastRecordedAt = sample.recordedAt
        lastMovingAt = if (isMoving(sample)) sample.recordedAt else null
        append(sample)
    }

    private fun append(sample: SyncedSample) {
        val target = accumulator ?: return
        target.add(sample.toRideSample())
        sampleCount++
        lastSequence = sample.sequence
        startedAt = minOf(startedAt, sample.recordedAt)
        endedAt = maxOf(endedAt, sample.recordedAt)
        lastRecordedAt = maxOf(lastRecordedAt, sample.recordedAt)
        if (isMoving(sample)) {
            movingCount++
            lastMovingAt = maxOf(lastMovingAt ?: sample.recordedAt, sample.recordedAt)
        }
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
