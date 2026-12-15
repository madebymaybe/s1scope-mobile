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
