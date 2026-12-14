package com.s1scope.mobile.log

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Severity of a log line. The order is meaningful: a sink configured with a
 * minimum level drops everything below it.
 */
enum class LogLevel(val shortName: String) {
    VERBOSE("V"),
    DEBUG("D"),
    INFO("I"),
    WARN("W"),
    ERROR("E"),
    ;

    fun isLoggable(minimum: LogLevel): Boolean = ordinal >= minimum.ordinal
}

/** One formatted log record, independent of where it is written. */
data class LogEntry(
    val timestamp: Long,
    val level: LogLevel,
    val tag: String,
    val message: String,
)

/** A destination for log records (Logcat, a file, a test buffer). */
fun interface LogSink {
    fun write(entry: LogEntry)
}

/** Pure formatting helpers so file naming and lines are testable on the JVM. */
object LogFormat {
    private val TIMESTAMP: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US)

    fun timestamp(epochMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(epochMillis).atZone(zone).format(TIMESTAMP)

    /** `2026-12-14T17:01:02.123+05:30 D/RideRecorder: message` */
    fun line(entry: LogEntry, zone: ZoneId = ZoneId.systemDefault()): String =
        "${timestamp(entry.timestamp, zone)} ${entry.level.shortName}/${entry.tag}: ${entry.message}"

    /** `YYYYMMDD`, used as the daily file name stem. */
    fun dayStamp(epochMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val date = Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate()
        return String.format(Locale.US, "%04d%02d%02d", date.year, date.monthValue, date.dayOfMonth)
    }
}

/**
 * Secret handling for log messages.
 *
 * Rules used by the app:
 * - API keys show only their first four characters.
 * - Pairing codes keep the first and last digit; the middle is masked.
 * - Full state JSON is never logged (callers log counts/summaries instead).
 */
object LogMasking {
    const val MASK: String = "***"

    fun maskApiKey(key: String?): String {
        val trimmed = key?.trim().orEmpty()
        return when {
            trimmed.isEmpty() -> "<none>"
            trimmed.length <= 4 -> MASK
            else -> trimmed.take(4) + MASK
        }
    }

    fun maskPairingCode(code: String?): String {
        val trimmed = code?.trim().orEmpty()
        return when {
            trimmed.isEmpty() -> "<none>"
            trimmed.length == 1 -> "*"
            else -> trimmed.first() + "*".repeat(trimmed.length - 2) + trimmed.last()
        }
    }

    /** Replaces every occurrence of a known secret in free-form text. */
    fun redact(text: String, secret: String?, replacement: String = MASK): String {
        if (secret.isNullOrBlank()) return text
        return text.replace(secret, replacement)
    }

    /** Collapses whitespace and bounds an error detail so a log line stays short. */
    fun detail(text: String?, maxLength: Int = 200): String {
        val clean = text?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        return if (clean.length <= maxLength) clean else clean.take(maxLength) + "…"
    }
}
