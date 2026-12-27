package com.s1scope.mobile.data.sync

import com.s1scope.mobile.data.EfficiencyHint
import com.s1scope.mobile.data.RideSummaryStats
import com.s1scope.mobile.data.TrailPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** Pure JVM tests of synced-record mapping, segmentation and summarising. */
class SyncedRideHistoryTest {

    // Realistic wall clock: the plausibility rule rejects unset-clock values
    // (0 or 1970), so the synthetic stream uses a real date and "now" is an
    // hour after its start.
    private val base = Instant.parse("2026-12-14T10:00:00Z").toEpochMilli()
    private val now = base + 3_600_000L

    private fun at(offset: Long): Long = base + offset

    private fun sample(
        sequence: Long,
        at: Long,
        speed: Double? = null,
        battery: Double? = null,
        voltage: Double? = null,
        odometer: Double? = null,
        latitude: Double? = null,
        longitude: Double? = null,
    ) = SyncedSample(
        sequence = sequence,
        recordedAt = at,
        speedKmh = speed,
        batteryPercent = battery,
        packVoltage = voltage,
        odometerKm = odometer,
        latitudeDeg = latitude,
        longitudeDeg = longitude,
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
        config: SyncedSegmentationConfig = SyncedSegmentationConfig(nowMs = now),
        packCapacityWh: Double? = null,
    ): SyncedSegments {
        val segmenter = SyncedRideSegmenter(config, packCapacityWh, gaps)
        samples.forEach(segmenter::offer)
        return segmenter.finish()
    }

    // --- mapping ---------------------------------------------------------

    @Test
    fun `synced record maps to the accumulator sample shape`() {
        val ride = sample(
            7,
            at(1_000),
            speed = 12.5,
            battery = 80.0,
            voltage = 57.2,
            odometer = 1234.5,
        ).toRideSample()

        assertEquals(at(1_000), ride.recordedAt)
        assertEquals(12.5, ride.speedKmh!!, 0.0)
        assertEquals(80.0, ride.batteryPercent!!, 0.0)
        assertEquals(57.2, ride.packVoltage!!, 1e-9)
        assertEquals(1234.5, ride.odometerKm!!, 1e-9)
        // Relay records carry no motor current or vehicle state.
        assertNull(ride.motorCurrent)
        assertNull(ride.charging)
        assertNull(ride.vehicleState)
        assertEquals(0, ride.faultCount)
    }

    @Test
    fun `coordinates map through to the ride sample shape`() {
        val ride = sample(
            7,
            at(1_000),
            speed = 12.5,
            latitude = 16.991393,
            longitude = 73.308865,
        ).toRideSample()

        assertEquals(16.991393, ride.latitudeDeg!!, 0.0)
        assertEquals(73.308865, ride.longitudeDeg!!, 0.0)

        // Invalid/partial/no-fix coordinates map to no location, as a pair.
        for ((latitude, longitude) in listOf(
            16.991393 to null,
            null to 73.308865,
            91.0 to 73.308865,
            0.0 to 0.0,
        )) {
            val mapped = sample(8, at(2_000), latitude = latitude, longitude = longitude).toRideSample()
            assertNull("lat=$latitude lon=$longitude", mapped.latitudeDeg)
            assertNull("lat=$latitude lon=$longitude", mapped.longitudeDeg)
        }
    }

    @Test
    fun `segmentation carries coordinates into the trimmed group only`() {
        val result = segment(
            listOf(
                // Parked preamble with its own fix: trimmed away, never a
                // trail point of the ride that follows.
                sample(1, at(0), speed = 0.0, latitude = 10.0, longitude = 10.0),
                sample(2, at(30_000), speed = 10.0, latitude = 11.0, longitude = 11.0),
                // Interior short stop: committed when motion resumes, so
                // its point stays (but consecutive duplicates collapse).
                sample(3, at(60_000), speed = 0.0, latitude = 11.0, longitude = 11.0),
                sample(4, at(90_000), speed = 12.0, latitude = 12.0, longitude = 12.0),
                // No fix on a committed sample: simply no point for it.
                sample(5, at(120_000), speed = 12.0),
                sample(6, at(150_000), speed = 12.0, latitude = 13.0, longitude = 13.0),
                // Trailing pending tail at end of stream: trimmed away.
                sample(7, at(180_000), speed = 0.0, latitude = 14.0, longitude = 14.0),
            ),
        )

        val group = result.groups.single()
        assertEquals(listOf(2L, 3L, 4L, 5L, 6L), group.previewSamples.map { it.sequence })
        // Preview samples themselves carry their coordinates as stored...
        assertEquals(11.0, group.previewSamples[0].latitudeDeg!!, 0.0)
        assertEquals(11.0, group.previewSamples[0].longitudeDeg!!, 0.0)
        // ...including the fix-less committed sample, which stays null.
        assertNull(group.previewSamples[3].latitudeDeg)
        assertNull(group.previewSamples[3].longitudeDeg)
        // ...and the group's trail is exactly the trimmed, deduped path:
        // preamble (10,10) and tail (14,14) excluded, the repeated interior
        // point collapsed, the fix-less sample skipped.
        assertEquals(
            listOf(
                TrailPoint(11.0, 11.0),
                TrailPoint(12.0, 12.0),
                TrailPoint(13.0, 13.0),
            ),
            group.trailPoints,
        )
        assertEquals(listOf(2L, 6L), listOf(group.firstSequence, group.lastSequence))
    }

    @Test
    fun `the group trail covers the whole ride even when the preview is capped`() {
        val samples = (1..6).map { index ->
            sample(
                index.toLong(),
                at(index * 10_000L),
                speed = 15.0,
                latitude = 10.0 + index,
                longitude = 20.0 + index,
            )
        }
        val group = segment(
            samples,
            config = SyncedSegmentationConfig(nowMs = now, maxPreviewSamples = 2),
        ).groups.single()

        // The preview is capped, but the trail (and so the End marker) must
        // reach the last moving sample, not the last previewed one.
        assertEquals(2, group.previewSamples.size)
        assertTrue(group.previewTruncated)
        assertEquals(6, group.trailPoints.size)
        assertEquals(TrailPoint(16.0, 26.0), group.trailPoints.last())
    }

    // --- timestamp rule --------------------------------------------------

    @Test
    fun `an unset or absurd clock is not usable`() {
        assertFalse(SyncedTimestamps.isPlausible(0, now))
        assertFalse(SyncedTimestamps.isPlausible(1_000, now)) // 1970
        assertFalse(SyncedTimestamps.isPlausible(-5_000, now))
        assertFalse(
            "far future",
            SyncedTimestamps.isPlausible(now + 365L * 24 * 3_600_000, now),
        )
        assertTrue(SyncedTimestamps.isPlausible(at(0), now))
        // A scooter clock slightly ahead of the phone is tolerated.
        assertTrue(SyncedTimestamps.isPlausible(now + 60_000, now))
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
        val result = segment(listOf(sample(1, at(5_000), speed = 9.0, battery = 77.0)))

        assertEquals(1, result.groups.size)
        val group = result.groups.single()
        assertEquals(1L, group.firstSequence)
        assertEquals(1L, group.lastSequence)
        assertEquals(at(5_000), group.startedAt)
        assertEquals(at(5_000), group.endedAt)
        assertEquals(1, group.sampleCount)
        assertEquals(1, group.movingSampleCount)
        assertEquals(0, group.untimedSampleCount)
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
                sample(1, at(0), speed = 10.0),
                sample(2, at(10_000), speed = 10.0),
                sample(3, at(10_000) + idle + 1, speed = 10.0),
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
                sample(1, at(0), speed = 10.0),
                sample(2, at(5_000), speed = 10.0),
                sample(5, at(10_000), speed = 10.0),
            ),
        )

        assertEquals(2, result.groups.size)
        assertTrue(result.groups[1].precedingGaps.isEmpty())
    }

    @Test
    fun `a sequence hole splits even when the timestamps are unusable`() {
        val result = segment(
            listOf(
                sample(1, 0, speed = 10.0),
                sample(3, 0, speed = 10.0),
            ),
        )

        assertEquals(2, result.groups.size)
        assertNull(result.groups[0].startedAt)
        assertEquals(1, result.groups[0].untimedSampleCount)
    }

    @Test
    fun `a backwards clock jump splits instead of spanning years`() {
        val result = segment(
            listOf(
                sample(1, at(600_000), speed = 10.0),
                sample(2, at(0), speed = 10.0),
                sample(3, at(30_000), speed = 10.0),
            ),
        )

        assertEquals(2, result.groups.size)
        assertEquals(at(600_000), result.groups[0].startedAt)
        assertEquals(at(0), result.groups[1].startedAt)
        assertEquals(30_000L, result.groups[1].stats.durationMs)
    }

    @Test
    fun `a relay gap breaks the group and becomes a marker on the next one`() {
        val relayGap = gap(3, 4)
        val result = segment(
            samples = listOf(
                sample(1, at(0), speed = 10.0),
                sample(2, at(5_000), speed = 10.0),
                sample(5, at(10_000), speed = 10.0),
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
            add(sample(1, at(0), speed = 10.0))
            var offset = 30_000L
            var sequence = 2L
            while (offset <= idle) {
                add(sample(sequence++, at(offset), speed = 0.0))
                offset += 30_000
            }
            add(sample(sequence, at(idle + 30_000), speed = 10.0))
        }

        val result = segment(samples)

        assertEquals(2, result.groups.size)
        // Trimmed: the parked samples after the only moving sample are a
        // trailing tail, not part of the first ride, so it ends at seq 1.
        assertEquals(1, result.groups[0].sampleCount)
        assertEquals(listOf(1L), result.groups[0].previewSamples.map { it.sequence })
        assertEquals(at(0), result.groups[0].endedAt)
        assertEquals(0L, result.groups[0].stats.durationMs)
        assertEquals(10.0, result.groups[1].stats.maxSpeedKmh!!, 0.0)
        assertEquals(at(idle + 30_000), result.groups[1].startedAt)
    }

    // --- motion trimming: parked records around a ride -------------------
    // Regression for the reported bug: the stream is continuous parked
    // records every ~5 s, and the old segmenter started a group at the
    // first record after a split even when idle, so one group swallowed
    // hours of parked records (and a whole second ride) around the real
    // moving cluster.

    @Test
    fun `hours of parked records around a moving cluster trim to first and last motion`() {
        val samples = buildList {
            var sequence = 1L
            var offset = 0L
            repeat(720) { // one hour parked, every 5 s
                add(sample(sequence++, at(offset), speed = 0.0, battery = 90.0, odometer = 100.0))
                offset += 5_000
            }
            val clusterStart = offset // 3_600_000, first moving sample (seq 721)
            add(sample(sequence++, at(clusterStart), speed = 10.0, battery = 53.0, odometer = 100.0))
            add(sample(sequence++, at(clusterStart + 60_000), speed = 20.0, battery = 53.0, odometer = 100.2))
            add(sample(sequence++, at(clusterStart + 120_000), speed = 15.0, battery = 53.0, odometer = 100.5))
            offset = clusterStart + 125_000
            repeat(720) { // one hour parked again, battery now falling to 40
                add(sample(sequence++, at(offset), speed = 0.0, battery = 40.0, odometer = 100.5))
                offset += 5_000
            }
        }

        val result = segment(samples, packCapacityWh = 2_000.0)

        assertEquals(1, result.groups.size)
        val group = result.groups.single()
        assertEquals(721L, group.firstSequence)
        assertEquals(723L, group.lastSequence)
        assertEquals(at(3_600_000), group.startedAt)
        assertEquals(at(3_720_000), group.endedAt)
        assertEquals(3, group.sampleCount)
        assertEquals(3, group.movingSampleCount)
        assertEquals(listOf(721L, 722L, 723L), group.previewSamples.map { it.sequence })
        // Stats span the cluster only: 2 min, 0.5 km, 15 km/h average.
        assertEquals(120_000L, group.stats.durationMs)
        assertEquals(0.5, group.stats.distanceKm, 1e-9)
        assertEquals(15.0, group.stats.averageSpeedKmh!!, 1e-9)
        // Battery unchanged during the short ride: no spurious efficiency
        // from the 90% preamble or the 40% parked tail.
        assertEquals(53.0, group.stats.batteryStartPercent!!, 0.0)
        assertEquals(53.0, group.stats.batteryEndPercent!!, 0.0)
        assertEquals(0.0, group.stats.batteryDeltaPercent!!, 0.0)
        assertNull(group.stats.percentPerKm)
        assertNull(group.stats.whPerKm)
        assertEquals(EfficiencyHint.BATTERY_UNCHANGED, group.stats.efficiencyHint())
    }

    @Test
    fun `two moving clusters separated by hours of parked records are two rides`() {
        val result = segment(
            listOf(
                sample(1, at(0), speed = 10.0, battery = 90.0, odometer = 100.0),
                sample(2, at(60_000), speed = 10.0, battery = 88.0, odometer = 100.1),
                // Parked tail: buffered, then expires at seq 4 (120 s after
                // the last moving sample) and is discarded.
                sample(3, at(90_000), speed = 0.0, battery = 88.0, odometer = 100.1),
                sample(4, at(180_000), speed = 0.0, battery = 87.0, odometer = 100.1),
                sample(5, at(3_600_000), speed = 0.0, battery = 60.0, odometer = 100.1),
                sample(6, at(3_660_000), speed = 20.0, battery = 50.0, odometer = 200.0),
                sample(7, at(3_720_000), speed = 20.0, battery = 49.0, odometer = 200.4),
                sample(8, at(3_750_000), speed = 0.0, battery = 10.0, odometer = 200.4),
            ),
        )

        assertEquals(2, result.groups.size)
        val first = result.groups[0]
        assertEquals(1L, first.firstSequence)
        assertEquals(2L, first.lastSequence)
        assertEquals(at(0), first.startedAt)
        assertEquals(at(60_000), first.endedAt)
        assertEquals(60_000L, first.stats.durationMs)
        assertEquals(0.1, first.stats.distanceKm, 1e-9)
        assertEquals(90.0, first.stats.batteryStartPercent!!, 0.0)
        assertEquals(88.0, first.stats.batteryEndPercent!!, 0.0)
        assertEquals(2, first.sampleCount)

        val second = result.groups[1]
        assertEquals(6L, second.firstSequence)
        assertEquals(7L, second.lastSequence)
        assertEquals(at(3_660_000), second.startedAt)
        assertEquals(at(3_720_000), second.endedAt)
        assertEquals(60_000L, second.stats.durationMs)
        assertEquals(0.4, second.stats.distanceKm, 1e-9)
        assertEquals(24.0, second.stats.averageSpeedKmh!!, 1e-9)
        assertEquals(50.0, second.stats.batteryStartPercent!!, 0.0)
        assertEquals(49.0, second.stats.batteryEndPercent!!, 0.0)
        assertEquals(listOf(6L, 7L), second.previewSamples.map { it.sequence })
    }

    @Test
    fun `a short stop inside a ride is kept when motion resumes within the idle window`() {
        val result = segment(
            listOf(
                sample(1, at(0), speed = 10.0, battery = 90.0, odometer = 100.0),
                sample(2, at(30_000), speed = 0.0, battery = 89.0, odometer = 100.0),
                sample(3, at(60_000), speed = 12.0, battery = 88.0, odometer = 100.1),
                // Trailing stop still pending at end of stream: trimmed away.
                sample(4, at(90_000), speed = 0.0, battery = 87.0, odometer = 100.1),
            ),
        )

        val group = result.groups.single()
        assertEquals(3, group.sampleCount)
        assertEquals(listOf(1L, 2L, 3L), group.previewSamples.map { it.sequence })
        assertEquals(at(60_000), group.endedAt)
        assertEquals(60_000L, group.stats.durationMs)
        assertEquals(0.1, group.stats.distanceKm, 1e-9)
        assertEquals(90.0, group.stats.batteryStartPercent!!, 0.0)
        assertEquals(88.0, group.stats.batteryEndPercent!!, 0.0)
    }

    @Test
    fun `a backwards clock jump followed by idle records starts the next ride at motion`() {
        val result = segment(
            listOf(
                sample(1, at(600_000), speed = 10.0, battery = 90.0, odometer = 100.0),
                sample(2, at(660_000), speed = 10.0, battery = 89.0, odometer = 100.1),
                // Clock corrected backwards; this idle record ends ride 1
                // and is not the start of ride 2.
                sample(3, at(0), speed = 0.0, battery = 88.0, odometer = 100.1),
                sample(4, at(60_000), speed = 0.0, battery = 88.0, odometer = 100.1),
                sample(5, at(120_000), speed = 10.0, battery = 80.0, odometer = 200.0),
                sample(6, at(180_000), speed = 10.0, battery = 79.0, odometer = 200.2),
            ),
        )

        assertEquals(2, result.groups.size)
        assertEquals(2L, result.groups[0].lastSequence)
        assertEquals(at(660_000), result.groups[0].endedAt)
        assertEquals(60_000L, result.groups[0].stats.durationMs)
        val second = result.groups[1]
        assertEquals(5L, second.firstSequence)
        assertEquals(at(120_000), second.startedAt)
        assertEquals(2, second.sampleCount)
        assertEquals(60_000L, second.stats.durationMs)
        assertEquals(0.2, second.stats.distanceKm, 1e-9)
        assertEquals(80.0, second.stats.batteryStartPercent!!, 0.0)
        assertEquals(79.0, second.stats.batteryEndPercent!!, 0.0)
    }

    @Test
    fun `a forward clock jump followed by idle records starts the next ride at motion`() {
        val result = segment(
            listOf(
                sample(1, at(0), speed = 10.0, battery = 90.0, odometer = 100.0),
                sample(2, at(60_000), speed = 10.0, battery = 89.0, odometer = 100.1),
                sample(3, at(3_600_000), speed = 0.0, battery = 88.0, odometer = 100.1),
                sample(4, at(3_660_000), speed = 0.0, battery = 88.0, odometer = 100.1),
                sample(5, at(3_720_000), speed = 10.0, battery = 70.0, odometer = 300.0),
                sample(6, at(3_780_000), speed = 10.0, battery = 69.0, odometer = 300.3),
            ),
        )

        assertEquals(2, result.groups.size)
        assertEquals(5L, result.groups[1].firstSequence)
        assertEquals(at(3_720_000), result.groups[1].startedAt)
        assertEquals(60_000L, result.groups[1].stats.durationMs)
        assertEquals(0.3, result.groups[1].stats.distanceKm, 1e-9)
    }

    @Test
    fun `a sequence hole followed by idle records starts the next ride at motion`() {
        val result = segment(
            listOf(
                sample(1, at(0), speed = 10.0, battery = 90.0),
                sample(2, at(30_000), speed = 10.0, battery = 89.0),
                // Sequences 3-4 never arrived; seq 5 is idle, so it is
                // dropped and ride 2 starts at seq 7, not seq 5.
                sample(5, at(60_000), speed = 0.0, battery = 88.0),
                sample(6, at(90_000), speed = 0.0, battery = 88.0),
                sample(7, at(120_000), speed = 10.0, battery = 80.0, odometer = 200.0),
                sample(8, at(180_000), speed = 10.0, battery = 79.0, odometer = 200.2),
            ),
        )

        assertEquals(2, result.groups.size)
        assertEquals(listOf(1L, 2L), result.groups[0].previewSamples.map { it.sequence })
        assertEquals(30_000L, result.groups[0].stats.durationMs)
        assertEquals(7L, result.groups[1].firstSequence)
        assertEquals(at(120_000), result.groups[1].startedAt)
        assertEquals(2, result.groups[1].sampleCount)
        assertTrue(result.groups[1].precedingGaps.isEmpty())
        assertEquals(0.2, result.groups[1].stats.distanceKm, 1e-9)
    }

    @Test
    fun `a relay gap followed by idle records marks the ride starting at next motion`() {
        val relayGap = gap(3, 4)
        val result = segment(
            samples = listOf(
                sample(1, at(0), speed = 10.0),
                sample(2, at(30_000), speed = 10.0),
                sample(5, at(60_000), speed = 0.0),
                sample(6, at(90_000), speed = 0.0),
                sample(7, at(120_000), speed = 10.0, battery = 80.0, odometer = 200.0),
                sample(8, at(180_000), speed = 10.0, battery = 79.0, odometer = 200.2),
            ),
            gaps = listOf(relayGap),
        )

        assertEquals(2, result.groups.size)
        assertEquals(7L, result.groups[1].firstSequence)
        assertEquals(at(120_000), result.groups[1].startedAt)
        assertEquals(listOf(relayGap), result.groups[1].precedingGaps)
        assertTrue(result.trailingGaps.isEmpty())
    }

    @Test
    fun `an all idle stream yields no ride groups`() {
        val result = segment(
            listOf(
                sample(1, at(0), speed = 0.0, battery = 90.0, odometer = 100.0),
                // Below the moving-speed threshold, and unknown speed:
                // neither is motion.
                sample(2, at(5_000), speed = 0.5, battery = 89.0, odometer = 100.0),
                sample(3, at(10_000), speed = null, battery = 88.0, odometer = 100.0),
                sample(4, at(3_600_000), speed = 0.0, battery = 50.0, odometer = 100.0),
            ),
        )

        assertTrue(result.groups.isEmpty())
        assertTrue(result.trailingGaps.isEmpty())
    }

    @Test
    fun `untimed records do not break motion trimming`() {
        val result = segment(
            listOf(
                // Untimed parked preamble: dropped, never a ride start.
                sample(1, 0, speed = 0.0, battery = 99.0, odometer = 999.0),
                // Untimed moving sample still starts the ride.
                sample(2, 0, speed = 15.0, battery = 80.0, odometer = 100.0),
                sample(3, at(0), speed = 15.0, battery = 79.0, odometer = 100.0),
                // Untimed idle: held, then committed as interior when
                // motion resumes.
                sample(4, 0, speed = 0.0, battery = 78.0, odometer = 100.1),
                sample(5, at(60_000), speed = 15.0, battery = 77.0, odometer = 100.2),
                // Untimed idle tail: held, then discarded when the timed
                // record at seq 7 proves the idle window elapsed.
                sample(6, 0, speed = 0.0, battery = 10.0, odometer = 100.9),
                sample(7, at(180_000), speed = 0.0, battery = 5.0, odometer = 100.9),
            ),
        )

        val group = result.groups.single()
        assertEquals(2L, group.firstSequence)
        assertEquals(5L, group.lastSequence)
        assertEquals(at(0), group.startedAt)
        assertEquals(at(60_000), group.endedAt)
        assertEquals(listOf(2L, 3L, 4L, 5L), group.previewSamples.map { it.sequence })
        assertEquals(4, group.sampleCount)
        assertEquals(3, group.movingSampleCount)
        // Only the two committed untimed samples count; the dropped and
        // discarded untimed records above do not.
        assertEquals(2, group.untimedSampleCount)
        assertEquals(60_000L, group.stats.durationMs)
        assertEquals(0.2, group.stats.distanceKm, 1e-9)
        assertEquals(12.0, group.stats.averageSpeedKmh!!, 1e-9)
        assertEquals(80.0, group.stats.batteryStartPercent!!, 0.0)
        assertEquals(77.0, group.stats.batteryEndPercent!!, 0.0)
    }

    @Test
    fun `leading and trailing gaps are kept as markers`() {
        val leading = gap(0, 0)
        val trailing = gap(10, 12)
        val result = segment(
            samples = listOf(sample(1, at(0), speed = 5.0), sample(2, at(5_000), speed = 5.0)),
            gaps = listOf(leading, trailing),
        )

        assertEquals(listOf(leading), result.groups.single().precedingGaps)
        assertEquals(listOf(trailing), result.trailingGaps)
    }

    // --- invalid wall clocks --------------------------------------------

    @Test
    fun `a zero wall clock mixed with valid timestamps does not inflate the duration`() {
        // The reported bug: one record written before the scooter clock was
        // set made the group span from 1970 to today.
        val result = segment(
            listOf(
                sample(1, 0, speed = 10.0, battery = 90.0),
                sample(2, at(0), speed = 10.0, battery = 89.0),
                sample(3, 0, speed = 10.0, battery = 88.0),
                sample(4, at(60_000), speed = 10.0, battery = 87.0),
            ),
        )

        val group = result.groups.single()
        assertEquals(at(0), group.startedAt)
        assertEquals(at(60_000), group.endedAt)
        assertEquals("only the two valid timestamps span the duration", 60_000L, group.stats.durationMs)
        assertEquals(2, group.untimedSampleCount)
        // The untimed records are still samples: their battery is summarised.
        assertEquals(4, group.sampleCount)
        assertEquals(4, group.stats.sampleCount)
        assertEquals(90.0, group.stats.batteryStartPercent!!, 0.0)
        assertEquals(87.0, group.stats.batteryEndPercent!!, 0.0)
    }

    @Test
    fun `a group with no usable timestamp reports no start instead of 1970`() {
        val result = segment(listOf(sample(1, 0, speed = 4.0), sample(2, 2_000, speed = 5.0)))

        val group = result.groups.single()
        assertNull(group.startedAt)
        assertNull(group.endedAt)
        assertEquals(0L, group.stats.durationMs)
        assertEquals(2, group.untimedSampleCount)
        assertEquals(5.0, group.stats.maxSpeedKmh!!, 0.0)
    }

    @Test
    fun `an absurd future timestamp is ignored for duration and grouping`() {
        val farFuture = now + 365L * 24 * 3_600_000
        val result = segment(
            listOf(
                sample(1, at(0), speed = 10.0),
                sample(2, farFuture, speed = 10.0),
                sample(3, at(30_000), speed = 10.0),
            ),
        )

        val group = result.groups.single()
        assertEquals(at(0), group.startedAt)
        assertEquals(at(30_000), group.endedAt)
        assertEquals(30_000L, group.stats.durationMs)
        assertEquals(1, group.untimedSampleCount)
    }

    @Test
    fun `the idle split still works across an untimed record`() {
        val idle = SyncedSegmentationConfig().idleTimeoutMs
        val result = segment(
            listOf(
                sample(1, at(0), speed = 10.0),
                sample(2, 0, speed = 10.0),
                sample(3, at(idle + 1), speed = 10.0),
            ),
        )

        assertEquals(2, result.groups.size)
        assertEquals(at(0), result.groups[0].startedAt)
        assertEquals(at(idle + 1), result.groups[1].startedAt)
    }

    // --- summary ---------------------------------------------------------

    @Test
    fun `group summary is the same accumulator computation as a local ride`() {
        val samples = listOf(
            sample(1, at(0), speed = 10.0, battery = 90.0, voltage = 58.0),
            sample(2, at(60_000), speed = 20.0, battery = 85.0, voltage = 57.0),
            sample(3, at(120_000), speed = 5.0, battery = 80.0, voltage = 56.0),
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
        // No odometer in these records: no distance, average speed or efficiency.
        assertEquals(0.0, stats.distanceKm, 0.0)
        assertNull(stats.averageSpeedKmh)
        assertNull(stats.percentPerKm)
        assertEquals(EfficiencyHint.NO_DISTANCE, stats.efficiencyHint())
    }

    @Test
    fun `the odometer in the synced records yields distance, average speed and efficiency`() {
        // One minute apart, 0.1 km of real travel each: 0.2 km in 2 minutes is
        // 6 km/h on average, and 2% of battery over 0.2 km is 10 %/km.
        val result = segment(
            listOf(
                sample(1, at(0), speed = 20.0, battery = 90.0, odometer = 100.0),
                sample(2, at(60_000), speed = 20.0, battery = 89.0, odometer = 100.1),
                sample(3, at(120_000), speed = 20.0, battery = 88.0, odometer = 100.2),
            ),
        )

        val stats = result.groups.single().stats
        assertEquals(0.2, stats.distanceKm, 1e-9)
        assertEquals(6.0, stats.averageSpeedKmh!!, 1e-9)
        assertEquals(10.0, stats.percentPerKm!!, 1e-9)
        assertEquals(EfficiencyHint.CAPACITY_NOT_SET, stats.efficiencyHint())
    }

    @Test
    fun `a configured capacity reaches the group summary`() {
        val stats = segment(
            samples = listOf(sample(1, at(0), speed = 10.0, battery = 90.0)),
            packCapacityWh = 1_000.0,
        ).groups.single().stats

        assertEquals(1_000.0, stats.packCapacityWh!!, 0.0)
    }

    // --- limits / paging -------------------------------------------------

    @Test
    fun `the sample preview is capped while the summary covers every record`() {
        val samples = (1..10).map {
            sample(it.toLong(), at(it * 1_000L), speed = 12.0, battery = 80.0)
        }
        val group = segment(
            samples,
            config = SyncedSegmentationConfig(nowMs = now, maxPreviewSamples = 4),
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
        val page = listOf(sample(4, at(0)), sample(9, at(1)))
        assertEquals(9L, SyncedHistoryPaging.nextAfter(page))
        assertNull(SyncedHistoryPaging.nextAfter(emptyList()))
    }

    @Test
    fun `a backlog over the cap starts at the newest window`() {
        val max = SyncedHistoryPaging.MAX_RECORDS
        // Whole backlog fits: read from the beginning.
        assertEquals(Long.MIN_VALUE, SyncedHistoryPaging.windowStartAfter(total = max, maxRecords = max, firstNewestSequence = 1L))
        assertEquals(Long.MIN_VALUE, SyncedHistoryPaging.windowStartAfter(total = 5, maxRecords = max, firstNewestSequence = null))
        // 129000 records, cap 100000: skip the oldest 29000, whose first
        // stored sequence is 29001 -> cursor 29000 so it is included.
        assertEquals(29_000L, SyncedHistoryPaging.windowStartAfter(total = max + 29_000, maxRecords = max, firstNewestSequence = 29_001L))
        // Unknown starting sequence falls back safely to the beginning.
        assertEquals(Long.MIN_VALUE, SyncedHistoryPaging.windowStartAfter(total = max + 1, maxRecords = max, firstNewestSequence = null))
    }
}
