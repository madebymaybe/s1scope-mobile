package com.s1scope.mobile.ui

import com.s1scope.mobile.data.RideSummary
import com.s1scope.mobile.data.sync.SyncGap
import com.s1scope.mobile.data.sync.SyncedSummary
import com.s1scope.mobile.data.sync.SyncedTimestamps
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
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

    /**
     * Latest wall clock of a synced summary that can be trusted, or null when
     * the scooter clock was never set ([SyncedTimestamps]).
     */
    fun syncedLatest(
        summary: SyncedSummary,
        nowMs: Long = System.currentTimeMillis(),
    ): Long? = summary.latestWallClockMillis
        .takeIf { SyncedTimestamps.isPlausible(it, nowMs) }

    /**
     * Time between the oldest and newest *usable* record of a summary, or null
     * for a single record, an unset clock or an inverted range. Filtering here
     * keeps a `wall_ms = 0` row from turning the span into decades.
     */
    fun syncedSpan(
        summary: SyncedSummary,
        nowMs: Long = System.currentTimeMillis(),
    ): Long? {
        val earliest = summary.earliestWallClockMillis
            .takeIf { SyncedTimestamps.isPlausible(it, nowMs) } ?: return null
        val latest = syncedLatest(summary, nowMs) ?: return null
        return (latest - earliest).takeIf { it > 0 }
    }

    /**
     * Label for a synced ride group's start. A relay backlog can be days old,
     * so the date is always part of the label and the recent days add a
     * relative wording ("Today", "Yesterday", "2 days ago"): old data must not
     * read like a live ride. A group without a usable timestamp says so
     * instead of showing 1970.
     */
    fun syncedGroupTimeLabel(
        startedAt: Long?,
        today: LocalDate,
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): String {
        if (startedAt == null) return "Time not recorded"
        val dateTime = Instant.ofEpochMilli(startedAt).atZone(zone)
        val date = dateTime.toLocalDate()
        val time = dateTime.format(DateTimeFormatter.ofPattern("HH:mm", locale))
        val daysAgo = ChronoUnit.DAYS.between(date, today)
        return when {
            daysAgo == 0L -> "Today, $time"
            daysAgo == 1L -> "Yesterday, $time"
            daysAgo in 2L..6L -> "$daysAgo days ago · " +
                "${date.format(DateTimeFormatter.ofPattern("dd MMM", locale))}, $time"
            else -> "${date.format(DateTimeFormatter.ofPattern("dd MMM yyyy", locale))}, $time"
        }
    }
}
