package com.s1scope.mobile.data.sync

import com.s1scope.mobile.data.EfficiencyHint
import com.s1scope.mobile.data.RideSummaryStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests of synced-record mapping, segmentation and summarising. */
class SyncedRideHistoryTest {

    private fun sample(
        sequence: Long,
        at: Long,
        speed: Double? = null,
        battery: Double? = null,
        voltage: Double? = null,
    ) = SyncedSample(
        sequence = sequence,
        recordedAt = at,
        speedKmh = speed,
        batteryPercent = battery,
        packVoltage = voltage,
    )

    private fun gap(first: Long, last: Long, reason: String = "relay_ttl_expired") =
        SyncGap(
            scooterIdHex = "aabb",
            firstSequence = first,
            lastSequence = last,
            reason = reason,
            receivedAt = 0,
        )

    private fun segment(
        samples: List<SyncedSample>,
        gaps: List<SyncGap> = emptyList(),
        config: SyncedSegmentationConfig = SyncedSegmentationConfig(),
        packCapacityWh: Double? = null,
    ): SyncedSegments {
        val segmenter = SyncedRideSegmenter(config, packCapacityWh, gaps)
        samples.forEach(segmenter::offer)
        return segmenter.finish()
    }

    // --- mapping ---------------------------------------------------------

    @Test
    fun `synced record maps to the accumulator sample shape`() {
        val ride = sample(7, 1_000, speed = 12.5, battery = 80.0, voltage = 57.2).toRideSample()

        assertEquals(1_000L, ride.recordedAt)
        assertEquals(12.5, ride.speedKmh!!, 0.0)
        assertEquals(80.0, ride.batteryPercent!!, 0.0)
        assertEquals(57.2, ride.packVoltage!!, 1e-9)
        // Relay records carry no odometer, motor current or vehicle state.
        assertNull(ride.odometerKm)
        assertNull(ride.motorCurrent)
        assertNull(ride.charging)
        assertNull(ride.vehicleState)
        assertEquals(0, ride.faultCount)
    }

    // --- segmentation ----------------------------------------------------

    @Test
    fun `empty stream yields no groups`() {
        val result = segment(emptyList())

        assertTrue(result.groups.isEmpty())
        assertTrue(result.trailingGaps.isEmpty())
    }

    @Test
    fun `a single record is one zero-length group`() {
        val result = segment(listOf(sample(1, 5_000, speed = 9.0, battery = 77.0)))

        assertEquals(1, result.groups.size)
        val group = result.groups.single()
        assertEquals(1L, group.firstSequence)
        assertEquals(1L, group.lastSequence)
        assertEquals(5_000L, group.startedAt)
        assertEquals(5_000L, group.endedAt)
        assertEquals(1, group.sampleCount)
        assertEquals(1, group.movingSampleCount)
        assertEquals(1, group.previewSamples.size)
        assertFalse(group.previewTruncated)
        assertEquals(0L, group.stats.durationMs)
        assertEquals(9.0, group.stats.maxSpeedKmh!!, 0.0)
        assertEquals(77.0, group.stats.batteryStartPercent!!, 0.0)
    }

    @Test
    fun `a wall-clock gap longer than the idle window starts a new group`() {
        val idle = SyncedSegmentationConfig().idleTimeoutMs
        val result = segment(
            listOf(
                sample(1, 0, speed = 10.0),
                sample(2, 10_000, speed = 10.0),
                sample(3, 10_000 + idle + 1, speed = 10.0),
            ),
        )

        assertEquals(2, result.groups.size)
        assertEquals(listOf(1L, 2L), result.groups[0].previewSamples.map { it.sequence })
        assertEquals(listOf(3L), result.groups[1].previewSamples.map { it.sequence })
    }

    @Test
    fun `a sequence hole breaks the group even without a gap notice`() {
        val result = segment(
            listOf(
                sample(1, 0, speed = 10.0),
                sample(2, 5_000, speed = 10.0),
                sample(5, 10_000, speed = 10.0),
            ),
        )

        assertEquals(2, result.groups.size)
        assertTrue(result.groups[1].precedingGaps.isEmpty())
    }

    @Test
    fun `a relay gap breaks the group and becomes a marker on the next one`() {
        val relayGap = gap(3, 4)
        val result = segment(
            samples = listOf(
                sample(1, 0, speed = 10.0),
                sample(2, 5_000, speed = 10.0),
                sample(5, 10_000, speed = 10.0),
            ),
            gaps = listOf(relayGap),
        )

        assertEquals(2, result.groups.size)
        assertEquals(listOf(relayGap), result.groups[1].precedingGaps)
        assertTrue(result.trailingGaps.isEmpty())
    }

    @Test
    fun `motion resuming after the idle window starts a new group`() {
        val idle = SyncedSegmentationConfig().idleTimeoutMs
        // Frequent samples, so only the motion rule can split: moving, then
        // parked samples every 30 s, then moving again after the idle window.
        val samples = buildList {
            add(sample(1, 0, speed = 10.0))
            var at = 30_000L
            while (at <= idle) {
                add(sample(1 + at / 30_000, at, speed = 0.0))
                at += 30_000
            }
            add(sample(100, idle + 30_000, speed = 10.0))
        }

        val result = segment(samples)

        assertEquals(2, result.groups.size)
        assertEquals(0.0, result.groups[0].previewSamples.last().speedKmh!!, 0.0)
        assertEquals(10.0, result.groups[1].stats.maxSpeedKmh!!, 0.0)
    }

    @Test
    fun `leading and trailing gaps are kept as markers`() {
        val leading = gap(0, 0)
        val trailing = gap(10, 12)
        val result = segment(
            samples = listOf(sample(1, 0, speed = 5.0), sample(2, 5_000, speed = 5.0)),
            gaps = listOf(leading, trailing),
        )

        assertEquals(listOf(leading), result.groups.single().precedingGaps)
        assertEquals(listOf(trailing), result.trailingGaps)
    }

    // --- summary ---------------------------------------------------------

    @Test
    fun `group summary is the same accumulator computation as a local ride`() {
        val samples = listOf(
            sample(1, 0, speed = 10.0, battery = 90.0, voltage = 58.0),
            sample(2, 60_000, speed = 20.0, battery = 85.0, voltage = 57.0),
            sample(3, 120_000, speed = 5.0, battery = 80.0, voltage = 56.0),
        )

        val stats = segment(samples).groups.single().stats
        val local = RideSummaryStats.compute(samples.map { it.toRideSample() })

        assertEquals(local, stats)
        assertEquals(120_000L, stats.durationMs)
        assertEquals(20.0, stats.maxSpeedKmh!!, 0.0)
        assertEquals(90.0, stats.batteryStartPercent!!, 0.0)
        assertEquals(80.0, stats.batteryEndPercent!!, 0.0)
        assertEquals(10.0, stats.batteryDeltaPercent!!, 0.0)
        assertEquals(57.0, stats.averagePackVoltage!!, 1e-9)
        assertEquals(3, stats.sampleCount)
        // No odometer in relay records: no distance, average speed or efficiency.
        assertEquals(0.0, stats.distanceKm, 0.0)
        assertNull(stats.averageSpeedKmh)
        assertNull(stats.percentPerKm)
        assertEquals(EfficiencyHint.NO_DISTANCE, stats.efficiencyHint())
    }

    @Test
    fun `a configured capacity reaches the group summary`() {
        val stats = segment(
            samples = listOf(sample(1, 0, speed = 10.0, battery = 90.0)),
            packCapacityWh = 1_000.0,
        ).groups.single().stats

        assertEquals(1_000.0, stats.packCapacityWh!!, 0.0)
    }

    // --- limits / paging -------------------------------------------------

    @Test
    fun `the sample preview is capped while the summary covers every record`() {
        val samples = (1..10).map { sample(it.toLong(), it * 1_000L, speed = 12.0, battery = 80.0) }
        val group = segment(
            samples,
            config = SyncedSegmentationConfig(maxPreviewSamples = 4),
        ).groups.single()

        assertEquals(10, group.sampleCount)
        assertEquals(4, group.previewSamples.size)
        assertTrue(group.previewTruncated)
        assertEquals(10, group.stats.sampleCount)
    }

    @Test
    fun `paging stops on a short page or at the record ceiling`() {
        assertTrue(SyncedHistoryPaging.hasMore(SyncedHistoryPaging.PAGE_SIZE, loaded = 0))
        assertFalse(SyncedHistoryPaging.hasMore(SyncedHistoryPaging.PAGE_SIZE - 1, loaded = 0))
        assertFalse(
            SyncedHistoryPaging.hasMore(
                SyncedHistoryPaging.PAGE_SIZE,
                loaded = SyncedHistoryPaging.MAX_RECORDS,
            ),
        )
    }

    @Test
    fun `the next page cursor is the last sequence`() {
        val page = listOf(sample(4, 0), sample(9, 1))
        assertEquals(9L, SyncedHistoryPaging.nextAfter(page))
        assertNull(SyncedHistoryPaging.nextAfter(emptyList()))
    }
}
