package com.s1scope.mobile.log

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileLogSinkTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val zone: ZoneId = ZoneId.of("UTC")

    private fun at(day: Int): Long =
        LocalDate.of(2026, 12, day).atStartOfDay(zone).toInstant().toEpochMilli()

    private fun entry(day: Int, message: String): LogEntry =
        LogEntry(at(day), LogLevel.INFO, "Test", message)

    @Test
    fun `writes to the dated file with level tag and message`() {
        val sink = FileLogSink(folder.root, zone = zone)
        sink.write(entry(14, "hello"))
        sink.close()

        val files = folder.root.listFiles().orEmpty()
        assertEquals(1, files.size)
        assertEquals("app-20261214.log", files.first().name)
        val text = files.first().readText()
        assertTrue(text.contains("I/Test: hello"))
        assertTrue(text.startsWith("2026-12-14T00:00:00.000Z"))
    }

    @Test
    fun `rotates when the size cap is reached`() {
        val sink = FileLogSink(folder.root, maxFileBytes = 100, maxFiles = 7, zone = zone)
        repeat(4) { index -> sink.write(entry(14, "message-$index-" + "x".repeat(40))) }
        sink.close()

        val names = folder.root.listFiles().orEmpty().map { it.name }.sorted()
        assertTrue("expected the base file", names.any { it == "app-20261214.log" })
        assertTrue("expected a rotated file", names.any { it.startsWith("app-20261214-") })
        assertEquals(4, names.size)
    }

    @Test
    fun `keeps only the newest files`() {
        val sink = FileLogSink(folder.root, maxFileBytes = 100, maxFiles = 2, zone = zone)
        repeat(5) { index -> sink.write(entry(14, "message-$index-" + "x".repeat(40))) }
        sink.close()

        val names = folder.root.listFiles().orEmpty().map { it.name }.sorted()
        assertEquals(2, names.size)
        assertTrue(names.any { it == "app-20261214-3.log" })
        assertTrue(names.any { it == "app-20261214-4.log" })
    }

    @Test
    fun `a new day starts a new file and pruning prefers the newest day`() {
        val sink = FileLogSink(folder.root, maxFiles = 2, zone = zone)
        sink.write(entry(13, "yesterday"))
        sink.write(entry(14, "today"))
        sink.write(entry(15, "tomorrow"))
        sink.close()

        val names = folder.root.listFiles().orEmpty().map { it.name }.sorted()
        assertEquals(listOf("app-20261214.log", "app-20261215.log"), names)
    }

    @Test
    fun `clear removes every log file`() {
        val sink = FileLogSink(folder.root, zone = zone)
        sink.write(entry(14, "hello"))
        sink.clear()

        assertFalse(folder.root.listFiles().orEmpty().any { it.name.endsWith(".log") })
        // The sink keeps working after a clear.
        sink.write(entry(14, "again"))
        sink.close()
        assertTrue(folder.root.listFiles().orEmpty().any { it.name == "app-20261214.log" })
    }

    @Test
    fun `a line larger than the cap is still written whole`() {
        val sink = FileLogSink(folder.root, maxFileBytes = 20, zone = zone)
        sink.write(entry(14, "x".repeat(200)))
        sink.close()

        val text = folder.root.listFiles().orEmpty().first().readText()
        assertTrue(text.contains("x".repeat(200)))
    }
}
