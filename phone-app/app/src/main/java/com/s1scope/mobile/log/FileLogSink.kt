package com.s1scope.mobile.log

import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.time.ZoneId
import java.util.Locale

/**
 * Rotating file sink.
 *
 * Files live in one directory as `app-YYYYMMDD.log` and, when a day's file
 * reaches the size cap, `app-YYYYMMDD-1.log`, `app-YYYYMMDD-2.log`, … The
 * newest [maxFiles] files are kept and each file is capped at [maxFileBytes]
 * (one oversized line is still written so a record is never split or lost).
 *
 * Pure JVM (no Android types), so rotation/pruning is unit tested directly.
 */
class FileLogSink(
    private val directory: File,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
    private val zone: ZoneId = ZoneId.systemDefault(),
) : LogSink, Closeable {

    private data class LogFile(val day: String, val index: Int, val file: File)

    private var writer: BufferedWriter? = null
    private var current: LogFile? = null

    @Synchronized
    override fun write(entry: LogEntry) {
        val line = LogFormat.line(entry, zone) + "\n"
        val bytes = line.toByteArray(Charsets.UTF_8).size.toLong()
        try {
            directory.mkdirs()
            fileFor(entry.timestamp, bytes)
            writer?.apply {
                write(line)
                flush()
            }
        } catch (_: Exception) {
            // Logging must never take the app down; drop the record instead.
        }
    }

    /** Files currently on disk, oldest first. */
    @Synchronized
    fun files(): List<File> = matchingFiles().map { it.file }

    /** Closes the writer and deletes every log file this sink owns. */
    @Synchronized
    fun clear() {
        closeWriter()
        current = null
        matchingFiles().forEach { it.file.delete() }
    }

    @Synchronized
    override fun close() {
        closeWriter()
        current = null
    }

    private fun fileFor(timestamp: Long, incomingBytes: Long): LogFile {
        val day = LogFormat.dayStamp(timestamp, zone)
        val open = current
        if (open != null && open.day == day && open.file.length() + incomingBytes <= maxFileBytes) {
            return open
        }

        var index = if (open != null && open.day == day) open.index else highestIndex(day)
        if (index < 0) index = 0
        var candidate = LogFile(day, index, fileFor(day, index))
        // Never rotate an empty file: one oversized line still fits in a new file.
        if (candidate.file.length() > 0 &&
            candidate.file.length() + incomingBytes > maxFileBytes
        ) {
            index += 1
            candidate = LogFile(day, index, fileFor(day, index))
        }

        if (candidate != current) {
            closeWriter()
            writer = BufferedWriter(
                OutputStreamWriter(FileOutputStream(candidate.file, true), Charsets.UTF_8),
            )
            current = candidate
        }
        prune()
        return candidate
    }

    private fun prune() {
        val files = matchingFiles()
        if (files.size <= maxFiles) return
        val keep = files.takeLast(maxFiles).map { it.file.absolutePath }.toSet()
        for (candidate in files) {
            if (candidate.file.absolutePath in keep) continue
            if (candidate.file == current?.file) continue
            candidate.file.delete()
        }
    }

    private fun highestIndex(day: String): Int =
        matchingFiles().filter { it.day == day }.maxOfOrNull { it.index } ?: -1

    private fun matchingFiles(): List<LogFile> =
        directory.listFiles()
            .orEmpty()
            .mapNotNull { parse(it) }
            .sortedWith(compareBy<LogFile>({ it.day }, { it.index }))

    private fun parse(file: File): LogFile? {
        val match = FILE_NAME.matchEntire(file.name) ?: return null
        if (!file.isFile) return null
        val day = match.groupValues[1]
        val index = match.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
        return LogFile(day, index, file)
    }

    private fun fileFor(day: String, index: Int): File =
        File(directory, if (index == 0) "app-$day.log" else "app-$day-$index.log")

    private fun closeWriter() {
        runCatching { writer?.close() }
        writer = null
    }

    companion object {
        const val DEFAULT_MAX_FILE_BYTES: Long = 2L * 1024 * 1024
        const val DEFAULT_MAX_FILES: Int = 7

        private val FILE_NAME = Regex("""app-(\d{8})(?:-(\d+))?\.log""")

        /** Exposed for tests and tooling: the base file name for a day. */
        fun fileName(day: String, index: Int = 0): String =
            if (index == 0) "app-$day.log" else "app-$day-$index.log"

        /** Human-readable cap used in log headers. */
        fun megabyteLabel(bytes: Long): String =
            String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }
}
