package com.s1scope.mobile.ui

import com.s1scope.mobile.data.RideSummary
import com.s1scope.mobile.data.sync.SyncGap
import com.s1scope.mobile.data.sync.SyncedSummary
import org.junit.Assert.assertEquals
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
}
