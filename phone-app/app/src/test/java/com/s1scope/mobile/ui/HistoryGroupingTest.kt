package com.s1scope.mobile.ui

import com.s1scope.mobile.data.RideSummary
import com.s1scope.mobile.data.sync.SyncGap
import com.s1scope.mobile.data.sync.SyncedSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

class HistoryGroupingTest {

    private val zone = ZoneId.of("Europe/Berlin")

    private fun at(date: String, hour: Int): Long =
        LocalDate.parse(date).atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()

    private fun ride(id: Long, startedAt: Long) = RideSummary(
        id = id,
        host = "192.168.1.42",
        startedAt = startedAt,
        endedAt = startedAt + 60_000,
        sampleCount = 3,
        maxSpeedKmh = null,
        minBatteryPercent = null,
        maxBatteryPercent = null,
        odometerDeltaKm = null,
    )

    private fun gap(scooterHex: String, first: Long, last: Long, reason: String = "relay_ttl_expired") =
        SyncGap(
            scooterIdHex = scooterHex,
            firstSequence = first,
            lastSequence = last,
            reason = reason,
            receivedAt = 0,
        )

    private fun summary(hex: String, count: Int = 2) = SyncedSummary(
        scooterIdHex = hex,
        recordCount = count,
        firstSequence = 1,
        lastSequence = 10,
        earliestWallClockMillis = at("2026-12-14", 10),
        latestWallClockMillis = at("2026-12-14", 11),
    )

    @Test
    fun `rides group by local day newest first and newest ride first`() {
        val rides = listOf(
            ride(1, at("2026-12-12", 9)),
            ride(2, at("2026-12-14", 8)),
            ride(3, at("2026-12-14", 18)),
            ride(4, at("2026-12-13", 12)),
        )

        val groups = HistoryGrouping.groupRidesByDay(rides, zone)

        assertEquals(
            listOf(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 13), LocalDate.of(2026, 12, 12)),
            groups.map { it.date },
        )
        assertEquals(listOf(3L, 2L), groups.first().rides.map { it.id })
        assertEquals(listOf(4L), groups[1].rides.map { it.id })
        assertEquals(listOf(1L), groups[2].rides.map { it.id })
    }

    @Test
    fun `empty input yields no groups`() {
        assertTrue(HistoryGrouping.groupRidesByDay(emptyList(), zone).isEmpty())
    }

    @Test
    fun `day labels use today and yesterday then a short date`() {
        val today = LocalDate.of(2026, 12, 14)
        assertEquals("Today", HistoryGrouping.dayLabel(today, today, Locale.ENGLISH))
        assertEquals(
            "Yesterday",
            HistoryGrouping.dayLabel(today.minusDays(1), today, Locale.ENGLISH),
        )
        assertEquals(
            "12 Dec 2026",
            HistoryGrouping.dayLabel(LocalDate.of(2026, 12, 12), today, Locale.ENGLISH),
        )
    }

    @Test
    fun `gaps attach to their scooter case-insensitively and sorted by sequence`() {
        val entries = HistoryGrouping.syncedWithGaps(
            summaries = listOf(summary("AABB"), summary("ccdd", count = 5)),
            gaps = listOf(
                gap("aabb", 10, 12),
                gap("CCDD", 3, 4),
                gap("aabb", 4, 5),
                gap("eeff", 1, 2),
            ),
        )

        assertEquals(2, entries.size)
        val first = entries.first { it.summary.scooterIdHex == "AABB" }
        assertEquals(listOf(4L to 5L, 10L to 12L), first.gaps.map { it.firstSequence to it.lastSequence })
        val second = entries.first { it.summary.scooterIdHex == "ccdd" }
        assertEquals(listOf(3L to 4L), second.gaps.map { it.firstSequence to it.lastSequence })
    }

    @Test
    fun `a scooter without gaps gets an empty list`() {
        val entries = HistoryGrouping.syncedWithGaps(listOf(summary("aabb")), emptyList())
        assertEquals(1, entries.size)
        assertTrue(entries.single().gaps.isEmpty())
    }

    // --- synced backlog labels ------------------------------------------

    private fun syncedSummary(earliest: Long, latest: Long) = SyncedSummary(
        scooterIdHex = "aabb",
        recordCount = 2,
        firstSequence = 1,
        lastSequence = 10,
        earliestWallClockMillis = earliest,
        latestWallClockMillis = latest,
    )

    @Test
    fun `synced group labels always carry the date and mark recent days`() {
        val today = LocalDate.of(2026, 12, 14)
        fun label(daysAgo: Long): String = HistoryGrouping.syncedGroupTimeLabel(
            startedAt = today.minusDays(daysAgo).atTime(9, 5).atZone(zone).toInstant().toEpochMilli(),
            today = today,
            zone = zone,
            locale = Locale.ENGLISH,
        )

        assertEquals("Today, 09:05", label(0))
        assertEquals("Yesterday, 09:05", label(1))
        // The reported case: a backlog from two days ago is labelled as such.
        assertEquals("2 days ago · 12 Dec, 09:05", label(2))
        assertEquals("07 Dec 2026, 09:05", label(7))
        assertEquals(
            "Time not recorded",
            HistoryGrouping.syncedGroupTimeLabel(null, today, zone, Locale.ENGLISH),
        )
    }

    @Test
    fun `synced span ignores an unset clock but keeps the latest valid time`() {
        val now = at("2026-12-14", 12)
        val valid = syncedSummary(earliest = at("2026-12-14", 10), latest = at("2026-12-14", 11))
        assertEquals(3_600_000L, HistoryGrouping.syncedSpan(valid, now))

        // A wall_ms = 0 row must not turn the span into decades.
        val poisoned = syncedSummary(earliest = 0, latest = at("2026-12-14", 11))
        assertNull(HistoryGrouping.syncedSpan(poisoned, now))
        assertEquals(at("2026-12-14", 11), HistoryGrouping.syncedLatest(poisoned, now))

        assertNull(HistoryGrouping.syncedLatest(syncedSummary(0, 0), now))
    }
}
