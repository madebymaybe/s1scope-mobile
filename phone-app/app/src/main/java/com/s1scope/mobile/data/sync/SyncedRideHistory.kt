package com.s1scope.mobile.data.sync

import com.s1scope.mobile.data.RideRecorderConfig
import com.s1scope.mobile.data.RideSample
import com.s1scope.mobile.data.RideSummaryAccumulator
import com.s1scope.mobile.data.RideSummaryStats
import com.s1scope.mobile.data.RideTrail
import com.s1scope.mobile.data.TrailPoint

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
    /** Validated GPS fix of this record (both null when it had none). */
    val latitudeDeg: Double? = null,
    val longitudeDeg: Double? = null,
    /**
     * Coulomb-counting inputs of this record (see `SyncedRecord`): pack
     * current (+ charging / − discharging), charger output current/voltage
     * and pack temperature. Null when the delta-encoded payload did not
     * carry the field on this record; the battery estimator forward-fills.
     */
    val batteryCurrentA: Double? = null,
    val chargingCurrentA: Double? = null,
    val chargingVoltageV: Double? = null,
    val packTemperatureC: Double? = null,
) {
    /**
     * The shape [RideSummaryAccumulator] consumes. Motor current and vehicle
     * state are not stored for relay records; the odometer is, when the node
     * sampled it into the payload. Coordinates are carried through (as a
     * validated pair) so a synced sample and a local sample are
     * interchangeable for trail extraction.
     */
    fun toRideSample(): RideSample {
        val fix = RideTrail.validPoint(latitudeDeg, longitudeDeg)
        return RideSample(
            recordedAt = recordedAt,
            speedKmh = speedKmh,
            batteryPercent = batteryPercent,
            packVoltage = packVoltage,
            motorCurrent = null,
            odometerKm = odometerKm,
            charging = null,
            vehicleState = null,
            faultCount = 0,
            latitudeDeg = fix?.latitude,
            longitudeDeg = fix?.longitude,
        )
    }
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
 * A group is a *ride*: it runs by sequence from its first moving sample
 * (speed at least [SyncedSegmentationConfig.movingSpeedKmh]) through its last
 * moving sample, and [stats] is computed by the same
 * [RideSummaryAccumulator] the local ride detail uses, over exactly those
 * trimmed records. Parked records before the first moving sample or after
 * the last one are not part of the group at all; a short stop in between
 * kept only because motion resumed within the idle window is. Duration is
 * therefore the span of usable timestamps in the trimmed group (for a fully
 * timed ride, first-moving to last-moving), distance comes from the odometer
 * inside the group only, and the battery delta is first-to-last valid
 * reading inside the group. [previewSamples] is capped by
 * [SyncedSegmentationConfig.maxPreviewSamples] so a long group does not keep
 * its whole stream in memory.
 *
 * [startedAt]/[endedAt] are the earliest/latest *usable* wall timestamps
 * ([SyncedTimestamps]) among the trimmed records; both are null when no
 * record of the group had one, and the UI then says the time was not recorded
 * instead of showing 1970. An untimed first/last moving sample still starts
 * or ends the group by sequence but contributes no timestamp, as before.
 * [untimedSampleCount] is how many trimmed records were kept despite an
 * unusable timestamp, so the summary can be honest about what it could not
 * time. Groups with no moving sample are never created, so
 * [movingSampleCount] is always at least one.
 *
 * [trailPoints] is the ride's GPS trail over exactly the trimmed records:
 * valid fixes in recorded order with consecutive duplicates removed (see
 * `RideTrail`), collected while segmenting rather than derived from
 * [previewSamples] at display time, because the preview is capped — deriving
 * the trail from it would truncate a long ride and put its end marker at the
 * last *previewed* sample instead of the last moving one. Unlike the
 * preview it is not capped (the 100k-record paging ceiling bounds it), and
 * parked records trimmed from either end contribute nothing, while a short
 * interior stop that was committed keeps its point.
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
    /** Valid fixes of the trimmed records, in order (see the class doc). */
    val trailPoints: List<TrailPoint> = emptyList(),
)

/** Everything a finished segmentation produced. */
data class SyncedSegments(
    val groups: List<SyncedRideGroup> = emptyList(),
    /**
     * Gaps no following ride group could take: at/after the last record, or
     * crossed before dropped idle records with no later motion.
     */
    val trailingGaps: List<SyncGap> = emptyList(),
)

/**
 * Splits the relay stream of one scooter into motion-trimmed ride groups.
 *
 * The stream is offered in ascending sequence order (the ledger's order) and
 * is mostly parked records, so segmentation is motion-centric, mirroring the
 * local recorder which only starts a ride when the scooter actually moves:
 *
 * - While *seeking* motion, non-moving records are dropped. A group starts
 *   at the first moving sample (speed at least
 *   [SyncedSegmentationConfig.movingSpeedKmh]) after an idle period, never at
 *   the parked records preceding it, so hours of parked samples cannot
 *   become a ride's preamble, battery start or odometer start.
 * - While *in a ride*, non-moving records after the last moving sample are
 *   held as a pending tail instead of being committed. If motion resumes
 *   before [SyncedSegmentationConfig.idleTimeoutMs] has elapsed since the
 *   last timed moving sample, the tail was a genuine short stop and is
 *   committed as interior samples of the same ride. Otherwise the ride ended
 *   at its last moving sample: the tail (and, at end of stream, any tail
 *   still pending) is discarded, so trailing parked records never extend
 *   duration, distance or battery delta. This means a synced ride's duration
 *   is first-moving to last-moving over usable timestamps, which may differ
 *   from a local ride's by at most the local recorder's stopped tail; the
 *   idle window itself is the same.
 *
 * A boundary split is still forced, as before, by any of:
 *
 * - an advisory relay [SyncGap] between the previous and this sequence
 *   (the gap is shown as a marker on the next group),
 * - a non-contiguous sequence (`prev + 1`), even without a gap notice,
 * - a wall-clock step from the previous usable timestamp longer than
 *   [SyncedSegmentationConfig.idleTimeoutMs] in either direction (a gap, or a
 *   clock that was set/corrected mid-stream: a backwards jump must not turn
 *   into a multi-year span),
 * - motion resuming at/after the idle window since the last timed moving
 *   sample, or a timed record reaching that window without motion, which
 *   ends the previous ride at its last moving sample.
 *
 * Boundaries are tracked against the previous *offered* record, dropped or
 * not, so a boundary that lands on an idle record ends the current ride,
 * remembers any relay gap for the next group, and the next group starts at
 * the next moving sample after it — not at the idle records in between.
 *
 * Only timestamps accepted by [SyncedTimestamps] take part in the time rules,
 * expiry and duration/distance stats, and in
 * [SyncedRideGroup.startedAt]/[SyncedRideGroup.endedAt]: an untimed record
 * can neither create a time split nor prove the idle window elapsed. Speed
 * is unaffected by the clock, though: an untimed moving sample still starts
 * or continues a ride and an untimed non-moving sample is a pending tail
 * (committed only if motion resumes without a known expiry or boundary in
 * between), exactly as untimed samples still counted towards
 * battery/voltage/max-speed before. Sequence holes are independent of the
 * clock, so they always split.
 *
 * Memory is bounded: only the current group's accumulator, a capped sample
 * preview and a capped pending tail (`MAX_PENDING_TAIL_SAMPLES`; only the
 * newest pending samples are kept if an untimed or abnormally dense stream
 * exceeds it, the oldest are discarded) are retained, never the whole
 * backlog. For a normally timed stream the pending tail is also bounded in
 * time by the idle window itself.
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

    /** Valid fixes of committed samples only; see [SyncedRideGroup.trailPoints]. */
    private var trail = mutableListOf<TrailPoint>()
    private var firstSequence = 0L
    private var lastSequence = 0L
    private var startedAt: Long? = null
    private var endedAt: Long? = null
    private var sampleCount = 0
    private var movingCount = 0
    private var untimedCount = 0
    private var lastMovingAt: Long? = null

    /**
     * Previous *offered* record, kept whether it was committed to a ride or
     * dropped as parked. Boundary detection (sequence holes, relay gaps,
     * clock steps) is against this, so a boundary landing on a dropped idle
     * record is still honoured by the next moving one.
     */
    private var prevSequence: Long? = null

    /** Last usable timestamp offered, in sequence order; untimed records never move it. */
    private var lastTimedSeenAt: Long? = null

    /**
     * Non-moving records after the last moving sample of the open ride.
     * Committed only if motion resumes before the ride expires or a boundary
     * intervenes; otherwise discarded by [flush], trimming the ride to its
     * last moving sample.
     */
    private val pendingTail = ArrayDeque<SyncedSample>()

    /** Feeds one record; records out of sequence order are the caller's bug. */
    fun offer(sample: SyncedSample) {
        val at = timedAt(sample)
        val moving = isMoving(sample)
        val crossed = crossedGaps(sample.sequence)
        val sequenceHole = prevSequence?.let { sample.sequence > it + 1 } == true
        // A record without a usable clock cannot say how long the stream
        // was idle, so it neither creates nor hides a time split. The next
        // timed record compares against the last timed one offered.
        val timeGap = if (at != null && lastTimedSeenAt != null) at - lastTimedSeenAt!! else null
        // Either direction: a forward gap is an idle period, a backwards
        // one is a clock correction (the span would otherwise be huge).
        val clockJump = timeGap != null &&
            (timeGap > config.idleTimeoutMs || timeGap < -config.idleTimeoutMs)
        val boundary = crossed.isNotEmpty() || sequenceHole || clockJump
        // Expiry needs both a usable clock and a timed moving sample to
        // measure from; either missing means "not known to have expired".
        val expired = at != null &&
            lastMovingAt?.let { at - it >= config.idleTimeoutMs } == true

        if (accumulator == null) {
            // Seeking motion: parked records are dropped, never a ride.
            pendingGaps += crossed
            if (moving) start(sample)
        } else if (boundary) {
            // End the open ride at its last moving sample. If this record
            // is idle it is dropped too, and the split only takes effect at
            // the next moving record; crossed gaps are remembered for it.
            flush()
            pendingGaps += crossed
            if (moving) start(sample)
        } else if (moving) {
            if (expired) {
                // Motion after the idle window: previous ride ended at its
                // last moving sample (pending tail discarded by flush).
                flush()
                start(sample)
            } else {
                // Motion within the window: the pending tail was a short
                // stop, so it becomes interior samples of this ride.
                commitPendingTail()
                append(sample)
            }
        } else if (expired) {
            // A timed record at/after the idle window with no motion: the
            // ride ended at its last moving sample. This record and the
            // pending tail are trailing parked records and are dropped.
            flush()
        } else {
            pendingTail.addLast(sample)
            while (pendingTail.size > MAX_PENDING_TAIL_SAMPLES) {
                pendingTail.removeFirst()
            }
        }

        prevSequence = sample.sequence
        if (at != null) lastTimedSeenAt = at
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
        trail = mutableListOf()
        pendingTail.clear()
        firstSequence = sample.sequence
        lastSequence = sample.sequence
        startedAt = null
        endedAt = null
        sampleCount = 0
        movingCount = 0
        untimedCount = 0
        lastMovingAt = null
        append(sample)
    }

    /** Commits held non-moving records, in order, as interior ride samples. */
    private fun commitPendingTail() {
        while (pendingTail.isNotEmpty()) {
            append(pendingTail.removeFirst())
        }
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
            if (isMoving(sample)) lastMovingAt = maxOf(lastMovingAt ?: at, at)
        }
        if (isMoving(sample)) movingCount++
        if (preview.size < config.maxPreviewSamples) preview += sample
        // Only committed samples reach this point (append is never called
        // for dropped parked records or a discarded pending tail), so the
        // trail is trimmed exactly like the stats. Invalid fixes are
        // dropped and consecutive duplicates collapsed, matching RideTrail.
        val point = RideTrail.validPoint(sample.latitudeDeg, sample.longitudeDeg)
        if (point != null && trail.lastOrNull() != point) trail += point
    }

    private fun flush() {
        // A pending tail is trailing idle after the last moving sample:
        // discarding it is what trims the ride to first..last moving.
        pendingTail.clear()
        val target = accumulator ?: return
        if (movingCount > 0) {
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
                trailPoints = trail.toList(),
            )
            pendingGaps.clear()
        }
        // movingCount == 0 cannot happen (a group only starts on a moving
        // sample); if it ever did, pendingGaps are kept for the next group
        // and no no-motion group is presented as a ride.
        accumulator = null
        preview = mutableListOf()
        trail = mutableListOf()
        lastMovingAt = null
    }

    /**
     * Gaps crossed reaching [sequence]. For the very first record offered,
     * gaps starting at or before it are leading and crossed immediately;
     * afterwards a gap is crossed when it lies strictly between the previous
     * offered sequence (committed or dropped) and this one.
     */
    private fun crossedGaps(sequence: Long): List<SyncGap> =
        gaps.mapIndexedNotNull { index, gap ->
            val previous = prevSequence
            val crossed = index !in consumedGaps &&
                if (previous == null) {
                    gap.firstSequence <= sequence
                } else {
                    gap.lastSequence > previous && gap.firstSequence < sequence
                }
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

    companion object {
        /**
         * Bound on held trailing-idle samples. A timed tail expires with the
         * idle window long before this in a normally sampled stream; the cap
         * only bites for untimed or abnormally dense streams, where the
         * oldest held samples (never the moving ones, which are committed
         * immediately) are discarded to keep memory bounded.
         */
        const val MAX_PENDING_TAIL_SAMPLES = 512
    }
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

    /**
     * Cursor to start a capped detail read at, so a backlog larger than
     * [maxRecords] shows the **newest** records instead of the oldest:
     * `Long.MIN_VALUE` (read from the start) when the whole backlog fits or
     * the starting sequence is unknown, otherwise one before
     * [firstNewestSequence] (the sequence at ascending offset
     * `total - maxRecords`).
     */
    fun windowStartAfter(total: Int, maxRecords: Int, firstNewestSequence: Long?): Long {
        if (total <= maxRecords) return Long.MIN_VALUE
        val first = firstNewestSequence ?: return Long.MIN_VALUE
        return if (first == Long.MIN_VALUE) Long.MIN_VALUE else first - 1
    }
}
