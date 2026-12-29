package com.s1scope.mobile.ui

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private fun timeFormatter(): DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm:ss", Locale.getDefault())

private fun dateTimeFormatter(): DateTimeFormatter =
    DateTimeFormatter.ofPattern("dd MMM yyyy, HH:mm", Locale.getDefault())

fun formatTime(epochMillis: Long): String =
    Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).format(timeFormatter())

fun formatDateTime(epochMillis: Long): String =
    Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).format(dateTimeFormatter())

/**
 * Coarse age for stale/last-known samples: "just now", "5m ago", "3h ago",
 * "2d ago". Falls back to "just now" for clock skew (negative age).
 */
fun formatRelativeAge(nowMillis: Long, thenMillis: Long): String {
    val elapsed = (nowMillis - thenMillis).coerceAtLeast(0L)
    val seconds = elapsed / 1000
    val minutes = seconds / 60
    val hours = minutes / 60
    val days = hours / 24
    return when {
        minutes < 1 -> "just now"
        hours < 1 -> "${minutes}m ago"
        days < 1 -> "${hours}h ago"
        else -> "${days}d ago"
    }
}

fun formatDuration(startedAt: Long, endedAt: Long?): String {
    if (endedAt == null) return "in progress"
    return formatDurationMs(endedAt - startedAt)
}

/** Same layout as [formatDuration] for an already measured span. */
fun formatDurationMs(durationMs: Long): String {
    val seconds = (durationMs.coerceAtLeast(0)) / 1000
    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60
    val secs = seconds % 60
    return when {
        hours > 0 -> "%dh %02dm".format(hours, minutes)
        minutes > 0 -> "%dm %02ds".format(minutes, secs)
        else -> "${secs}s"
    }
}

fun oneDecimal(value: Double): String = "%.1f".format(value)

fun wholeNumber(value: Double): String = "%.0f".format(value)
