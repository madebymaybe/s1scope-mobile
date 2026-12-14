package com.s1scope.mobile.log

import android.content.Context
import android.util.Log
import java.io.File

/**
 * App-wide logging facade.
 *
 * Writes to Logcat and to a rotating file under `filesDir/logs` once
 * [init] has run. Before init (for example in JVM unit tests) it is a no-op,
 * so pure logic can use it without an Android runtime.
 *
 * Use the masking helpers in [LogMasking] for anything secret-shaped; never
 * pass an API key, a full pairing code or a complete state JSON document.
 */
object AppLog {
    const val LOG_DIR: String = "logs"

    @Volatile
    private var minimumLevel: LogLevel = LogLevel.DEBUG

    @Volatile
    private var sinks: List<LogSink> = emptyList()

    @Volatile
    private var fileSink: FileLogSink? = null

    /** Wires Logcat + the rotating file sink. Safe to call more than once. */
    fun init(context: Context) {
        if (sinks.isNotEmpty()) return
        synchronized(this) {
            if (sinks.isNotEmpty()) return
            val sink = FileLogSink(File(context.applicationContext.filesDir, LOG_DIR))
            fileSink = sink
            sinks = listOf(AndroidLogSink, sink)
        }
    }

    fun setMinimumLevel(level: LogLevel) {
        minimumLevel = level
    }

    fun log(level: LogLevel, tag: String, message: String) {
        if (!level.isLoggable(minimumLevel)) return
        val entry = LogEntry(System.currentTimeMillis(), level, tag, message)
        for (sink in sinks) sink.write(entry)
    }

    fun v(tag: String, message: String) = log(LogLevel.VERBOSE, tag, message)
    fun d(tag: String, message: String) = log(LogLevel.DEBUG, tag, message)
    fun i(tag: String, message: String) = log(LogLevel.INFO, tag, message)
    fun w(tag: String, message: String) = log(LogLevel.WARN, tag, message)
    fun e(tag: String, message: String) = log(LogLevel.ERROR, tag, message)

    /** Current log files, oldest first (empty before [init]). */
    fun logFiles(): List<File> = fileSink?.files().orEmpty()

    /** Deletes every log file. The next write starts a fresh file. */
    fun clear() {
        fileSink?.clear()
    }

    private object AndroidLogSink : LogSink {
        override fun write(entry: LogEntry) {
            when (entry.level) {
                LogLevel.VERBOSE -> Log.v(entry.tag, entry.message)
                LogLevel.DEBUG -> Log.d(entry.tag, entry.message)
                LogLevel.INFO -> Log.i(entry.tag, entry.message)
                LogLevel.WARN -> Log.w(entry.tag, entry.message)
                LogLevel.ERROR -> Log.e(entry.tag, entry.message)
            }
        }
    }
}
