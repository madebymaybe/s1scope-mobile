package com.s1scope.mobile.ui

import com.s1scope.mobile.data.RideSummary
import com.s1scope.mobile.data.sync.SyncGap
import com.s1scope.mobile.data.sync.SyncedSummary
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Rides that started on one calendar day, newest first. */
data class RideDayGroup(
    val date: LocalDate,
    val rides: List<RideSummary>,
)

/** One synced scooter aggregate together with the advisory gaps recorded for it. */
data class SyncedHistoryEntry(
    val summary: SyncedSummary,
    val gaps: List<SyncGap>,
)

/**
 * Pure grouping/merging for the history screens, kept out of the composables so
 * it runs in JVM unit tests. Dates use the phone's zone unless one is passed.
 */
object HistoryGrouping {

    /** Groups rides by the local day they started, newest day and ride first. */
    fun groupRidesByDay(
        rides: List<RideSummary>,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<RideDayGroup> =
        rides
            .groupBy { Instant.ofEpochMilli(it.startedAt).atZone(zone).toLocalDate() }
            .entries
            .sortedByDescending { it.key }
            .map { (date, group) -> RideDayGroup(date, group.sortedByDescending { it.startedAt }) }

    /** "Today", "Yesterday" or a short date, for a day header. */
    fun dayLabel(
        date: LocalDate,
        today: LocalDate,
        locale: Locale = Locale.getDefault(),
    ): String = when (date) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> date.format(DateTimeFormatter.ofPattern("dd MMM yyyy", locale))
    }

    /**
     * Attaches each recorded gap to the scooter it belongs to (ids are hex and
     * compared case-insensitively). Gaps stay advisory: they are displayed,
     * never treated as confirmed data loss.
     */
    fun syncedWithGaps(
        summaries: List<SyncedSummary>,
        gaps: List<SyncGap>,
    ): List<SyncedHistoryEntry> =
        summaries.map { summary ->
            SyncedHistoryEntry(
                summary = summary,
                gaps = gaps
                    .filter { it.scooterIdHex.equals(summary.scooterIdHex, ignoreCase = true) }
                    .sortedWith(compareBy({ it.firstSequence }, { it.lastSequence })),
            )
        }
}
